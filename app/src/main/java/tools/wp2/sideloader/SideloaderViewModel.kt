package tools.wp2.sideloader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tools.wp2.sideloader.ui.AppTheme
import tools.wp2.sideloader.wire.EmojiPackInfo
import tools.wp2.sideloader.wire.InstallError
import tools.wp2.sideloader.wire.KSession
import tools.wp2.sideloader.wire.LOADER_SLOT
import tools.wp2.sideloader.wire.LoaderState
import tools.wp2.sideloader.wire.OtaError
import tools.wp2.sideloader.wire.OtaImage
import tools.wp2.sideloader.wire.PackageHeader
import tools.wp2.sideloader.wire.PackageInspection
import tools.wp2.sideloader.wire.SlotMoveStep
import tools.wp2.sideloader.wire.SlotReorderPlanner
import tools.wp2.sideloader.wire.StockAuthError
import tools.wp2.sideloader.wire.StockSession
import tools.wp2.sideloader.wire.WASM_SLOT
import tools.wp2.sideloader.wire.WireError
import tools.wp2.sideloader.wire.checkOtaTarget
import tools.wp2.sideloader.wire.flashFirmware
import tools.wp2.sideloader.wire.formatVersion
import tools.wp2.sideloader.wire.hex
import tools.wp2.sideloader.wire.hexOrNull
import tools.wp2.sideloader.wire.inspectEmojiPack
import tools.wp2.sideloader.wire.inspectOtaImage
import tools.wp2.sideloader.wire.inspectPackage
import tools.wp2.sideloader.wire.install
import tools.wp2.sideloader.wire.installEmojiPack
import tools.wp2.sideloader.wire.readLoader
import tools.wp2.sideloader.wire.readWatchSecret
import tools.wp2.sideloader.wire.rebootWatchShell
import tools.wp2.sideloader.wire.remove
import tools.wp2.sideloader.wire.removeEmojiPack
import tools.wp2.sideloader.wire.stubInfo
import tools.wp2.sideloader.wire.uploadRawSlot

sealed interface SelectedFile {
    val fileName: String
    val bytes: ByteArray

    data class Package(
        override val fileName: String,
        override val bytes: ByteArray,
        val inspection: PackageInspection,
    ) : SelectedFile

    data class Firmware(
        override val fileName: String,
        override val bytes: ByteArray,
        val image: OtaImage,
    ) : SelectedFile

    data class EmojiPack(
        override val fileName: String,
        override val bytes: ByteArray,
        val info: EmojiPackInfo,
    ) : SelectedFile
}

sealed interface WatchStatus {
    data object Idle : WatchStatus
    data object Connecting : WatchStatus
    data class Ready(
        val watchName: String,
        val watchAddress: String,
        val loaderState: LoaderState,
    ) : WatchStatus
    data class StockFirmware(val watchName: String) : WatchStatus
    data class Error(val message: String) : WatchStatus
}

data class TransferProgress(
    val fraction: Float,
    val sentBytes: Int,
    val totalBytes: Int,
    val stage: String,
    val showKb: Boolean = true,
)

data class ReorderItem(
    val originalSlot: Int,
    val header: PackageHeader,
    val cached: Boolean,
)

class SideloaderViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("wp2_sideloader", Context.MODE_PRIVATE)
    private val pkgCache = PkgCache(File(app.filesDir, "pkg_cache"))
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    var watchStatus by mutableStateOf<WatchStatus>(WatchStatus.Idle)
        private set

    var selectedAddress by mutableStateOf(prefs.getString("watch_address", null))
        private set

    var selectedWatchLabel by mutableStateOf(prefs.getString("watch_name", null))
        private set

    var selectedFile by mutableStateOf<SelectedFile?>(null)
        private set

    var fileError by mutableStateOf<String?>(null)
        private set

    /** null = auto (update existing slot by name, else first free slot). */
    var targetSlot by mutableStateOf<Int?>(null)

    /** Reboot watch automatically after installing/removing an emoji pack. */
    var rebootAfterEmoji by mutableStateOf(true)

    var transfer by mutableStateOf<TransferProgress?>(null)
        private set

    var removingSlot by mutableStateOf<Int?>(null)
        private set

    var runningTool by mutableStateOf(false)
        private set

    var bannerSuccess by mutableStateOf<String?>(null)
        private set

    var bannerError by mutableStateOf<String?>(null)
        private set

    var scanningDevices by mutableStateOf(false)
        private set

    var discoveredDevices by mutableStateOf<List<DiscoveredWatch>>(emptyList())
        private set

    var scanError by mutableStateOf<String?>(null)
        private set

    var availableUpdate by mutableStateOf<UpdateInfo?>(null)
        private set

    var checkingUpdate by mutableStateOf(false)
        private set

    var appTheme by mutableStateOf(AppTheme.fromId(prefs.getString("app_theme", null)))
        private set

    var autoConnect by mutableStateOf(prefs.getBoolean("auto_connect", true))
        private set

    // Zero-loader-reinstall slot reordering state
    var reorderMode by mutableStateOf(false)
        private set

    val draftOrder = mutableStateListOf<ReorderItem>()

    var cachedPkgNames by mutableStateOf<Set<String>>(pkgCache.cachedNames())
        private set

    var cachedPkgCount by mutableStateOf(pkgCache.count())
        private set

    var pendingCacheTargetName by mutableStateOf<String?>(null)

    val logs = mutableStateListOf<String>()

    private var scanJob: Job? = null
    private var autoConnectAttempted = false

    val isBusy: Boolean
        get() = watchStatus is WatchStatus.Connecting || transfer != null || removingSlot != null || runningTool

    init {
        checkForUpdates(manual = false)
    }

    private fun refreshCacheState() {
        cachedPkgNames = pkgCache.cachedNames()
        cachedPkgCount = pkgCache.count()
    }

    fun clearLocalPkgCache() {
        pkgCache.clear()
        refreshCacheState()
        if (reorderMode) exitReorderMode()
        bannerSuccess = str(R.string.msg_cache_cleared)
        log("Local package cache cleared")
    }

    fun setTheme(theme: AppTheme) {
        if (appTheme == theme) return
        appTheme = theme
        prefs.edit().putString("app_theme", theme.id).apply()
    }

    fun setAutoConnectEnabled(enabled: Boolean) {
        if (autoConnect == enabled) return
        autoConnect = enabled
        prefs.edit().putBoolean("auto_connect", enabled).apply()
    }

    fun maybeAutoConnect(hasPermissions: Boolean) {
        if (autoConnectAttempted || !autoConnect || !hasPermissions) return
        if (watchStatus !is WatchStatus.Idle || isBusy) return
        autoConnectAttempted = true
        log("Auto-connecting to watch on startup...")
        connectAndRead(preferredAddress = selectedAddress)
    }

    private fun str(@StringRes id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    private fun localizeError(e: Throwable, @StringRes fallbackRes: Int): String = when (e) {
        is BleError -> when (e.kind) {
            BleError.Kind.OFF -> str(R.string.err_ble_off)
            BleError.Kind.NO_WATCH -> str(R.string.err_ble_no_watch)
            BleError.Kind.MISSING_GATT -> str(R.string.err_ble_missing_gatt)
            BleError.Kind.DROPPED -> str(R.string.err_ble_dropped)
            BleError.Kind.OTHER -> e.message ?: str(fallbackRes)
        }
        is InstallError.Busy -> str(R.string.err_install_busy)
        is InstallError.NoFreeSlot -> str(R.string.err_install_no_slot, e.slots)
        is InstallError.NotAPackage -> str(R.string.err_install_bad_pkg)
        is InstallError.WrongModel -> str(R.string.err_install_wrong_model)
        is InstallError.LoaderTooBig -> str(R.string.err_loader_too_big, (e.sizeBytes / 1024).toInt(), e.stubVersion)
        is InstallError.FigOsRequired -> str(R.string.err_figos_required)
        is InstallError.NotForFigOs -> str(R.string.err_not_for_figos)
        is InstallError.EmojiRequiresStub15 -> str(R.string.err_emoji_stub15, e.stubVersion)
        is InstallError.InvalidEmojiPack -> str(R.string.err_emoji_invalid, e.reason)
        is InstallError.Later -> str(R.string.err_install_later, (e.waitMs / 1000).coerceAtLeast(1))
        is InstallError.Refused -> str(R.string.err_install_refused, "%02X".format(e.status))
        is OtaError -> e.message ?: str(R.string.err_ota_generic)
        is StockAuthError -> e.message ?: str(R.string.err_ota_auth)
        is WireError.NoApp -> str(R.string.err_wire_no_app)
        is WireError.Refused -> str(R.string.err_wire_refused, "%02X".format(e.status))
        else -> e.message ?: str(fallbackRes)
    }

    fun log(msg: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "$ts  $msg"
        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (logs.size >= 200) logs.removeAt(0)
            logs.add(line)
        }
    }

    fun clearBanners() {
        bannerSuccess = null
        bannerError = null
    }

    fun dismissUpdate() {
        availableUpdate = null
    }

    fun checkForUpdates(manual: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        if (manual) clearBanners()
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    UpdateChecker.checkLatest(BuildConfig.VERSION_NAME)
                }
                if (found != null) {
                    availableUpdate = found
                    log("Update available: v${found.latestVersion} (${found.downloadUrl})")
                } else if (manual) {
                    bannerSuccess = str(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
                    log("App is up to date (v${BuildConfig.VERSION_NAME})")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Update check failed: ${e.message}")
                if (manual) {
                    bannerError = str(R.string.update_check_failed, e.message ?: "network error")
                }
            } finally {
                checkingUpdate = false
            }
        }
    }

    fun selectManualWatch(device: DiscoveredWatch) {
        selectedAddress = device.address
        selectedWatchLabel = device.name
        prefs.edit()
            .putString("watch_address", device.address)
            .putString("watch_name", device.name)
            .apply()
        log("Selected watch: ${device.name} [${device.address}]")
        connectAndRead(preferredAddress = device.address)
    }

    fun clearSavedWatch() {
        selectedAddress = null
        selectedWatchLabel = null
        prefs.edit().remove("watch_address").remove("watch_name").apply()
    }

    fun startDeviceScan() {
        scanJob?.cancel()
        scanError = null
        scanningDevices = true
        discoveredDevices = emptyList()
        scanJob = viewModelScope.launch {
            try {
                BleLink.scanNearbyDevices(getApplication(), durationMs = 6_000L) { list ->
                    discoveredDevices = list
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scanError = localizeError(e, R.string.err_scan_generic)
                log("Scan error: ${e.message}")
            } finally {
                scanningDevices = false
            }
        }
    }

    fun stopDeviceScan() {
        scanJob?.cancel()
        scanJob = null
        scanningDevices = false
    }

    fun connectAndRead(preferredAddress: String? = selectedAddress) {
        if (isBusy) return
        clearBanners()
        exitReorderMode()
        watchStatus = WatchStatus.Connecting
        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val state = withContext(Dispatchers.IO) {
                    withTimeout(35_000) {
                        link.connect(targetAddress = preferredAddress, scan = true)
                        val keyName = "k-${link.watchId}"
                        val cached = prefs.getString(keyName, null)
                        val (session, secret) = KSession.open(link, cached, register = false)
                        prefs.edit().putString(keyName, secret).apply()

                        var result = readLoader(session)
                        if (result == null && cached != null) {
                            log("Cached key rejected — requesting fresh AT GETSECRET...")
                            val (fresh, newSecret) = KSession.open(link, secretHex = null, register = false)
                            if (newSecret != cached) {
                                prefs.edit().putString(keyName, newSecret).apply()
                                result = readLoader(fresh)
                            }
                        }
                        result
                    }
                }
                val name = link.watchName ?: "CMF Watch Pro 2"
                val addr = link.watchAddress ?: preferredAddress ?: ""
                if (addr.isNotEmpty()) {
                    selectedAddress = addr
                    selectedWatchLabel = name
                    prefs.edit()
                        .putString("watch_address", addr)
                        .putString("watch_name", name)
                        .apply()
                }
                if (state == null) {
                    log("Stub did not respond (stock firmware or unsupported stub)")
                    watchStatus = WatchStatus.StockFirmware(name)
                } else {
                    log(
                        "Ready: ${state.stub.modelDisplayName} Stub v${state.stub.version}" +
                            (if (state.isFigOs) " [figOS]" else "") +
                            ", Loader=${state.loader?.crc?.let { "%08x".format(it) } ?: "none"}, " +
                            "apps=${state.apps.size}/${state.totalSlots}",
                    )
                    watchStatus = WatchStatus.Ready(name, addr, state)
                    targetSlot?.let { if (it >= state.totalSlots) targetSlot = null }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_connect_generic)
                log("Connect error: $msg")
                watchStatus = WatchStatus.Error(msg)
            } finally {
                link.disconnect()
            }
        }
    }

    /** Loads a `.wp2app`, `.bin` (AOTA firmware), or `.font` (emoji pack) file automatically. */
    fun loadFile(uri: Uri) {
        clearBanners()
        fileError = null
        viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    val name = queryFileName(ctx, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file.wp2app"
                    val stream = ctx.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException(str(R.string.err_file_open))
                    stream.use { input ->
                        val data = input.readBytes()
                        if (data.size > MAX_OTA_FILE_BYTES) {
                            throw IllegalArgumentException(str(R.string.err_file_too_large_mb, data.size / (1024 * 1024)))
                        }
                        name to data
                    }
                }

                // 1. Check for .wp2app package ("WP2A")
                val pkgIns = inspectPackage(bytes)
                if (pkgIns != null) {
                    selectedFile = SelectedFile.Package(fileName, bytes, pkgIns)
                    targetSlot = null
                    log(
                        "Loaded WP2A: $fileName -> ${pkgIns.header.name} v${formatVersion(pkgIns.header.version)} " +
                            "(${bytes.size} B, ${pkgIns.targetModelLabel}, ABI ${pkgIns.abiText}, CRC=${if (pkgIns.crcValid) "OK" else "BAD"})",
                    )
                    return@launch
                }

                // 2. Check for AOTA firmware image ("AOTA")
                if (bytes.size >= 4 && bytes.copyOf(4).contentEquals("AOTA".toByteArray())) {
                    val ota = withContext(Dispatchers.Default) { inspectOtaImage(bytes) }
                    selectedFile = SelectedFile.Firmware(fileName, bytes, ota)
                    targetSlot = null
                    log("Loaded AOTA firmware: $fileName -> board=${ota.board}, ver=${ota.version} (${bytes.size / 1024} KB)")
                    return@launch
                }

                // 3. Check for Emoji font pack (`.font` or valid 30x30 glyph header)
                val emojiResult = runCatching { inspectEmojiPack(bytes) }
                if (emojiResult.isSuccess) {
                    val info = emojiResult.getOrThrow()
                    selectedFile = SelectedFile.EmojiPack(fileName, bytes, info)
                    targetSlot = null
                    log("Loaded emoji pack: $fileName -> ${info.glyphCount} glyphs (${bytes.size / 1024} KB)")
                    return@launch
                }

                selectedFile = null
                fileError = if (fileName.endsWith(".font", ignoreCase = true)) {
                    localizeError(emojiResult.exceptionOrNull()!!, R.string.err_not_supported_file)
                } else {
                    str(R.string.err_not_supported_file, fileName)
                }
                log("Rejected $fileName (${bytes.size} B): unrecognized format")
            } catch (e: OtaError) {
                selectedFile = null
                fileError = e.message
                log("Rejected AOTA image: ${e.message}")
            } catch (e: Exception) {
                selectedFile = null
                fileError = e.message ?: str(R.string.err_file_read)
                log("File read error: ${e.message}")
            }
        }
    }

    /** Adds a `.wp2app` file to local cache so an already-installed app can be slot-reordered without touching the loader. */
    fun cacheFileForApp(uri: Uri, expectedAppName: String) {
        clearBanners()
        viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                val bytes = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException(str(R.string.err_file_open))
                }
                val ins = inspectPackage(bytes)
                if (ins == null || !ins.header.isApp || !ins.crcValid) {
                    bannerError = str(R.string.err_cache_bad_file)
                    return@launch
                }
                if (ins.header.name != expectedAppName) {
                    bannerError = str(R.string.err_cache_wrong_name, ins.header.name, expectedAppName)
                    return@launch
                }
                pkgCache.save(expectedAppName, bytes)
                refreshCacheState()
                if (reorderMode) {
                    for (i in draftOrder.indices) {
                        if (draftOrder[i].header.name == expectedAppName) {
                            draftOrder[i] = draftOrder[i].copy(cached = true)
                        }
                    }
                }
                bannerSuccess = str(R.string.msg_app_cached, expectedAppName)
                log("Cached $expectedAppName (${bytes.size} B) for slot sorting")
            } catch (e: Exception) {
                bannerError = e.message ?: str(R.string.err_file_read)
            }
        }
    }

    fun clearSelectedFile() {
        selectedFile = null
        fileError = null
        targetSlot = null
    }

    fun installSelected() {
        val sel = selectedFile ?: return
        if (isBusy) return
        when (sel) {
            is SelectedFile.Package -> installWp2Package(sel)
            is SelectedFile.EmojiPack -> installSelectedEmojiPack(sel)
            is SelectedFile.Firmware -> flashSelectedFirmware(sel)
        }
    }

    private fun installWp2Package(pkg: SelectedFile.Package) {
        if (!pkg.inspection.crcValid) {
            bannerError = str(R.string.err_crc_corrupt)
            return
        }
        clearBanners()
        val total = pkg.bytes.size
        transfer = TransferProgress(0f, 0, total, str(R.string.stage_connecting))
        val manualSlot = if (pkg.inspection.header.isApp) targetSlot else null

        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val (installedSlot, updatedState, watchName, watchAddr) = withContext(Dispatchers.IO) {
                    withTimeout(120_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(0f, 0, total, str(R.string.stage_auth))
                        }
                        val (session, secret) = KSession.open(link, secretHex = null, register = false)
                        prefs.edit().putString("k-${link.watchId}", secret).apply()

                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(
                                0f,
                                0,
                                total,
                                str(R.string.stage_sending_name, pkg.inspection.header.name),
                            )
                        }
                        log("Installing ${pkg.inspection.header.name} (${pkg.bytes.size} B)...")
                        val sendingStage = str(R.string.stage_sending)
                        val slot = install(session, pkg.bytes, targetSlot = manualSlot) { p ->
                            val sent = (p * total).toInt().coerceIn(0, total)
                            viewModelScope.launch(Dispatchers.Main) {
                                transfer = TransferProgress(
                                    fraction = p.toFloat().coerceIn(0f, 1f),
                                    sentBytes = sent,
                                    totalBytes = total,
                                    stage = sendingStage,
                                )
                            }
                        }
                        // Cache app bytes locally so slot-based reordering works without touching the loader!
                        if (pkg.inspection.header.isApp) {
                            pkgCache.save(pkg.inspection.header.name, pkg.bytes)
                        }
                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(1f, total, total, str(R.string.stage_refreshing))
                        }
                        val freshState = readLoader(session)
                        val name = link.watchName ?: "CMF Watch Pro 2"
                        val addr = link.watchAddress ?: selectedAddress ?: ""
                        Quad(slot, freshState, name, addr)
                    }
                }
                refreshCacheState()
                saveWatchMeta(watchName, watchAddr)
                if (updatedState != null) {
                    watchStatus = WatchStatus.Ready(watchName, watchAddr, updatedState)
                }
                val where = when (installedSlot) {
                    LOADER_SLOT -> str(R.string.slot_loader_name)
                    WASM_SLOT -> str(R.string.slot_figos_name)
                    else -> str(R.string.slot_number_name, installedSlot)
                }
                val okMsg = str(
                    R.string.msg_installed,
                    pkg.inspection.header.name,
                    formatVersion(pkg.inspection.header.version),
                    where,
                )
                log(okMsg)
                bannerSuccess = okMsg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_install_generic)
                log("Install error: $msg")
                bannerError = msg
            } finally {
                transfer = null
                link.disconnect()
            }
        }
    }

    private fun installSelectedEmojiPack(pack: SelectedFile.EmojiPack) {
        clearBanners()
        val total = pack.bytes.size
        transfer = TransferProgress(0f, 0, total, str(R.string.stage_connecting))

        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val doReboot = rebootAfterEmoji
                val (watchName, watchAddr) = withContext(Dispatchers.IO) {
                    withTimeout(300_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(0f, 0, total, str(R.string.stage_auth))
                        }
                        val (session, secret) = KSession.open(link, secretHex = null, register = false)
                        prefs.edit().putString("k-${link.watchId}", secret).apply()
                        val stage = str(R.string.stage_sending_emoji, pack.info.glyphCount)
                        log("Installing emoji pack (${pack.info.glyphCount} glyphs, ${total / 1024} KB)...")
                        installEmojiPack(session, pack.bytes) { p ->
                            val sent = (p * total).toInt().coerceIn(0, total)
                            viewModelScope.launch(Dispatchers.Main) {
                                transfer = TransferProgress(p.toFloat().coerceIn(0f, 1f), sent, total, stage)
                            }
                        }
                        if (doReboot) {
                            log("Sending AT REBOOT to activate emoji pack...")
                            rebootWatchShell(link)
                        }
                        (link.watchName ?: "CMF Watch") to (link.watchAddress ?: selectedAddress ?: "")
                    }
                }
                saveWatchMeta(watchName, watchAddr)
                val okMsg = if (doReboot) {
                    str(R.string.msg_emoji_installed_reboot, pack.info.glyphCount)
                } else {
                    str(R.string.msg_emoji_installed, pack.info.glyphCount)
                }
                log(okMsg)
                bannerSuccess = okMsg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_install_generic)
                log("Emoji pack error: $msg")
                bannerError = msg
            } finally {
                transfer = null
                link.disconnect()
            }
        }
    }

    private fun flashSelectedFirmware(fw: SelectedFile.Firmware) {
        clearBanners()
        val total = fw.bytes.size
        transfer = TransferProgress(0f, 0, total, str(R.string.stage_connecting), showKb = false)

        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val (watchName, watchAddr) = withContext(Dispatchers.IO) {
                    withTimeout(600_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        if (!link.hasOtaChannel()) {
                            throw OtaError.Refused(str(R.string.err_ota_no_channel))
                        }
                        val name = link.watchName
                        checkOtaTarget(fw.image, name)

                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(0f, 0, total, str(R.string.stage_ota_auth), showKb = false)
                        }
                        val stockKeyPref = "stock-k1-${link.watchId}"
                        val cachedK1 = prefs.getString(stockKeyPref, null)?.let(::hexOrNull)
                        val session = StockSession(link, mtu = link.currentMtu.coerceAtLeast(180))

                        var authed = false
                        if (cachedK1 != null) {
                            try {
                                log("Authenticating stock OTA session with cached key...")
                                session.authenticate(cachedK1)
                                authed = true
                            } catch (e: Exception) {
                                log("Cached stock key rejected (${e.message}), pairing fresh...")
                            }
                        }
                        if (!authed) {
                            val secretHex = readWatchSecret(link)
                            val secretBytes = hexOrNull(secretHex)
                                ?: throw OtaError.Refused("Invalid watch secret")
                            log("Pairing stock OTA session (confirm popup on watch if shown)...")
                            val freshK1 = session.pair(secretBytes)
                            prefs.edit().putString(stockKeyPref, freshK1.hex()).apply()
                        }

                        val stage = str(R.string.stage_ota_flashing, fw.image.version)
                        log("Starting firmware OTA: ${fw.fileName} (board=${fw.image.board}, ver=${fw.image.version})...")
                        session.flashFirmware(fw.bytes) { pct ->
                            viewModelScope.launch(Dispatchers.Main) {
                                transfer = TransferProgress(
                                    fraction = (pct / 100f).coerceIn(0f, 1f),
                                    sentBytes = (total.toLong() * pct / 100L).toInt(),
                                    totalBytes = total,
                                    stage = stage,
                                    showKb = false,
                                )
                            }
                        }
                        (name ?: "CMF Watch") to (link.watchAddress ?: selectedAddress ?: "")
                    }
                }
                saveWatchMeta(watchName, watchAddr)
                val okMsg = str(R.string.msg_ota_done, fw.image.version)
                log(okMsg)
                bannerSuccess = okMsg
                watchStatus = WatchStatus.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_ota_generic)
                log("OTA error: $msg")
                bannerError = msg
            } finally {
                transfer = null
                link.disconnect()
            }
        }
    }

    // ========================================================================
    // Zero-Loader-Reinstall Slot Reordering
    // ========================================================================

    fun enterReorderMode() {
        val ready = watchStatus as? WatchStatus.Ready ?: return
        if (ready.loaderState.apps.size < 2 || isBusy) return
        clearBanners()
        refreshCacheState()
        draftOrder.clear()
        ready.loaderState.apps.entries.sortedBy { it.key }.forEach { (slot, header) ->
            draftOrder.add(ReorderItem(slot, header, cached = header.name in cachedPkgNames))
        }
        reorderMode = true
    }

    fun exitReorderMode() {
        reorderMode = false
        draftOrder.clear()
    }

    fun moveAppUp(index: Int) {
        if (index <= 0 || index >= draftOrder.size) return
        if (!draftOrder[index].cached) return
        // Find previous cached item to swap with (uncached apps stay anchored in their slots)
        var target = index - 1
        while (target >= 0 && !draftOrder[target].cached) target--
        if (target < 0) return
        val tmp = draftOrder[index]
        draftOrder[index] = draftOrder[target]
        draftOrder[target] = tmp
    }

    fun moveAppDown(index: Int) {
        if (index < 0 || index >= draftOrder.lastIndex) return
        if (!draftOrder[index].cached) return
        var target = index + 1
        while (target < draftOrder.size && !draftOrder[target].cached) target++
        if (target >= draftOrder.size) return
        val tmp = draftOrder[index]
        draftOrder[index] = draftOrder[target]
        draftOrder[target] = tmp
    }

    fun applySlotOrder() {
        val ready = watchStatus as? WatchStatus.Ready ?: return
        if (isBusy || !reorderMode) return
        clearBanners()

        val desiredCached = draftOrder.filter { it.cached }.map { it.header.name }
        if (desiredCached.size < 2) {
            bannerError = str(R.string.err_reorder_need_cached)
            return
        }

        // Verify ALL cached bytes BEFORE opening BLE so a corrupted file can never touch the watch!
        val cachedBytes = mutableMapOf<String, ByteArray>()
        for (name in desiredCached) {
            val b = pkgCache.loadVerified(name)
            if (b == null) {
                bannerError = str(R.string.err_reorder_cache_missing, name)
                return
            }
            cachedBytes[name] = b
        }

        val currentMap = ready.loaderState.apps.mapValues { it.value.name }
        val steps = SlotReorderPlanner.plan(currentMap, desiredCached, ready.loaderState.totalSlots)
        if (steps.isEmpty()) {
            exitReorderMode()
            bannerSuccess = str(R.string.msg_order_unchanged)
            return
        }

        val totalWorkBytes = steps.sumOf { s ->
            when (s) {
                is SlotMoveStep.Write -> cachedBytes.getValue(s.appName).size
                is SlotMoveStep.Delete -> 128
            }
        }.coerceAtLeast(1)

        transfer = TransferProgress(0f, 0, totalWorkBytes, str(R.string.stage_connecting))

        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val (updatedState, watchName, watchAddr) = withContext(Dispatchers.IO) {
                    withTimeout(180_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(0f, 0, totalWorkBytes, str(R.string.stage_auth))
                        }
                        val (session, secret) = KSession.open(link, secretHex = null, register = false)
                        prefs.edit().putString("k-${link.watchId}", secret).apply()
                        val st = stubInfo(session)

                        log("Reordering ${desiredCached.size} apps by slot (${steps.size} steps, loader untouched)...")
                        var completedBytes = 0
                        steps.forEachIndexed { idx, step ->
                            when (step) {
                                is SlotMoveStep.Write -> {
                                    val data = cachedBytes.getValue(step.appName)
                                    val stage = str(R.string.stage_reorder_move, step.appName, step.targetSlot, idx + 1, steps.size)
                                    log("Step ${idx + 1}/${steps.size}: write ${step.appName} -> slot #${step.targetSlot}")
                                    uploadRawSlot(session, step.targetSlot, data, st.dataOpcode) { p ->
                                        val nowSent = completedBytes + (p * data.size).toInt()
                                        viewModelScope.launch(Dispatchers.Main) {
                                            transfer = TransferProgress(
                                                fraction = (nowSent.toFloat() / totalWorkBytes).coerceIn(0f, 1f),
                                                sentBytes = nowSent,
                                                totalBytes = totalWorkBytes,
                                                stage = stage,
                                            )
                                        }
                                    }
                                    completedBytes += data.size
                                }
                                is SlotMoveStep.Delete -> {
                                    log("Step ${idx + 1}/${steps.size}: free old slot #${step.slot} (${step.appName})")
                                    remove(session, step.slot)
                                    completedBytes += 128
                                }
                            }
                        }
                        withContext(Dispatchers.Main) {
                            transfer = TransferProgress(1f, totalWorkBytes, totalWorkBytes, str(R.string.stage_refreshing))
                        }
                        val fresh = readLoader(session)
                        Triple(fresh, link.watchName ?: "CMF Watch", link.watchAddress ?: selectedAddress ?: "")
                    }
                }
                exitReorderMode()
                saveWatchMeta(watchName, watchAddr)
                if (updatedState != null) {
                    watchStatus = WatchStatus.Ready(watchName, watchAddr, updatedState)
                }
                val okMsg = str(R.string.msg_order_saved)
                log(okMsg)
                bannerSuccess = okMsg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_reorder_failed)
                log("Slot reorder error: $msg")
                bannerError = msg
            } finally {
                transfer = null
                link.disconnect()
            }
        }
    }

    // ========================================================================
    // Watch Tools (Remove App, Remove Emoji Pack, Reboot Watch)
    // ========================================================================

    fun removeApp(slot: Int, name: String) {
        if (isBusy) return
        clearBanners()
        removingSlot = slot
        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                val (updatedState, watchName, watchAddr) = withContext(Dispatchers.IO) {
                    withTimeout(45_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        val (session, secret) = KSession.open(link, secretHex = null, register = false)
                        prefs.edit().putString("k-${link.watchId}", secret).apply()
                        log("Removing slot #$slot ($name)...")
                        remove(session, slot)
                        val fresh = readLoader(session)
                        Triple(fresh, link.watchName ?: "CMF Watch Pro 2", link.watchAddress ?: selectedAddress ?: "")
                    }
                }
                if (updatedState != null) {
                    watchStatus = WatchStatus.Ready(watchName, watchAddr, updatedState)
                }
                val okMsg = str(R.string.msg_removed, name, slot)
                log(okMsg)
                bannerSuccess = okMsg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = localizeError(e, R.string.err_remove_generic)
                log("Remove error: $msg")
                bannerError = msg
            } finally {
                removingSlot = null
                link.disconnect()
            }
        }
    }

    fun removeCustomEmojiPack() {
        if (isBusy) return
        clearBanners()
        runningTool = true
        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                withContext(Dispatchers.IO) {
                    withTimeout(35_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        val (session, secret) = KSession.open(link, secretHex = null, register = false)
                        prefs.edit().putString("k-${link.watchId}", secret).apply()
                        log("Removing custom emoji pack (slot 0xFD)...")
                        removeEmojiPack(session)
                        if (rebootAfterEmoji) {
                            log("Rebooting watch to restore stock emoji...")
                            rebootWatchShell(link)
                        }
                    }
                }
                bannerSuccess = str(R.string.msg_emoji_removed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                bannerError = localizeError(e, R.string.err_remove_generic)
            } finally {
                runningTool = false
                link.disconnect()
            }
        }
    }

    fun rebootWatch() {
        if (isBusy) return
        clearBanners()
        runningTool = true
        viewModelScope.launch {
            val link = BleLink(getApplication(), ::log)
            try {
                withContext(Dispatchers.IO) {
                    withTimeout(25_000) {
                        link.connect(targetAddress = selectedAddress, scan = true)
                        log("Sending AT REBOOT...")
                        rebootWatchShell(link)
                    }
                }
                bannerSuccess = str(R.string.msg_watch_rebooted)
                watchStatus = WatchStatus.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                bannerError = localizeError(e, R.string.err_connect_generic)
            } finally {
                runningTool = false
                link.disconnect()
            }
        }
    }

    private fun saveWatchMeta(name: String, addr: String) {
        if (addr.isNotEmpty()) {
            selectedAddress = addr
            selectedWatchLabel = name
            prefs.edit()
                .putString("watch_address", addr)
                .putString("watch_name", name)
                .apply()
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val MAX_OTA_FILE_BYTES = 70 * 1024 * 1024 // Up to 70 MB full AOTA firmware images
    }
}
