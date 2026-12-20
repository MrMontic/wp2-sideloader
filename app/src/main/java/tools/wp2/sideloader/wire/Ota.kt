package tools.wp2.sideloader.wire

import java.util.zip.CRC32

// Full firmware OTA updater over Actions BLE OTA channel (FF01 / FF02).
// Ported from MIT-licensed fmctools/companion wire/Ota.kt.

sealed class OtaError(message: String) : Exception(message) {
    data class NotFlashable(val why: String) : OtaError("Not a flashable AOTA image: $why")
    class Refused(message: String) : OtaError(message)
    class Rejected(message: String) : OtaError(message)
    class Stopped(message: String) : OtaError(message)
    data object Stalled : OtaError("Watch stopped requesting OTA data")
}

const val OTA_BOARD_WP2 = "jx402_01_3089c"
const val OTA_BOARD_WP3 = "jx402_08"

private val BOARD_AGPS = mapOf(
    OTA_BOARD_WP2 to true,
    OTA_BOARD_WP3 to false,
)

data class OtaImage(
    val board: String,
    val version: String,
    val versionCode: Long?,
    val totalBytes: Int,
) {
    val modelDisplayName: String
        get() = when (board) {
            OTA_BOARD_WP3 -> "CMF Watch 3 Pro"
            OTA_BOARD_WP2 -> "CMF Watch Pro 2"
            else -> board
        }
}

fun isWatch3Pro(watchName: String?): Boolean =
    watchName?.contains("3 pro", ignoreCase = true) == true ||
        watchName?.contains("watch 3", ignoreCase = true) == true

fun watchBoard(watchName: String?): String? = when {
    isWatch3Pro(watchName) -> OTA_BOARD_WP3
    watchName?.contains("watch pro 2", ignoreCase = true) == true -> OTA_BOARD_WP2
    else -> null
}

/**
 * Verifies every AOTA checksum, partition table entry, `ota.xml` manifest, `TEMP.bin`, and AGPS trailer
 * before a single byte is sent to the watch.
 */
fun inspectOtaImage(d: ByteArray): OtaImage {
    fun need(ok: Boolean, why: () -> String) {
        if (!ok) throw OtaError.NotFlashable(why())
    }
    fun ascii(off: Int, len: Int): String {
        val s = d.copyOfRange(off, minOf(off + len, d.size))
        return String(s.copyOf(s.indexOf(0).takeIf { it >= 0 } ?: s.size), Charsets.UTF_8)
    }
    fun sub(a: Int, b: Int) = d.copyOfRange(a, b)
    fun crc(a: Int, b: Int) = CRC32().apply { update(d, a, b - a) }.value

    val hdr = 0x400
    val table = 0x200
    need(d.size >= hdr) { "file too small" }
    need(ascii(0, 4) == "AOTA") { "missing AOTA magic" }
    need(crc(8, hdr) == d.le32(4)) { "header checksum mismatch" }
    val count = d.le32(0x0C)
    need(count in 1..((hdr - table) / 32).toLong()) { "bad entry count $count" }
    val start = d.le16(0x12)
    val end = d.le32(0x14)
    need(start >= hdr && start <= end && end <= d.size) { "invalid data bounds" }
    need(crc(start, end.toInt()) == d.le32(0x18)) { "data checksum mismatch" }
    val board = ascii(0x60, 28)
    val agps = BOARD_AGPS[board] ?: throw OtaError.NotFlashable("unknown board \"$board\"")

    class Entry(val name: String, val off: Long, val size: Long, val flags: Long, val crc: Long)
    val entries = (0 until count.toInt()).map { i ->
        val o = table + i * 32
        Entry(ascii(o, 16), d.le32(o + 16), d.le32(o + 20), d.le32(o + 24), d.le32(o + 28))
    }
    val seen = mutableSetOf<String>()
    var prev = start.toLong()
    for (e in entries.sortedBy { it.off }) {
        need(
            e.name.isNotEmpty() && e.name !in seen && e.flags == 0L && e.size > 0 &&
                e.off >= prev && e.off + e.size <= end,
        ) { "partition \"${e.name}\" out of place" }
        need(crc(e.off.toInt(), (e.off + e.size).toInt()) == e.crc) { "checksum mismatch in ${e.name}" }
        seen += e.name
        prev = e.off + e.size
    }
    val x = entries.firstOrNull { it.name == "ota.xml" }?.takeIf { it.size <= 65536 }
        ?: throw OtaError.NotFlashable("missing ota.xml")
    val xml = String(sub(x.off.toInt(), (x.off + x.size).toInt()), Charsets.UTF_8)
    fun number(s: String) = if (s.startsWith("0x")) s.drop(2).toLongOrNull(16) else s.toLongOrNull()
    fun tag(name: String, from: String = xml) =
        Regex("<$name>\\s*([^<]*?)\\s*</$name>").find(from)?.groupValues?.get(1)

    need(tag("board_name") == board) { "ota.xml board mismatch" }
    val declared = Regex("<partition>([\\s\\S]*?)</partition>").findAll(xml).map {
        (tag("file_name", it.groupValues[1]) ?: "") to tag("file_size", it.groupValues[1])?.let(::number)
    }.toList()
    val parts = entries.filter { it.name != "ota.xml" }
    need(declared.size == parts.size && parts.all { p -> declared.any { it.first == p.name && it.second == p.size } }) {
        "ota.xml does not match partition table"
    }
    need("TEMP.bin" in seen) { "missing TEMP.bin" }

    val e = end.toInt()
    val trailer = d.size - e
    if (agps) {
        need(
            trailer > 24 && ascii(e, 4) == "AGPS" &&
                d.le32(e + 8) + (d.le32(e + 12) shl 32) == (trailer - 24).toLong(),
        ) { "missing AGPS trailer (emulator-only image?)" }
    } else {
        need(trailer == 0) { "unexpected trailing bytes after partitions" }
    }
    return OtaImage(board, ascii(0x40, 32), tag("version_code")?.let(::number), d.size)
}

fun checkOtaTarget(info: OtaImage, watchName: String?) {
    val board = watchBoard(watchName)
        ?: throw OtaError.Refused("\"${watchName ?: "unknown watch"}\" has an unrecognized board")
    if (info.board != board) {
        throw OtaError.NotFlashable("image is for board \"${info.board}\", but \"$watchName\" needs \"$board\"")
    }
}

private const val OTA_CHUNK = 224

private suspend fun StockSession.sendOta(cmd: Long, payload: ByteArray) {
    for (f in stockFrames(cmd, payload, key, mtu, OTA_CHUNK)) link.write(OtaUuid.WRITE, f)
}

suspend fun StockSession.flashFirmware(image: ByteArray, progress: (Int) -> Unit) {
    inbox.drain()
    send(StockCmd.OTA_BEGIN_REQ, bytes(MARKER))
    val (_, r1) = next(setOf(StockCmd.OTA_BEGIN_REP), 6000)
    when (r1.firstOrNull()?.toInt()) {
        1 -> {}
        0x0C -> throw OtaError.Refused("Watch battery is below 20% — charge it and try again")
        else -> throw OtaError.Refused("Watch refused OTA start (${r1.hex()})")
    }
    sendOta(StockCmd.OTA_START_REQ, bytes(0x01, 0x00, 0x00, 0x5A))
    val (_, r2) = next(setOf(StockCmd.OTA_START_REP), 5000)
    if (r2.firstOrNull()?.toInt() != 1) throw OtaError.Refused("Watch refused OTA init (${r2.hex()})")
    var served = 0L
    val wanted = setOf(StockCmd.OTA_CHUNK_REQ, StockCmd.OTA_VERDICT, StockCmd.OTA_STATUS_43, StockCmd.OTA_STATUS_44)
    while (true) {
        val (cmd, p) = try {
            next(wanted, 120_000)
        } catch (_: WireError.Timeout) {
            throw OtaError.Stalled
        }
        when (cmd) {
            StockCmd.OTA_VERDICT -> {
                runCatching { send(StockCmd.OTA_COMMIT, bytes(MARKER)) }
                if (p.firstOrNull()?.toInt() != 1) {
                    throw OtaError.Rejected("Watch rejected firmware image (${p.hex()})")
                }
                progress(100)
                return
            }
            StockCmd.OTA_CHUNK_REQ -> {
                if (p.size < 8) continue
                val off = p.be32(0)
                val len = p.be32(4)
                if (off == 0L && len == 0L) {
                    runCatching { send(StockCmd.OTA_COMMIT, bytes(MARKER)) }
                    progress(100)
                    return
                }
                if (off >= image.size) continue
                val end = minOf(off + len, image.size.toLong())
                sendOta(StockCmd.OTA_CHUNK_WRITE, image.copyOfRange(off.toInt(), end.toInt()))
                served += end - off
                progress(minOf(if (p.size > 8) p.u8(8) else (served * 100 / image.size).toInt(), 99))
            }
            else -> throw OtaError.Stopped("Watch aborted OTA (%04X %s)".format(cmd and 0xFFFF, p.hex()))
        }
    }
}
