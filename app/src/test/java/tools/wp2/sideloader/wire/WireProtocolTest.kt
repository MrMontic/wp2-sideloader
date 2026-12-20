package tools.wp2.sideloader.wire

import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import tools.wp2.sideloader.PkgCache

private class FakeInstaller : Requester {
    val used = mutableMapOf<Int, ByteArray>()
    val calls = mutableListOf<Pair<Int, ByteArray>>()
    var beginStatus = Status.OK
    var stub = bytes(1) // stub 1 returns BAD_REQUEST for 0xFE
    var shellHeader: ByteArray? = null

    override suspend fun call(c2: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
        calls += c2 to payload
        return when (c2) {
            Cmd.INFO -> when (val slot = payload.u8(0)) {
                STUB_SLOT -> stub
                SHELL_SLOT -> shellHeader?.let { bytes(0) + it } ?: bytes(Status.BAD_REQUEST.code)
                else -> bytes(0) + (used[slot] ?: ByteArray(0))
            }
            Cmd.BEGIN -> bytes(beginStatus.code)
            Cmd.DATA, Cmd.DATA_WP3 -> buf { u8(0); le32(payload.le32(0) + payload.size - 4) }
            else -> bytes(0)
        }
    }
}

class WireProtocolTest {
    private val vectors: JSONObject by lazy {
        val text = javaClass.getResource("/vectors.json")?.readText()
            ?: error("Missing test resource /vectors.json")
        JSONObject(text)
    }
    private val pkgObj get() = vectors.getJSONObject("package")
    private val pkgBytes get() = hex(pkgObj.getString("hex"))
    private val headerBytes get() = hex(pkgObj.getString("info_reply_hex")).let { it.copyOfRange(1, it.size) }

    private fun namedHeader(c: Char) = headerBytes.copyOf().also { it[8] = c.code.toByte() }

    private fun buildSyntheticPkg(
        name: String,
        kind: Int = KIND_APP,
        imageSize: Int = 256,
        loaderModelByte: Int = 0,
        trailer: ByteArray = ByteArray(0),
    ): ByteArray {
        val body = ByteArray(imageSize) { ((it * 31) and 0xFF).toByte() }
        val hdr = ByteArray(64)
        "WP2A".toByteArray().copyInto(hdr, 0)
        hdr[4] = 1; hdr[5] = 0 // abi = 1
        hdr[6] = kind.toByte()
        hdr[7] = 3 // abi_minor = 3
        name.toByteArray().copyInto(hdr, 8)
        hdr[32] = 1 // version = 1
        val szBytes = buf { le32(imageSize.toLong()) }
        szBytes.copyInto(hdr, 36)
        val bodyCrc = buf { le32(crc32(body)) }
        bodyCrc.copyInto(hdr, 48)
        val hdrCrc = buf { le32(crc32(hdr.copyOfRange(0, 0x34))) }
        hdrCrc.copyInto(hdr, 52)
        hdr[0x38] = loaderModelByte.toByte()
        return hdr + body + trailer
    }

    private fun buildSyntheticEmojiFont(count: Int = 2, w: Int = 30, h: Int = 30): ByteArray {
        val glyphBytes = w * h * 3
        val indexEnd = 16 + count * 16
        val out = ByteArray(indexEnd + count * glyphBytes)
        buf { le32(0); le32(count.toLong()); le32(0); le32(0) }.copyInto(out, 0)
        for (i in 0 until count) {
            val o = 16 + i * 16
            val pxOff = indexEnd + i * glyphBytes
            buf {
                le32(0x1F600L + i)
                le16(w)
                le16(h)
                le32(pxOff.toLong())
                le16(33)
                le16(7)
            }.copyInto(out, o)
        }
        return out
    }

    private fun buildSyntheticAota(board: String = OTA_BOARD_WP2, withAgps: Boolean = true): ByteArray {
        val tempData = ByteArray(128) { 0x5A }
        val xml = "<ota><board_name>$board</board_name><version_code>0x10005</version_code>" +
            "<partition><file_name>TEMP.bin</file_name><file_size>0x80</file_size></partition></ota>"
        val xmlData = xml.toByteArray(Charsets.UTF_8)

        val start = 0x400
        val xmlOff = start
        val tempOff = xmlOff + xmlData.size
        val end = tempOff + tempData.size
        val agpsPayload = if (withAgps) ByteArray(32) { 0x11 } else ByteArray(0)
        val agpsBlock = if (withAgps) {
            "AGPS".toByteArray() + buf { le32(0); le32(agpsPayload.size.toLong()); le32(0); le32(0); le32(0) } + agpsPayload
        } else {
            ByteArray(0)
        }

        val img = ByteArray(end + agpsBlock.size)
        xmlData.copyInto(img, xmlOff)
        tempData.copyInto(img, tempOff)
        agpsBlock.copyInto(img, end)

        "AOTA".toByteArray().copyInto(img, 0)
        buf { le32(2) }.copyInto(img, 0x0C) // 2 entries
        buf { le16(start) }.copyInto(img, 0x12)
        buf { le32(end.toLong()) }.copyInto(img, 0x14)
        val dataCrc = CRC32().apply { update(img, start, end - start) }.value
        buf { le32(dataCrc) }.copyInto(img, 0x18)
        "1.0.0.73-fmc".toByteArray().copyInto(img, 0x40)
        board.toByteArray().copyInto(img, 0x60)

        fun writeEntry(idx: Int, name: String, off: Int, data: ByteArray) {
            val o = 0x200 + idx * 32
            name.toByteArray().copyInto(img, o)
            buf { le32(off.toLong()); le32(data.size.toLong()); le32(0); le32(crc32(data)) }.copyInto(img, o + 16)
        }
        writeEntry(0, "ota.xml", xmlOff, xmlData)
        writeEntry(1, "TEMP.bin", tempOff, tempData)

        val hdrCrc = CRC32().apply { update(img, 8, 0x400 - 8) }.value
        buf { le32(hdrCrc) }.copyInto(img, 4)
        return img
    }

    @Test
    fun sealAndFrameMatchPythonVectors() {
        val s = vectors.getJSONObject("seal")
        val key = hex(s.getString("key"))
        assertContentEquals(hex(s.getString("cipher")), seal(key, hex(s.getString("plain"))))
        assertContentEquals(hex(s.getString("plain")), open(key, hex(s.getString("cipher"))))

        val f = vectors.getJSONObject("frame")
        val fKey = hex(f.getString("key"))
        val raw = hex(f.getString("hex"))
        assertContentEquals(raw, frame(f.getInt("c2"), hex(f.getString("payload")), fKey))

        val parser = FrameParser()
        assertTrue(parser.feed(raw.copyOf(5)).isEmpty())
        val got = parser.feed(raw.copyOfRange(5, raw.size)).single()
        assertEquals(SYSTEM, got.c1)
        assertEquals(f.getInt("c2"), got.c2)
        assertContentEquals(hex(f.getString("payload")), open(fKey, got.body))
    }

    @Test
    fun inspectPackageValidatesHeaderAndImageCrc() {
        val ins = assertNotNull(inspectPackage(pkgBytes))
        assertEquals(pkgObj.getString("name"), ins.header.name)
        assertEquals(pkgObj.getInt("kind"), ins.header.kind)
        assertEquals(pkgObj.getLong("version"), ins.header.version)
        assertTrue(ins.headerCrcOk)
        assertTrue(ins.imageCrcOk)
        assertTrue(ins.crcValid)

        val corrupted = pkgBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        val badIns = assertNotNull(inspectPackage(corrupted))
        assertTrue(badIns.headerCrcOk)
        assertFalse(badIns.imageCrcOk)
        assertFalse(badIns.crcValid)
        assertNull(inspectPackage(ByteArray(64)))
    }

    @Test
    fun installPayloadsMatchPythonAndSupportManualSlot() = runBlocking {
        val f = FakeInstaller()
        f.used += mapOf(0 to namedHeader('x'), 1 to namedHeader('y'), 2 to namedHeader('z'))
        val seen = mutableListOf<Double>()
        assertEquals(3, install(f, pkgBytes) { seen += it })
        val writes = f.calls.filter { it.first != Cmd.INFO }.map { it.second.hex() }
        val data = pkgObj.getJSONArray("data_hex").let { a -> List(a.length()) { a.getString(it) } }
        assertEquals(listOf(pkgObj.getString("begin_hex")) + data + pkgObj.getString("end_hex"), writes)
        assertEquals(1.0, seen.last())

        val f2 = FakeInstaller()
        assertEquals(6, install(f2, pkgBytes, targetSlot = 6) {})
        assertEquals(6, f2.calls.first { it.first == Cmd.BEGIN }.second.u8(0))
    }

    @Test
    fun watch3ProUsesDataWp3AndSupports24Slots() = runBlocking {
        // 7-byte stub reply: OK, stub=20, abiMinor=4, model=MODEL_WP3(2)
        val f = FakeInstaller().apply { stub = bytes(0, 20, 0, 0, 0, 4, MODEL_WP3) }
        val st = stubInfo(f)
        assertEquals(20L, st.version)
        assertEquals(MODEL_WP3, st.model)
        assertEquals(24, appSlots(st))

        for (i in 0 until 16) f.used[i] = namedHeader('a' + (i % 26))
        val slot = install(f, pkgBytes) {}
        assertEquals(16, slot)
        assertTrue(f.calls.any { it.first == Cmd.DATA_WP3 }, "WP3 must use DATA_WP3 (0x90A9)")
        assertFalse(f.calls.any { it.first == Cmd.DATA }, "WP3 must NOT send 0x90A2")

        // Loader built for WP2 (byte 0x38 == 0) must be rejected on WP3
        val wp2Loader = buildSyntheticPkg("loader", kind = KIND_LOADER, imageSize = 1024, loaderModelByte = 0)
        assertFailsWith<InstallError.WrongModel> { install(f, wp2Loader) {} }
        val wp3Loader = buildSyntheticPkg("loader", kind = KIND_LOADER, imageSize = 1024, loaderModelByte = 2)
        assertEquals(LOADER_SLOT, install(f, wp3Loader) {})
    }

    @Test
    fun loader128KiBBudgetRequiresStub11AndStripsTrailerOnOldStub() = runBlocking {
        val bigLoader = buildSyntheticPkg("loader", kind = KIND_LOADER, imageSize = 80_000, loaderModelByte = 0)
        val oldStub = FakeInstaller().apply { stub = bytes(0, 10, 0, 0, 0, 4) }
        assertFailsWith<InstallError.LoaderTooBig> { install(oldStub, bigLoader) {} }

        val newStub = FakeInstaller().apply { stub = bytes(0, 11, 0, 0, 0, 4) }
        assertEquals(LOADER_SLOT, install(newStub, bigLoader) {})

        // WP2W trailer stripped on stub 9, kept on stub 10
        val trailer = "WP2W".toByteArray() + ByteArray(28) { 0x77 }
        val appWithTrailer = buildSyntheticPkg("weather", kind = KIND_APP, imageSize = 128, trailer = trailer)
        val ins = assertNotNull(inspectPackage(appWithTrailer))
        assertTrue(ins.hasWidgetTrailer)
        assertTrue(ins.crcValid)

        val stub9 = FakeInstaller().apply { stub = bytes(0, 9, 0, 0, 0, 4) }
        install(stub9, appWithTrailer) {}
        val sentSize9 = stub9.calls.first { it.first == Cmd.BEGIN }.second.le32(1)
        assertEquals((appWithTrailer.size - trailer.size).toLong(), sentSize9)

        val stub10 = FakeInstaller().apply { stub = bytes(0, 10, 0, 0, 0, 4) }
        install(stub10, appWithTrailer) {}
        val sentSize10 = stub10.calls.first { it.first == Cmd.BEGIN }.second.le32(1)
        assertEquals(appWithTrailer.size.toLong(), sentSize10)
    }

    @Test
    fun figOsDetectionAndWasmInstall() = runBlocking {
        val f = FakeInstaller().apply {
            stub = bytes(0, 19, 0, 0, 0, 4)
            shellHeader = buildSyntheticPkg("figos", kind = KIND_SHELL, imageSize = 64).copyOf(64)
        }
        val state = assertNotNull(readLoader(f))
        assertTrue(state.isFigOs)

        // Regular app refused on figOS
        assertFailsWith<InstallError.NotForFigOs> { install(f, pkgBytes) {} }

        // WASM app goes to WASM_SLOT (0xFB)
        val wasmPkg = buildSyntheticPkg("clock", kind = KIND_WASM, imageSize = 128)
        assertEquals(WASM_SLOT, install(f, wasmPkg) {})
    }

    @Test
    fun emojiPackValidationAndInstallRequiresStub15() = runBlocking {
        val goodFont = buildSyntheticEmojiFont(count = 3)
        val info = inspectEmojiPack(goodFont)
        assertEquals(3, info.glyphCount)

        // Bad glyph size rejected before touching watch
        assertFailsWith<InstallError.InvalidEmojiPack> {
            inspectEmojiPack(buildSyntheticEmojiFont(count = 1, w = 31, h = 30))
        }

        val stub14 = FakeInstaller().apply { stub = bytes(0, 14, 0, 0, 0, 4) }
        assertFailsWith<InstallError.EmojiRequiresStub15> { installEmojiPack(stub14, goodFont) {} }

        val stub15 = FakeInstaller().apply { stub = bytes(0, 15, 0, 0, 0, 4) }
        installEmojiPack(stub15, goodFont) {}
        assertEquals(EMOJI_SLOT, stub15.calls.first { it.first == Cmd.BEGIN }.second.u8(0))

        removeEmojiPack(stub15)
        assertEquals(EMOJI_SLOT, stub15.calls.last { it.first == Cmd.DELETE }.second.u8(0))
    }

    @Test
    fun slotReorderPlannerSwapsWithoutTouchingLoaderOrUncachedApps() {
        fun simulate(
            initial: Map<Int, String>,
            desired: List<String>,
            totalSlots: Int,
        ): Map<Int, String> {
            val steps = SlotReorderPlanner.plan(initial, desired, totalSlots)
            // Verify loader slot 0xFF is NEVER touched
            assertTrue(steps.none { (it as? SlotMoveStep.Write)?.targetSlot == LOADER_SLOT })
            assertTrue(steps.none { (it as? SlotMoveStep.Delete)?.slot == LOADER_SLOT })

            val live = initial.toMutableMap()
            for (s in steps) {
                when (s) {
                    is SlotMoveStep.Write -> {
                        assertFalse(s.targetSlot in live, "Must not overwrite occupied slot ${s.targetSlot}")
                        live[s.targetSlot] = s.appName
                    }
                    is SlotMoveStep.Delete -> {
                        assertEquals(s.appName, live.remove(s.slot))
                    }
                }
            }
            return live
        }

        // Case 1: Swap slot 0 and slot 1 with free slots available
        val res1 = simulate(mapOf(0 to "alpha", 1 to "beta"), listOf("beta", "alpha"), totalSlots = 16)
        assertEquals(mapOf(0 to "beta", 1 to "alpha"), res1)

        // Case 2: Mixed cached + uncached (slot 1 is uncached and stays untouched!)
        val res2 = simulate(
            mapOf(0 to "a", 1 to "UNCACHED", 2 to "b", 5 to "c"),
            listOf("c", "a", "b"),
            totalSlots = 16,
        )
        assertEquals("UNCACHED", res2[1])
        assertEquals(mapOf(0 to "c", 1 to "UNCACHED", 2 to "a", 5 to "b"), res2)

        // Case 3: 100% full watch (4/4 slots) — reverse all 4 apps cleanly!
        val res3 = simulate(
            mapOf(0 to "a", 1 to "b", 2 to "c", 3 to "d"),
            listOf("d", "c", "b", "a"),
            totalSlots = 4,
        )
        assertEquals(mapOf(0 to "d", 1 to "c", 2 to "b", 3 to "a"), res3)
    }

    @Test
    fun aotaFirmwareInspectorAndStockCryptoWork() {
        val wp2Img = buildSyntheticAota(board = OTA_BOARD_WP2, withAgps = true)
        val info2 = inspectOtaImage(wp2Img)
        assertEquals(OTA_BOARD_WP2, info2.board)
        assertEquals("1.0.0.73-fmc", info2.version)
        assertEquals(0x10005L, info2.versionCode)
        checkOtaTarget(info2, "CMF Watch Pro 2")
        assertFailsWith<OtaError.NotFlashable> { checkOtaTarget(info2, "CMF Watch 3 Pro") }

        // Missing AGPS trailer on WP2 rejected
        assertFailsWith<OtaError.NotFlashable> {
            inspectOtaImage(buildSyntheticAota(board = OTA_BOARD_WP2, withAgps = false))
        }

        // Watch 3 Pro image has no AGPS trailer
        val wp3Img = buildSyntheticAota(board = OTA_BOARD_WP3, withAgps = false)
        val info3 = inspectOtaImage(wp3Img)
        assertEquals(OTA_BOARD_WP3, info3.board)
        checkOtaTarget(info3, "CMF Watch 3 Pro")

        // Stock frame encode/decode round-trip
        val key = ByteArray(16) { (it + 1).toByte() }
        val payload = "hello-ota".toByteArray()
        val frames = stockFrames(StockCmd.OTA_BEGIN_REQ, payload, key, mtu = 180)
        assertEquals(1, frames.size)
        val decoded = assertNotNull(StockParser().feed(frames[0], key))
        assertEquals(StockCmd.OTA_BEGIN_REQ, decoded.first)
        assertContentEquals(payload, decoded.second)
    }

    @Test
    fun pkgCacheSavesAndVerifiesAppsOnly() {
        val dir = Files.createTempDirectory("wp2_cache_test").toFile()
        try {
            val cache = PkgCache(dir)
            val app = buildSyntheticPkg("gbwatch", kind = KIND_APP, imageSize = 256)
            val loader = buildSyntheticPkg("loader", kind = KIND_LOADER, imageSize = 256)
            cache.save("gbwatch", app)
            cache.save("loader", loader) // loaders are not cached as reorderable apps
            assertEquals(1, cache.count())
            assertTrue(cache.has("gbwatch"))
            assertNotNull(cache.loadVerified("gbwatch"))
            assertNull(cache.loadVerified("loader"))

            // Corrupt file on disk -> loadVerified returns null safely!
            File(dir, "${"gbwatch".toByteArray().hex()}.wp2app").writeBytes(app.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() })
            assertNull(cache.loadVerified("gbwatch"))

            cache.clear()
            assertEquals(0, cache.count())
        } finally {
            dir.deleteRecursively()
        }
    }
}
