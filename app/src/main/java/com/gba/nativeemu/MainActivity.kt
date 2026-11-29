package com.gba.nativeemu

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.hardware.input.InputManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gba.nativeemu.core.GbaBridge
import com.gba.nativeemu.core.EmulationRunner
import com.gba.nativeemu.core.RomInfo
import com.gba.nativeemu.cheat.CheatRepository
import com.gba.nativeemu.core.RomManager
import com.gba.nativeemu.storage.EmulatorSettings
import com.gba.nativeemu.storage.SaveRepository
import com.gba.nativeemu.storage.SettingsManager
import com.gba.nativeemu.ui.*
import com.gba.nativeemu.ui.theme.GbaNativeTheme
import java.io.File

class MainActivity : ComponentActivity(), InputManager.InputDeviceListener {
    companion object {
        // The native core lives for the whole process; keep the identity of the
        // running game with it so a recreated Activity does not lose track of it.
        @Volatile private var sessionGameId: String? = null
        @Volatile private var sessionTitle: String? = null
    }
    private var incomingUri by mutableStateOf<Uri?>(null)
    @Volatile private var loadingCore = false
    private var pendingBinding by mutableStateOf<Int?>(null)
    private var showControllerBindings by mutableStateOf(false)
    private lateinit var bindings: android.content.SharedPreferences

    private lateinit var romManager: RomManager
    private lateinit var saveRepository: SaveRepository
    private lateinit var cheatRepository: CheatRepository
    private lateinit var settingsManager: SettingsManager
    private var currentGameTitle: String?
        get() = sessionGameId
        set(value) { sessionGameId = value; if (value == null) sessionTitle = null }
    @Volatile private var gameActive = false
    private var buttonMask = 0
    private var axisMask = 0
    private val physicalKeyMask = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        incomingUri = if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) intent.data else null
        setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))

        try {
            // Keep screen on during gameplay
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            // Safe display: never extend into camera notch / punch hole area
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }

            bindings = getSharedPreferences("controller_bindings", MODE_PRIVATE)
            (getSystemService(INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, null)
            romManager = RomManager(this)
            saveRepository = SaveRepository(this)
            cheatRepository = CheatRepository(this)
            settingsManager = SettingsManager(this)
            if (GbaBridge.isLibraryLoaded && currentGameTitle != null) {
                if (GbaBridge.nativeIsRomLoaded()) settingsManager.selectGame(currentGameTitle)
                else currentGameTitle = null
            }

            // Initialize Native Core & Audio safely
            if (GbaBridge.isLibraryLoaded) {
                try {
                    GbaBridge.nativeInit(filesDir.absolutePath)
                } catch (t: Throwable) {
                    android.util.Log.e("MainActivity", "Error in nativeInit", t)
                }
            }

            // Check if opened via intent (e.g. user tapped a .gba file in file manager)
            // Intent loading is performed asynchronously from the composition.
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "Error during onCreate setup", t)
        }

        setContent {
            GbaNativeTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Black
                ) {
                    if (!GbaBridge.isLibraryLoaded) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    "⚠️ Lỗi khởi tạo Engine Native",
                                    color = Color(0xFFFF5252),
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    GbaBridge.loadError ?: "Không thể nạp libgba_native.so",
                                    color = Color.White,
                                    fontSize = 14.sp
                                )
                            }
                        }
                        return@Surface
                    }

                    var isRomLoaded by remember { mutableStateOf(GbaBridge.nativeIsRomLoaded() && currentGameTitle != null) }
                    var currentTitle by remember { mutableStateOf(sessionTitle ?: "GBA Game") }
                    val recentRoms = remember { mutableStateListOf<RomInfo>().apply { addAll(romManager.getRecentRoms()) } }
                    var settings by remember { mutableStateOf(settingsManager.loadSettings()) }
                    val scope = rememberCoroutineScope()
                    var loading by remember { mutableStateOf(false) }
                    var readingRom by remember { mutableStateOf(false) }
                    var loadingMessage by remember { mutableStateOf("Đang mở ROM…") }
                    var romError by remember { mutableStateOf<String?>(null) }
                    var importJob by remember { mutableStateOf<Job?>(null) }
                    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
                    suspend fun open(info: RomInfo) {
                        loading = true
                        loadingMessage = "Đang khởi tạo game…"
                        try {
                            if (loadGame(info)) {
                                currentTitle = info.title; sessionTitle = info.title; isRomLoaded = true
                                settings = settingsManager.loadSettings()
                                recentRoms.clear(); recentRoms.addAll(romManager.getRecentRoms())
                            } else {
                                isRomLoaded = GbaBridge.nativeIsRomLoaded()
                                Toast.makeText(this@MainActivity, "Không mở được ROM", Toast.LENGTH_LONG).show()
                            }
                        } finally { loading = false }
                    }
                    suspend fun importAndOpen(uri: Uri) {
                        loading = true; readingRom = true
                        romError = null
                        loadingMessage = "Đang đọc ROM… Nếu chọn Drive, hãy chờ tệp tải xuống."
                        try {
                            val info = romManager.importRomWithTimeout(uri) { bytes ->
                                mainHandler.post {
                                    if (readingRom && importJob?.isActive == true) {
                                        loadingMessage = "Đang đọc ROM: ${bytes / (1024 * 1024)} MB"
                                    }
                                }
                            }
                            readingRom = false
                            loadingMessage = "Đang khởi tạo game…"
                            open(info)
                        } catch (e: TimeoutCancellationException) {
                            romError = "Đọc ROM quá lâu. Nếu tệp ở Google Drive, hãy tải file .gba về Downloads/bộ nhớ máy rồi chọn lại."
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            romError = e.localizedMessage ?: "Không đọc được ROM. Hãy chọn lại file .gba."
                        } finally {
                            readingRom = false; loading = false
                        }
                    }
                    fun startImport(uri: Uri) {
                        val previous = importJob
                        importJob = scope.launch {
                            previous?.cancelAndJoin()
                            importAndOpen(uri)
                        }
                    }
                    LaunchedEffect(incomingUri) {
                        incomingUri?.let { uri ->
                            incomingUri = null
                            startImport(uri)
                        }
                    }

                    // Apply requested screen orientation whenever orientationMode changes
                    LaunchedEffect(settings.orientationMode) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }

                    // SAF Launcher for Opening ROM
                    val openRomLauncher = rememberLauncherForActivityResult(
                        contract = LocalRomDocumentContract()
                    ) { uri: Uri? ->
                        if (uri != null) {
                            startImport(uri)
                        }
                    }

                    val bootRomLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        val id = currentGameTitle
                        if (uri != null && id != null) scope.launch {
                            val result = withContext(Dispatchers.IO) { runCatching {
                                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                                    val output = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(4096)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(output.size() + count <= 16384) { "Boot ROM quá lớn" }
                                        output.write(buffer, 0, count)
                                    }
                                    output.toByteArray()
                                } ?: error("Không đọc được file")
                                require(bytes.size in listOf(256, 2304, 16384)) { "Kích thước boot ROM không hợp lệ" }
                                val folder = File(filesDir, "bios").apply { mkdirs() }
                                val temporary = File.createTempFile("boot-", ".bin", folder).apply { writeBytes(bytes) }
                                if (!GbaBridge.nativeLoadBootRom(temporary.path)) {
                                    temporary.delete(); error("Boot ROM không phù hợp hệ máy")
                                }
                                saveRepository.clearSession(id)
                                cheatRepository.applyActiveCheats(id)
                                temporary.path
                            } }
                            result.onSuccess { path ->
                                val previous = settings.bootRomPath
                                if (previous.isNotBlank() && previous != path) {
                                    // Only remove copies this app created for the old boot ROM.
                                    val old = File(previous)
                                    if (old.parentFile == File(filesDir, "bios")) old.delete()
                                }
                                settings = settings.copy(bootRomPath = path)
                                settingsManager.saveSettings(settings)
                            }
                            Toast.makeText(this@MainActivity, result.fold({ "Đã nạp boot ROM và khởi động lại game" }, { it.message }), Toast.LENGTH_LONG).show()
                        }
                    }

                    // SAF Launcher for Exporting .sav
                    val exportSaveLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
                    ) { uri: Uri? ->
                        val title = currentGameTitle
                        if (uri != null && title != null) scope.launch {
                            val ok = withContext(Dispatchers.IO) { saveRepository.exportBatterySaveToUri(title, uri) }
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "Save file exported successfully!" else "Failed to export save",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    // SAF Launcher for Importing .sav
                    val importSaveLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenDocument()
                    ) { uri: Uri? ->
                        val title = currentGameTitle
                        if (uri != null && title != null) scope.launch {
                            val ok = withContext(Dispatchers.IO) { saveRepository.importBatterySaveFromUri(title, uri) }
                            if (ok) {
                                cheatRepository.applyActiveCheats(title)
                            }
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "Save file imported & restored!" else "Failed to import save",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    // SAF Launcher for Exporting .json
                    val exportJsonLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.CreateDocument("application/json")
                    ) { uri: Uri? ->
                        val title = currentGameTitle ?: currentTitle
                        if (uri != null && title.isNotBlank()) scope.launch {
                            val layoutPortrait = settingsManager.loadLayout(false)
                            val layoutLandscape = settingsManager.loadLayout(true)
                            val cheatsArr = cheatRepository.cheatsToJsonArray(cheatRepository.getCheats(title))
                            val ok = withContext(Dispatchers.IO) { saveRepository.exportAllDataToJsonUri(title, uri, settings, layoutPortrait, layoutLandscape, cheatsArr) }
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "✅ Đã xuất dữ liệu JSON thành công!" else "❌ Lỗi xuất file JSON",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    // SAF Launcher for Importing .json
                    val importJsonLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenDocument()
                    ) { uri: Uri? ->
                        val title = currentGameTitle ?: currentTitle
                        if (uri != null && title.isNotBlank()) scope.launch {
                            val res = withContext(Dispatchers.IO) { saveRepository.importAllDataFromJsonUri(title, uri) }
                            if (res.success) {
                                res.newSettings?.let {
                                    settings = it
                                    settingsManager.saveSettings(it)
                                }
                                res.newLayoutPortrait?.let { settingsManager.saveLayout(false, it) }
                                res.newLayoutLandscape?.let { settingsManager.saveLayout(true, it) }
                                res.importedCheatsArray?.let { arr ->
                                    val cheats = cheatRepository.jsonArrayToCheats(arr)
                                    cheatRepository.saveCheats(title, cheats)
                                    cheatRepository.applyActiveCheats(title)
                                } ?: run {
                                    if (res.batteryRestored) {
                                        cheatRepository.applyActiveCheats(title)
                                    }
                                }
                                val statusMsg = buildString {
                                    append("✅ Đã khôi phục dữ liệu từ JSON!")
                                    if (res.batteryRestored) append(" (Có file Pin .sav)")
                                    if (res.statesRestoredCount > 0) append(" (${res.statesRestoredCount} Save slot)")
                                    if (res.importedCheatsArray != null && res.importedCheatsArray.length() > 0) {
                                        append(" (${res.importedCheatsArray.length()} Cheat)")
                                    }
                                }
                                Toast.makeText(this@MainActivity, statusMsg, Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this@MainActivity, "❌ Lỗi nhập JSON: ${res.errorMessage ?: "Không đọc được dữ liệu"}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }

                    if (showControllerBindings) {
                        AlertDialog(
                            onDismissRequest = { showControllerBindings = false; pendingBinding = null },
                            title = { Text("Ánh xạ tay cầm") },
                            text = {
                                Column(Modifier.onPreviewKeyEvent { captureBinding(it.nativeKeyEvent) }.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                                    Text(if (pendingBinding == null) "Chọn nút, rồi nhấn phím trên tay cầm." else "Đang chờ phím tay cầm…", fontSize = 12.sp)
                                    listOf("A" to GbaBridge.KEY_A, "B" to GbaBridge.KEY_B,
                                        "Start" to GbaBridge.KEY_START, "Select" to GbaBridge.KEY_SELECT,
                                        "L" to GbaBridge.KEY_L, "R" to GbaBridge.KEY_R,
                                        "Lên" to GbaBridge.KEY_UP, "Xuống" to GbaBridge.KEY_DOWN,
                                        "Trái" to GbaBridge.KEY_LEFT, "Phải" to GbaBridge.KEY_RIGHT).chunked(2).forEach { row ->
                                        Row {
                                            row.forEach { (label, mask) ->
                                                val isWaiting = pendingBinding == mask
                                                Button(
                                                    onClick = { pendingBinding = mask },
                                                    modifier = Modifier.weight(1f).padding(2.dp),
                                                    colors = if (isWaiting) androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Color(0xFFFF9100)) else androidx.compose.material3.ButtonDefaults.buttonColors()
                                                ) { Text(if (isWaiting) "$label (Nhấn phím…)" else label) }
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = { TextButton(onClick = { showControllerBindings = false; pendingBinding = null }) { Text("Đóng") } },
                            dismissButton = { TextButton(onClick = { bindings.edit().clear().apply(); pendingBinding = null }) { Text("Mặc định") } }
                        )
                    }

                    romError?.let { message ->
                        AlertDialog(onDismissRequest = { romError = null },
                            title = { Text("Không đọc được ROM") }, text = { Text(message) },
                            confirmButton = { TextButton(onClick = { romError = null }) { Text("Đóng") } })
                    }
                    SideEffect { gameActive = isRomLoaded && !loading }
                    if (loading) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                androidx.compose.material3.CircularProgressIndicator()
                                Spacer(Modifier.height(16.dp))
                                Text(loadingMessage)
                                if (readingRom) TextButton(onClick = { importJob?.cancel() }) { Text("Huỷ mở ROM") }
                            }
                        }
                    } else if (isRomLoaded) {
                        GameScreen(
                            gameTitle = currentTitle,
                            gameId = currentGameTitle ?: currentTitle,
                            physicalKeyMask = physicalKeyMask,
                            saveRepository = saveRepository,
                            cheatRepository = cheatRepository,
                            settingsManager = settingsManager,
                            settings = settings,
                            onSettingsChanged = { newSettings ->
                                settings = newSettings
                                settingsManager.saveSettings(newSettings)
                            },
                            onResetGame = {
                                val t = currentGameTitle ?: currentTitle
                                if (t.isNotBlank()) {
                                    cheatRepository.applyActiveCheats(t)
                                }
                            },
                            onCloseRom = {
                                currentGameTitle = null
                                isRomLoaded = false
                            },
                            controllerDialogOpen = showControllerBindings,
                            onConfigureController = {
                                buttonMask = 0; axisMask = 0; physicalKeyMask.set(0)
                                showControllerBindings = true
                            },
                            onImportBootRom = { bootRomLauncher.launch(arrayOf("*/*")) },
                            onExportBattery = {
                                exportSaveLauncher.launch("${currentTitle}.sav")
                            },
                            onImportBattery = {
                                importSaveLauncher.launch(arrayOf("*/*"))
                            },
                            onExportJson = {
                                exportJsonLauncher.launch("${currentTitle}_backup.json")
                            },
                            onImportJson = {
                                importJsonLauncher.launch(arrayOf("*/*"))
                            }
                        )
                    } else {
                        RomPickerScreen(
                            recentRoms = recentRoms,
                            onOpenRomPicker = {
                                openRomLauncher.launch(arrayOf("*/*"))
                            },
                            onSelectRecentRom = { info -> scope.launch { open(info) } }
                        )
                    }
                }
            }
        }
    }

    private suspend fun loadGame(info: RomInfo): Boolean = withContext(Dispatchers.IO) {
        try {
            loadingCore = true
            EmulationRunner.stopCurrent()
            currentGameTitle = null
            if (isDestroyed) return@withContext false
            val file = File(info.filePath)
            if (!file.exists()) return@withContext false
            val id = info.storageKey
            if (!GbaBridge.nativeLoadRomFile(file.absolutePath)) return@withContext false
            if (isDestroyed) { GbaBridge.nativeUnloadRom(); return@withContext false }
            if (romManager.getRecentRoms().filter { it.title == info.title }.all { it.storageKey == id }) {
                saveRepository.migrateLegacySaves(info.title, id)
                cheatRepository.migrateLegacyCheats(info.title, id)
            }
            currentGameTitle = id
            physicalKeyMask.set(0)
            settingsManager.selectGame(id)
            val boot = settingsManager.loadSettings().bootRomPath
            if (boot.isNotBlank() && File(boot).exists()) GbaBridge.nativeLoadBootRom(boot)
            romManager.recordRomPlayed(info.copy(romId = id))
            saveRepository.loadBattery(id)
            cheatRepository.applyActiveCheats(id)
            true
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "Load failed", e)
            GbaBridge.nativeUnloadRom()
            currentGameTitle = null
            false
        } finally { loadingCore = false }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incomingUri = if (intent.action == Intent.ACTION_VIEW) intent.data else null
        setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
    }

    private fun hideSystemUI() {
        try {
            val win = this.window ?: return
            val decorView = win.peekDecorView() ?: win.decorView ?: return
            WindowCompat.setDecorFitsSystemWindows(win, false)
            val controller = WindowCompat.getInsetsController(win, decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Error in hideSystemUI: ${e.message}")
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
        }
    }

    override fun onPause() {
        super.onPause()
        physicalKeyMask.set(0)
        buttonMask = 0; axisMask = 0
        if (GbaBridge.isLibraryLoaded && !loadingCore) {
            GbaBridge.nativeSetAudioMute(true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (GbaBridge.isLibraryLoaded) {
            if (::settingsManager.isInitialized) {
                val settings = settingsManager.loadSettings()
                GbaBridge.nativeSetAudioMute(settings.isMuted)
                GbaBridge.nativeSetAudioVolume(settings.volume)
            }
        }
        hideSystemUI()
    }

    override fun onDestroy() {
        super.onDestroy()
        (getSystemService(INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
        // A configuration change recreates the Activity; the running game must survive it.
        if (GbaBridge.isLibraryLoaded && !loadingCore && !isChangingConfigurations) {
            runCatching { EmulationRunner.stopCurrent() }
            GbaBridge.nativeDestroy()
            currentGameTitle = null
        }
    }

    // While a game is on screen, mapped controller keys go to the game before
    // Compose can use them for focus navigation (dialogs have their own window).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gameActive && !showControllerBindings && pendingBinding == null &&
            event.keyCode != KeyEvent.KEYCODE_BACK && mapKeycodeToGba(event.keyCode) != 0) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> return onKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> return onKeyUp(event.keyCode, event)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // Physical Bluetooth / USB Gamepad Controller Support
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && captureBinding(event)) return true
        val mask = mapKeycodeToGba(keyCode)
        if (mask != 0) {
            buttonMask = buttonMask or mask
            physicalKeyMask.set(buttonMask or axisMask)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val mask = mapKeycodeToGba(keyCode)
        if (mask != 0) {
            buttonMask = buttonMask and mask.inv()
            physicalKeyMask.set(buttonMask or axisMask)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun captureBinding(event: KeyEvent): Boolean {
        val target = pendingBinding
        if (target != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_BACK) {
            bindings.edit().putInt(event.keyCode.toString(), target).apply()
            pendingBinding = null
            return true
        }
        return false
    }

    override fun onInputDeviceAdded(deviceId: Int) {}
    override fun onInputDeviceChanged(deviceId: Int) {}
    override fun onInputDeviceRemoved(deviceId: Int) {
        buttonMask = 0; axisMask = 0; physicalKeyMask.set(0)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.action == MotionEvent.ACTION_MOVE) {
            fun axis(code: Int): Float {
                val value = event.getAxisValue(code)
                val flat = event.device?.getMotionRange(code, event.source)?.flat ?: 0.2f
                return if (kotlin.math.abs(value) <= maxOf(flat, 0.2f)) 0f else value
            }
            val x = axis(MotionEvent.AXIS_X) + axis(MotionEvent.AXIS_HAT_X)
            val y = axis(MotionEvent.AXIS_Y) + axis(MotionEvent.AXIS_HAT_Y)
            axisMask = (if (x < -0.3f) GbaBridge.KEY_LEFT else if (x > 0.3f) GbaBridge.KEY_RIGHT else 0) or
                (if (y < -0.3f) GbaBridge.KEY_UP else if (y > 0.3f) GbaBridge.KEY_DOWN else 0)
            physicalKeyMask.set(buttonMask or axisMask)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun mapKeycodeToGba(keyCode: Int): Int {
        if (::bindings.isInitialized && bindings.contains(keyCode.toString())) return bindings.getInt(keyCode.toString(), 0)
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_X -> GbaBridge.KEY_A
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_Z -> GbaBridge.KEY_B
            KeyEvent.KEYCODE_BUTTON_SELECT -> GbaBridge.KEY_SELECT
            KeyEvent.KEYCODE_BUTTON_START -> GbaBridge.KEY_START
            KeyEvent.KEYCODE_DPAD_UP -> GbaBridge.KEY_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> GbaBridge.KEY_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> GbaBridge.KEY_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> GbaBridge.KEY_RIGHT
            KeyEvent.KEYCODE_BUTTON_L1 -> GbaBridge.KEY_L
            KeyEvent.KEYCODE_BUTTON_R1 -> GbaBridge.KEY_R
            else -> 0
        }
    }
}
