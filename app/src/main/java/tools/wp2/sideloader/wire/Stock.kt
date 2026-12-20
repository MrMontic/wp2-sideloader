package tools.wp2.sideloader.wire

import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.channels.Channel as Queue

// Stock CMF Watch session protocol (Nothing X / Actions OTA).
// Ported from MIT-licensed fmctools/companion wire/Stock.kt.

object StockCmd {
    private fun k(c2: Int): Long = 0xFFFF_0000L or c2.toLong()
    val AUTH_PAIR_REQ = k(0x8047)
    val AUTH_PAIR_REP = k(0x0048)
    val AUTH_NAME = k(0x8049)
    val AUTH_MAC = k(0x0049)
    val AUTH_NONCE_REQ = k(0x804B)
    val AUTH_NONCE_REP = k(0x004C)
    val AUTH_CONFIRM_REQ = k(0x804D)
    val AUTH_CONFIRM_REP = k(0x0004)
    val AUTH_FAILED = k(0xA061)

    val OTA_BEGIN_REQ = k(0x9052)
    val OTA_BEGIN_REP = k(0xA052)
    val OTA_START_REQ = k(0x9040)
    val OTA_START_REP = k(0xA040)
    val OTA_CHUNK_REQ = k(0xA042)
    val OTA_CHUNK_WRITE = k(0x9042)
    val OTA_VERDICT = k(0xA041)
    val OTA_COMMIT = k(0x9041)
    val OTA_STATUS_43 = k(0xA043)
    val OTA_STATUS_44 = k(0xA044)

    val PLAIN = setOf(AUTH_PAIR_REQ, AUTH_PAIR_REP, OTA_CHUNK_WRITE, AUTH_FAILED)
    const val ZERO_KEY_REPLY = 0L
}

const val MARKER = 0xA5

object DataUuid {
    const val WRITE = "02F00000-0000-0000-0000-00000000FFE1"
    const val NOTIFY = "02F00000-0000-0000-0000-00000000FFE2"
}

object OtaUuid {
    const val WRITE = "02F00000-0000-0000-0000-00000000FF01"
    const val NOTIFY = "02F00000-0000-0000-0000-00000000FF02"
}

fun stockFrames(
    cmd: Long,
    payload: ByteArray,
    key: ByteArray?,
    mtu: Int = 180,
    plainSize: Int? = null,
): List<ByteArray> {
    val isPlain = cmd in StockCmd.PLAIN
    val size = if (isPlain) plainSize ?: (mtu - 20) else (mtu - 11) / 16 * 16 - 5
    val chunks = if (payload.isEmpty()) {
        listOf(ByteArray(0))
    } else {
        (payload.indices step size).map { off ->
            val ch = payload.copyOfRange(off, minOf(off + size, payload.size))
            if (isPlain) ch + buf { le32(crc32(ch)) } else seal(requireNotNull(key), ch)
        }
    }
    return chunks.mapIndexed { i, ch ->
        buf {
            u8(0xF5)
            be16(ch.size)
            be16((cmd shr 16).toInt())
            be16(chunks.size)
            be16(i + 1)
            be16((cmd and 0xFFFF).toInt())
            add(ch)
        }
    }
}

sealed class StockFailure : Exception() {
    data object BadFrame : StockFailure()
    data class CannotOpen(val cmd: Long) : StockFailure()
}

class StockParser {
    private class Partial(var expected: Int, var data: ByteArray)

    private val bufs = mutableMapOf<Long, Partial>()

    fun feed(f: ByteArray, key: ByteArray?): Pair<Long, ByteArray>? {
        if (f.size < 11 || f.u8(0) != 0xF5) throw StockFailure.BadFrame
        val len = f.be16(1)
        val cmd = (f.be16(3).toLong() shl 16) or f.be16(9).toLong()
        val count = f.be16(5)
        val index = f.be16(7)
        var payload = ByteArray(0)
        if (len > 0) {
            val rest = f.copyOfRange(11, f.size)
            if (cmd in StockCmd.PLAIN) {
                payload = rest.copyOf(minOf(maxOf(len - 4, 0), rest.size))
            } else {
                val body = rest.copyOf(minOf(len, rest.size))
                if (key == null || body.size != len) throw StockFailure.CannotOpen(cmd)
                payload = open(key, body) ?: throw StockFailure.CannotOpen(cmd)
            }
        }
        if (count <= 1) return cmd to payload
        val b = bufs[cmd] ?: Partial(1, ByteArray(0))
        if (index != b.expected) {
            if (index != 1) return null
            b.data = ByteArray(0)
        }
        b.data += payload
        b.expected = index + 1
        bufs[cmd] = b
        if (index != count) return null
        bufs.remove(cmd)
        return cmd to b.data
    }
}

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

fun pairRequest(random1: ByteArray, secret: ByteArray): ByteArray = random1 + sha256(random1, secret)

fun pairKey(random1: ByteArray, reply: ByteArray, secret: ByteArray): ByteArray? {
    if (reply.size < 48) return null
    val random2 = reply.copyOf(16)
    if (!reply.copyOfRange(16, 48).contentEquals(sha256(random2, secret))) return null
    return sha256(random1, random2, secret).copyOf(16)
}

fun sessionKey(nonce: ByteArray, k1: ByteArray): ByteArray = sha256(nonce, k1).copyOf(16)

sealed class StockAuthError(message: String) : Exception(message) {
    data object AuthFailed : StockAuthError("Watch refused stock session key")
    data object Rebind : StockAuthError("Watch bind popup was confirmed — retry pairing")
    data class Rejected(val why: String) : StockAuthError(why)
}

class StockSession(internal val link: Link, internal val mtu: Int = 180, key: ByteArray? = null) {
    @Volatile internal var key: ByteArray? = key
    private val parser = StockParser()
    internal val inbox = Queue<Pair<Long, ByteArray>>(Queue.UNLIMITED)

    init {
        link.onNotify { uuid, value ->
            if (uuid.uppercase() in setOf(DataUuid.NOTIFY, OtaUuid.NOTIFY, Uuid.CMD_NOTIFY)) {
                feed(value)
            }
        }
    }

    @Synchronized
    internal fun feed(value: ByteArray) {
        val got = try {
            parser.feed(value, key)
        } catch (e: StockFailure.CannotOpen) {
            if (e.cmd == StockCmd.AUTH_MAC) {
                val zero = ByteArray(16)
                val opened = runCatching { parser.feed(value, zero) }.getOrNull()
                if (opened != null) {
                    inbox.trySend(StockCmd.ZERO_KEY_REPLY to opened.second)
                }
            }
            return
        } catch (_: StockFailure.BadFrame) {
            return
        } ?: return
        inbox.trySend(got)
    }

    internal suspend fun send(cmd: Long, payload: ByteArray) {
        for (f in stockFrames(cmd, payload, key, mtu)) link.write(Uuid.CMD_WRITE, f)
    }

    internal suspend fun next(
        wanted: Set<Long>,
        timeoutMs: Long = 8000,
        auth: Boolean = false,
    ): Pair<Long, ByteArray> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val m = (if (left > 0) inbox.next(left) else null)
                ?: throw WireError.Timeout("No response for " + wanted.joinToString("/") { "%04X".format(it and 0xFFFF) })
            if (auth && m.first == StockCmd.AUTH_FAILED) throw StockAuthError.AuthFailed
            if (auth && m.first == StockCmd.ZERO_KEY_REPLY) throw StockAuthError.Rebind
            if (m.first in wanted) return m
        }
    }

    suspend fun pair(secret: ByteArray, attempts: Int = 3): ByteArray {
        for (attempt in 1..attempts) {
            key = null
            inbox.drain()
            val random1 = ByteArray(16).also(SecureRandom()::nextBytes)
            send(StockCmd.AUTH_PAIR_REQ, pairRequest(random1, secret))
            val (_, reply) = next(setOf(StockCmd.AUTH_PAIR_REP), auth = true)
            val k1 = pairKey(random1, reply, secret) ?: throw StockAuthError.Rejected("watch signature mismatch")
            key = k1
            send(StockCmd.AUTH_NAME, PHONE)
            try {
                try {
                    name(2000)
                } catch (_: WireError.Timeout) {
                    name(8000)
                }
                openSession(k1)
                return k1
            } catch (e: StockAuthError.Rebind) {
                if (attempt == attempts) throw e
            }
        }
        throw StockAuthError.Rebind
    }

    private suspend fun name(timeoutMs: Long) {
        send(StockCmd.AUTH_NAME, PHONE)
        next(setOf(StockCmd.AUTH_MAC), timeoutMs, auth = true)
    }

    suspend fun authenticate(k1: ByteArray) {
        key = k1
        inbox.drain()
        name(8000)
        openSession(k1)
    }

    private suspend fun openSession(k1: ByteArray) {
        send(StockCmd.AUTH_NONCE_REQ, bytes(MARKER))
        val (_, nonce) = next(setOf(StockCmd.AUTH_NONCE_REP), auth = true)
        key = sessionKey(nonce, k1)
        send(StockCmd.AUTH_CONFIRM_REQ, bytes(MARKER))
        next(setOf(StockCmd.AUTH_CONFIRM_REP), auth = true)
    }

    private companion object {
        val PHONE = bytes(MARKER) + "wp2".toByteArray()
    }
}
