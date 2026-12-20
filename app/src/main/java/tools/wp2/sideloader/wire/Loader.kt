package tools.wp2.sideloader.wire

const val STUB_SLOT = 0xFE
const val EMOJI_SLOT = 0xFD
const val SHELL_SLOT = 0xFC
const val WASM_SLOT = 0xFB

const val MODEL_WP2 = 1
const val MODEL_WP3 = 2

data class Stub(
    val version: Long,
    val abiMinor: Int?,
    val model: Int = MODEL_WP2,
) {
    val dataOpcode: Int get() = if (model == MODEL_WP3) Cmd.DATA_WP3 else Cmd.DATA
    val modelDisplayName: String get() = if (model == MODEL_WP3) "Watch 3 Pro" else "Watch Pro 2"
    val modelKey: String get() = if (model == MODEL_WP3) "watch_3_pro" else "watch_pro_2"
    val supportsBigLoader: Boolean get() = version >= STUB_BIG_LOADER
    val supportsEmojiPack: Boolean get() = version >= STUB_EMOJI
}

data class LoaderState(
    val stub: Stub,
    val loader: PackageHeader?,
    val apps: Map<Int, PackageHeader>,
    val isFigOs: Boolean = false,
) {
    val totalSlots: Int get() = appSlots(stub)
    val freeSlots: Int get() = (totalSlots - apps.size).coerceAtLeast(0)
}

/** `status ‖ version:u32le ‖ abi_minor [‖ model]`; an older stub reads 0xFE as BAD_REQUEST (`01`). */
fun parseStubReply(r: ByteArray): Stub? {
    if (r.isNotEmpty() && r.u8(0) == Status.BAD_REQUEST.code) return Stub(1, null, MODEL_WP2)
    if ((r.size != 6 && r.size != 7) || r.u8(0) != Status.OK.code) return null
    val model = if (r.size == 7) r.u8(6) else MODEL_WP2
    if (model != MODEL_WP2 && model != MODEL_WP3) return null
    return Stub(r.le32(1), r.u8(5), model)
}

suspend fun readLoader(s: Requester, probeMs: Long = 2500): LoaderState? {
    val reply = try {
        s.call(Cmd.INFO, bytes(STUB_SLOT), probeMs)
    } catch (_: WireError.Timeout) {
        return null
    }
    val stub = parseStubReply(reply)
        ?: throw WireError.Refused(if (reply.isEmpty()) 0xFF else reply.u8(0))

    suspend fun read(slot: Int): PackageHeader? {
        val r = s.call(Cmd.INFO, bytes(slot), 4000)
        return if (r.isNotEmpty() && r.u8(0) == Status.OK.code) {
            parseHeader(r.copyOfRange(1, r.size))
        } else {
            null
        }
    }

    val shellHeader = runCatching { read(SHELL_SLOT) }.getOrNull()
    val isFigOs = shellHeader != null && shellHeader.kind == KIND_SHELL

    val apps = sortedMapOf<Int, PackageHeader>()
    val count = appSlots(stub)
    for (slot in 0 until count) {
        read(slot)?.let { apps[slot] = it }
    }
    return LoaderState(stub = stub, loader = read(LOADER_SLOT), apps = apps, isFigOs = isFigOs)
}
