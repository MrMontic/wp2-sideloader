package tools.wp2.sideloader.wire

const val LOADER_SLOT = 0xFF
const val KIND_APP = 0
const val KIND_LOADER = 1
const val KIND_SHELL = 2
const val KIND_WASM = 3

const val STUB_TRAILER = 10L
const val STUB_BIG_LOADER = 11L
const val STUB_EMOJI = 15L
const val LOADER_SIZE_OLD = 65_536L

private const val HEADER_SIZE = 64
private const val HEADER_CRC_SPAN = 0x34
private const val LOADER_MODEL_OFFSET = 0x38
private const val DATA_MAX = 128

fun appSlots(stubVersion: Long): Int = if (stubVersion >= 8) 16 else 8

fun appSlots(stub: Stub): Int = when {
    stub.model == MODEL_WP3 && stub.version >= 20 -> 24
    stub.version >= 8 -> 16
    else -> 8
}

suspend fun stubInfo(s: Requester): Stub =
    parseStubReply(s.call(Cmd.INFO, bytes(STUB_SLOT))) ?: Stub(1, null, MODEL_WP2)

suspend fun stubVersion(s: Requester): Long = stubInfo(s).version

private fun loaderModelByteFor(stubModel: Int): Int = if (stubModel == MODEL_WP3) 2 else 0

data class PackageHeader(
    val kind: Int,
    val name: String,
    val version: Long,
    val crc: Long = 0,
) {
    val isLoader: Boolean get() = kind == KIND_LOADER
    val isApp: Boolean get() = kind == KIND_APP
    val isWasm: Boolean get() = kind == KIND_WASM
}

/** Rich inspection result for local .wp2app files before uploading to the watch. */
data class PackageInspection(
    val header: PackageHeader,
    val abi: Int,
    val abiMinor: Int,
    val imageSize: Long,
    val relocCount: Long,
    val totalBytes: Int,
    val headerCrcOk: Boolean,
    val imageCrcOk: Boolean,
    val supportedModels: List<String> = listOf("watch_pro_2", "watch_3_pro"),
    val loaderModelByte: Int = 0,
    val hasWidgetTrailer: Boolean = false,
) {
    val crcValid: Boolean get() = headerCrcOk && imageCrcOk
    val abiText: String get() = "$abi.$abiMinor"
    val requiresBigLoaderStub: Boolean get() = header.isLoader && imageSize > LOADER_SIZE_OLD
    val targetModelLabel: String
        get() = when {
            header.isWasm -> "figOS"
            header.isLoader -> if (loaderModelByte == 2) "Watch 3 Pro" else "Watch Pro 2"
            supportedModels.size == 1 && supportedModels[0] == "watch_3_pro" -> "Watch 3 Pro"
            supportedModels.size == 1 && supportedModels[0] == "watch_pro_2" -> "Watch Pro 2"
            else -> "WP2 / W3P"
        }
}

/** Validated emoji font pack (`docs/emoji.md`) ready for slot 0xFD (stub 15+). */
data class EmojiPackInfo(
    val glyphCount: Int,
    val totalBytes: Int,
)

sealed class InstallError(message: String) : Exception(message) {
    data object Busy : InstallError("An app or the Apps menu is open on the watch — close it and try again")
    data class NoFreeSlot(val slots: Int) : InstallError("All $slots slots on the watch are full")
    data object NotAPackage : InstallError("File is not a valid .wp2app package")
    data object WrongModel : InstallError("This package is built for a different watch model")
    data class LoaderTooBig(val sizeBytes: Long, val stubVersion: Long) :
        InstallError("Loader is ${sizeBytes / 1024} KB; stub $stubVersion supports up to 64 KB (update firmware to stub 11+)")
    data object FigOsRequired : InstallError("This is a figOS app; the watch is not running figOS")
    data object NotForFigOs : InstallError("Watch runs figOS and accepts figOS WASM apps only")
    data class EmojiRequiresStub15(val stubVersion: Long) :
        InstallError("Emoji packs require stub 15 or newer (watch has stub $stubVersion)")
    data class InvalidEmojiPack(val reason: String) : InstallError("Invalid emoji pack: $reason")
    data class Later(val waitMs: Long) : InstallError("Watch asked to retry in ${waitMs}ms")
    data class Refused(val status: Int) : InstallError("Watch refused installation (code %02X)".format(status))
}

fun formatVersion(v: Long): String =
    if (v >= 1024) "${v shr 20}.${(v shr 10) and 1023}.${v and 1023}" else "$v"

fun parseHeader(d: ByteArray): PackageHeader? {
    if (d.size < HEADER_SIZE || !d.copyOf(4).contentEquals("WP2A".toByteArray())) return null
    val name = d.copyOfRange(8, 32).takeWhile { it != 0.toByte() }.toByteArray()
    return PackageHeader(d.u8(6), String(name), d.le32(32), d.le32(48))
}

/**
 * Reads supported watch models from the `WP2F` feature record (`docs/abi-1.4.md`).
 * Bit 0 = watch_pro_2, Bit 1 = watch_3_pro; 0 or absent = both.
 */
fun packageDevices(d: ByteArray): List<String> {
    fun magic(at: Int, m: String) = d.size >= at + 4 && d.copyOfRange(at, at + 4).contentEquals(m.toByteArray())
    val at = HEADER_SIZE + if (magic(HEADER_SIZE, "WP2I")) 16 + 96 * 96 * 3 else 0
    val bits = if (d.size >= at + 6 && magic(at, "WP2F")) d.u8(at + 5) else 0
    return listOf(1 to "watch_pro_2", 2 to "watch_3_pro")
        .filter { bits == 0 || (bits and it.first) != 0 }
        .map { it.second }
}

/** Strips the `WP2W` widget-icon trailer for stubs older than stub 10. */
fun stripTrailer(p: ByteArray): ByteArray {
    if (p.size < HEADER_SIZE) return p
    val end = HEADER_SIZE + p.le32(36) + 4 * p.le32(44)
    return if (end in HEADER_SIZE.toLong() until p.size.toLong()) p.copyOf(end.toInt()) else p
}

fun inspectPackage(d: ByteArray): PackageInspection? {
    val header = parseHeader(d) ?: return null
    if (header.kind !in listOf(KIND_APP, KIND_LOADER, KIND_WASM)) return null
    val abi = d.le16(4)
    val abiMinor = d.u8(7)
    val imageSize = d.le32(36)
    val relocCount = d.le32(44)
    val expectedImageCrc = d.le32(48)
    val expectedHeaderCrc = d.le32(52)
    val actualHeaderCrc = crc32(d.copyOfRange(0, HEADER_CRC_SPAN))

    val bodyEnd = (HEADER_SIZE + imageSize + 4 * relocCount).toInt().coerceAtMost(d.size)
    val hasTrailer = bodyEnd < d.size && d.size >= bodyEnd + 4 &&
        d.copyOfRange(bodyEnd, bodyEnd + 4).contentEquals("WP2W".toByteArray())
    val crcSliceEnd = if (hasTrailer) bodyEnd else d.size
    val actualImageCrc = if (crcSliceEnd > HEADER_SIZE) crc32(d.copyOfRange(HEADER_SIZE, crcSliceEnd)) else 0L

    return PackageInspection(
        header = header,
        abi = abi,
        abiMinor = abiMinor,
        imageSize = imageSize,
        relocCount = relocCount,
        totalBytes = d.size,
        headerCrcOk = actualHeaderCrc == expectedHeaderCrc,
        imageCrcOk = crcSliceEnd > HEADER_SIZE && actualImageCrc == expectedImageCrc,
        supportedModels = if (header.isApp) packageDevices(d) else listOf("watch_pro_2", "watch_3_pro"),
        loaderModelByte = if (d.size > LOADER_MODEL_OFFSET) d.u8(LOADER_MODEL_OFFSET) else 0,
        hasWidgetTrailer = hasTrailer,
    )
}

/** Validates an emoji font pack (`docs/emoji.md`) strictly matching the watch stub's boot rules. */
fun inspectEmojiPack(d: ByteArray): EmojiPackInfo {
    if (d.size < 16) throw InstallError.InvalidEmojiPack("file smaller than 16-byte header")
    if (d.le32(0) != 0L || d.le32(8) != 0L || d.le32(12) != 0L) {
        throw InstallError.InvalidEmojiPack("invalid emoji font header")
    }
    val count = d.le32(4)
    if (count !in 1L..1024L) throw InstallError.InvalidEmojiPack("glyph count $count out of range (1..1024)")
    val indexEnd = 16L + count * 16L
    if (indexEnd > d.size.toLong()) throw InstallError.InvalidEmojiPack("truncated glyph index")
    var prevCp = -1L
    for (i in 0 until count.toInt()) {
        val o = 16 + i * 16
        val cp = d.le32(o)
        val w = d.le16(o + 4)
        val h = d.le16(o + 6)
        val off = d.le32(o + 8)
        if (cp <= prevCp || cp > 0x10FFFFL) {
            throw InstallError.InvalidEmojiPack("codepoint order invalid at #$i")
        }
        if (w != 30 || h != 30) {
            throw InstallError.InvalidEmojiPack("glyph #$i is ${w}x${h}, watch requires 30x30")
        }
        val pxSize = w.toLong() * h.toLong() * 3L
        if (off < indexEnd || off + pxSize > d.size.toLong()) {
            throw InstallError.InvalidEmojiPack("glyph #$i pixels out of bounds")
        }
        prevCp = cp
    }
    return EmojiPackInfo(glyphCount = count.toInt(), totalBytes = d.size)
}

private fun check(r: ByteArray): ByteArray {
    if (r.isEmpty()) throw InstallError.Refused(0xFF)
    return when (r.u8(0)) {
        Status.OK.code -> r.copyOfRange(1, r.size)
        Status.BUSY.code -> throw InstallError.Busy
        Status.LATER.code -> {
            val ms = if (r.size >= 5) r.le32(1) else 1000L
            throw InstallError.Later(ms)
        }
        else -> throw InstallError.Refused(r.u8(0))
    }
}

suspend fun installed(s: Requester, slots: Int): Map<Int, PackageHeader> {
    val out = sortedMapOf<Int, PackageHeader>()
    for (slot in (0 until slots) + LOADER_SLOT) {
        parseHeader(check(s.call(Cmd.INFO, bytes(slot))))?.let { out[slot] = it }
    }
    return out
}

suspend fun uploadRawSlot(
    s: Requester,
    slot: Int,
    data: ByteArray,
    dataOpcode: Int = Cmd.DATA,
    progress: (Double) -> Unit,
) {
    check(s.call(Cmd.BEGIN, buf { u8(slot); le32(data.size.toLong()); le32(crc32(data)) }))
    for (off in data.indices step DATA_MAX) {
        val end = minOf(off + DATA_MAX, data.size)
        val r = check(s.call(dataOpcode, buf { le32(off.toLong()); add(data.copyOfRange(off, end)) }))
        if (r.size != 4 || r.le32(0) != end.toLong()) throw InstallError.Refused(0xFE)
        progress(end.toDouble() / data.size)
    }
    check(s.call(Cmd.END, bytes(0)))
}

/**
 * Installs a `.wp2app` package (App, App Loader, or figOS WASM).
 * Supports Watch Pro 2 & Watch 3 Pro (`0x90A9` DATA), 128 KiB loader checks (`stub >= 11`),
 * `WP2W` trailer stripping (`stub < 10`), 16/24 slots, and manual slot selection.
 */
suspend fun install(
    s: Requester,
    pkg: ByteArray,
    targetSlot: Int? = null,
    progress: (Double) -> Unit,
): Int {
    val ins = inspectPackage(pkg) ?: throw InstallError.NotAPackage
    val header = ins.header
    val st = stubInfo(s)

    val shellReply = runCatching {
        val r = s.call(Cmd.INFO, bytes(SHELL_SLOT), 2000)
        if (r.isNotEmpty() && r.u8(0) == Status.OK.code) parseHeader(r.copyOfRange(1, r.size)) else null
    }.getOrNull()
    val figOs = shellReply != null && shellReply.kind == KIND_SHELL

    if (header.isWasm) {
        if (!figOs) throw InstallError.FigOsRequired
        uploadRawSlot(s, WASM_SLOT, pkg, st.dataOpcode, progress)
        return WASM_SLOT
    }
    if (figOs && !header.isLoader) {
        throw InstallError.NotForFigOs
    }

    var file = pkg
    val slot = if (header.isLoader) {
        if (ins.loaderModelByte != loaderModelByteFor(st.model)) throw InstallError.WrongModel
        if (ins.imageSize > LOADER_SIZE_OLD && st.version < STUB_BIG_LOADER) {
            throw InstallError.LoaderTooBig(ins.imageSize, st.version)
        }
        LOADER_SLOT
    } else {
        if (st.modelKey !in ins.supportedModels) throw InstallError.WrongModel
        if (st.version < STUB_TRAILER && ins.hasWidgetTrailer) {
            file = stripTrailer(pkg)
        }
        if (targetSlot != null) {
            targetSlot
        } else {
            val slots = appSlots(st)
            val used = installed(s, slots)
            used.entries.firstOrNull { it.key < slots && it.value.name == header.name }?.key
                ?: (0 until slots).firstOrNull { it !in used }
                ?: throw InstallError.NoFreeSlot(slots)
        }
    }

    uploadRawSlot(s, slot, file, st.dataOpcode, progress)
    return slot
}

/** Installs an emoji pack (`.font`) to `EMOJI_SLOT` (0xFD, requires stub 15+). */
suspend fun installEmojiPack(
    s: Requester,
    fontBytes: ByteArray,
    progress: (Double) -> Unit,
): EmojiPackInfo {
    val info = inspectEmojiPack(fontBytes)
    val st = stubInfo(s)
    if (st.version < STUB_EMOJI) throw InstallError.EmojiRequiresStub15(st.version)
    uploadRawSlot(s, EMOJI_SLOT, fontBytes, st.dataOpcode, progress)
    return info
}

/** Removes the custom emoji pack (restores stock 52 emoji on next reboot). */
suspend fun removeEmojiPack(s: Requester) {
    val st = stubInfo(s)
    if (st.version < STUB_EMOJI) throw InstallError.EmojiRequiresStub15(st.version)
    check(s.call(Cmd.DELETE, bytes(EMOJI_SLOT)))
}

suspend fun remove(s: Requester, slot: Int) {
    check(s.call(Cmd.DELETE, bytes(slot)))
}

// ============================================================================
// Pure Slot-Based App Reordering Planner (ZERO Loader Reinstallation!)
// ============================================================================

sealed class SlotMoveStep {
    data class Write(val appName: String, val targetSlot: Int) : SlotMoveStep()
    data class Delete(val slot: Int, val appName: String) : SlotMoveStep()
}

/**
 * Plans the exact sequence of slot writes & deletes to put [desiredCachedOrder] into ascending
 * available slots WITHOUT touching uncached apps and WITHOUT ever touching slot `0xFF` (the loader).
 *
 * When a free slot exists, every move writes to the destination before deleting the source (safe
 * against mid-transfer BLE drops). If all slots are full and a cycle exists, deletes one cached
 * cycle member first (its verified bytes remain safely on the phone).
 */
object SlotReorderPlanner {
    fun plan(
        currentApps: Map<Int, String>,
        desiredCachedOrder: List<String>,
        totalSlots: Int,
    ): List<SlotMoveStep> {
        val movableNames = desiredCachedOrder.toSet()
        val movableCurrentSlots = currentApps.entries
            .filter { it.value in movableNames }
            .sortedBy { it.key }
            .map { it.key }

        if (movableCurrentSlots.size != desiredCachedOrder.size) {
            throw IllegalArgumentException("Desired order must match movable installed apps")
        }

        // Map each desired app to the exact ascending slot positions held by movable apps
        val targetSlotByApp = desiredCachedOrder.zip(movableCurrentSlots).toMap()

        val state = currentApps.toMutableMap() // live slot -> appName
        val steps = mutableListOf<SlotMoveStep>()

        fun slotOf(name: String): Int = state.entries.first { it.value == name }.key
        fun freeSlot(): Int? = (0 until totalSlots).firstOrNull { it !in state }

        // Keep moving until every movable app sits in its target slot
        var guard = 0
        while (guard++ < totalSlots * 4) {
            val misplaced = desiredCachedOrder.filter { slotOf(it) != targetSlotByApp.getValue(it) }
            if (misplaced.isEmpty()) break

            // 1. Prefer moving an app whose target slot is currently FREE (zero risk, write then delete!)
            val direct = misplaced.firstOrNull { targetSlotByApp.getValue(it) !in state }
            if (direct != null) {
                val from = slotOf(direct)
                val to = targetSlotByApp.getValue(direct)
                steps += SlotMoveStep.Write(direct, to)
                steps += SlotMoveStep.Delete(from, direct)
                state.remove(from)
                state[to] = direct
                continue
            }

            // 2. Cycle detected: break it safely via a free temp slot if available!
            val breaker = misplaced.first()
            val from = slotOf(breaker)
            val tmp = freeSlot()
            if (tmp != null) {
                steps += SlotMoveStep.Write(breaker, tmp)
                steps += SlotMoveStep.Delete(from, breaker)
                state.remove(from)
                state[tmp] = breaker
            } else {
                // All slots full: free `from` (we already verified breaker's bytes in local cache),
                // shift the cycle into `from`, then write `breaker` back at the end.
                steps += SlotMoveStep.Delete(from, breaker)
                state.remove(from)
                var hole = from
                while (true) {
                    val filler = misplaced.firstOrNull {
                        it != breaker && targetSlotByApp.getValue(it) == hole
                    } ?: break
                    val src = slotOf(filler)
                    steps += SlotMoveStep.Write(filler, hole)
                    steps += SlotMoveStep.Delete(src, filler)
                    state.remove(src)
                    state[hole] = filler
                    hole = src
                }
                steps += SlotMoveStep.Write(breaker, hole)
                state[hole] = breaker
            }
        }
        return steps
    }
}
