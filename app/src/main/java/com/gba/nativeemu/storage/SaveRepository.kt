package com.gba.nativeemu.storage

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.util.AtomicFile
import com.gba.nativeemu.core.GbaBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SaveRepository(private val context: Context) {
    var lastStateError: String = ""
        private set
    companion object {
        private const val TAG = "SaveRepository"
    }

    private val savesDir = File(context.filesDir, "saves").apply { mkdirs() }
    private val statesDir = File(context.filesDir, "states").apply { mkdirs() }

    fun getBatterySaveFile(gameName: String): File {
        val sanitized = sanitizeFileName(gameName)
        return File(savesDir, "$sanitized.sav")
    }

    fun getStateFile(gameName: String, slot: Int): File {
        require(slot in 1..5)
        val sanitized = sanitizeFileName(gameName)
        return File(statesDir, "${sanitized}_slot_${slot}.ss")
    }

    @Synchronized
    fun saveBattery(gameName: String): Boolean {
        val file = getBatterySaveFile(gameName)
        val success = GbaBridge.nativeSaveBattery(file.absolutePath)
        if (success) {
            val clock = GbaBridge.nativeClockState()
            if (clock.isNotEmpty()) atomicWrite(File(savesDir, "${sanitizeFileName(gameName)}.rtc"), clock)
        }
        Log.i(TAG, "saveBattery $gameName: $success (${file.length()} bytes)")
        return success
    }

    @Synchronized
    fun loadBattery(gameName: String): Boolean {
        val file = getBatterySaveFile(gameName)
        if (!file.exists()) return false
        val success = GbaBridge.nativeLoadBattery(file.absolutePath)
        val clock = File(savesDir, "${sanitizeFileName(gameName)}.rtc")
        if (success && clock.exists() && clock.length() == 24L) GbaBridge.nativeRestoreClock(clock.readBytes())
        Log.i(TAG, "loadBattery $gameName: $success")
        return success
    }

    @Synchronized
    fun saveState(gameName: String, slot: Int): Boolean {
        val file = getStateFile(gameName, slot)
        val success = GbaBridge.nativeSaveState(slot, file.absolutePath)
        if (success) {
            saveBattery(gameName)
        }
        Log.i(TAG, "saveState slot $slot for $gameName: success=$success, size=${file.length()}")
        return success && file.exists() && file.length() > 0
    }

    @Synchronized
    fun loadState(gameName: String, slot: Int): Boolean {
        lastStateError = ""
        val file = getStateFile(gameName, slot)
        if (!file.exists() || file.length() == 0L) {
            lastStateError = "Slot $slot trống hoặc tệp state đã bị mất."
            Log.w(TAG, "loadState slot $slot failed: file not found or corrupted (${file.length()} bytes)")
            return false
        }
        val success = GbaBridge.nativeLoadState(slot, file.absolutePath)
        if (!success) lastStateError = GbaBridge.nativeStateError().ifBlank { "Không khôi phục được state." }
        Log.i(TAG, "loadState slot $slot for $gameName: success=$success")
        return success
    }

    @Synchronized
    fun statePreview(gameName: String, slot: Int): android.graphics.Bitmap? {
        val image = GbaBridge.nativeStateScreenshot(getStateFile(gameName, slot).absolutePath) ?: return null
        if (image.size < 2) return null
        val width = image[0]
        val height = image[1]
        if (width !in 1..256 || height !in 1..224 || image.size != width * height + 2) return null
        val colors = IntArray(width * height) { i ->
            val color = image[i + 2]
            0xFF000000.toInt() or ((color and 255) shl 16) or (color and 0xFF00) or ((color ushr 16) and 255)
        }
        return android.graphics.Bitmap.createBitmap(colors, width, height, android.graphics.Bitmap.Config.ARGB_8888)
    }

    fun sessionFile(gameName: String) = File(statesDir, "${sanitizeFileName(gameName)}_session.ss")
    fun thumbnailFile(gameName: String) = File(statesDir, "${sanitizeFileName(gameName)}_screen.png")
    @Synchronized
    fun saveSession(gameName: String): Boolean {
        val ok = GbaBridge.nativeSaveState(0, sessionFile(gameName).absolutePath)
        if (ok) runCatching {
            val pixels = GbaBridge.nativeGetVideoBuffer()
            val width = if (GbaBridge.nativePlatform() == 0) 240 else if (pixels.size == 256 * 224) 256 else 160
            val argb = IntArray(pixels.size) { i ->
                val color = pixels[i]
                0xFF000000.toInt() or ((color and 255) shl 16) or (color and 0xFF00) or ((color ushr 16) and 255)
            }
            val bitmap = android.graphics.Bitmap.createBitmap(argb, width, argb.size / width, android.graphics.Bitmap.Config.ARGB_8888)
            val bytes = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
            atomicWrite(thumbnailFile(gameName), bytes.toByteArray())
            bitmap.recycle()
        }
        return ok
    }
    @Synchronized
    fun resumeSession(gameName: String): Boolean = sessionFile(gameName).exists() &&
        GbaBridge.nativeLoadState(0, sessionFile(gameName).absolutePath)
    fun clearSession(gameName: String) { sessionFile(gameName).delete() }

    private fun recoveryFile(gameName: String) = File(statesDir, "${sanitizeFileName(gameName)}_before_cheat.ss")

    fun saveCheatCheckpoint(gameName: String): Boolean =
        GbaBridge.nativeSaveState(0, recoveryFile(gameName).absolutePath)

    fun hasCheatCheckpoint(gameName: String): Boolean = recoveryFile(gameName).exists()

    fun restoreCheatCheckpoint(gameName: String): Boolean =
        GbaBridge.nativeLoadState(0, recoveryFile(gameName).absolutePath)

    fun stateExists(gameName: String, slot: Int): Boolean {
        val file = getStateFile(gameName, slot)
        return file.exists() && file.length() > 0
    }

    fun deleteState(gameName: String, slot: Int): Boolean {
        val file = getStateFile(gameName, slot)
        val success = if (file.exists()) file.delete() else true
        Log.i(TAG, "deleteState slot $slot for $gameName: success=$success")
        return success
    }

    @Synchronized
    fun exportAllDataToJsonUri(
        gameName: String,
        destUri: Uri,
        settings: EmulatorSettings,
        layoutPortrait: CustomLayoutState,
        layoutLandscape: CustomLayoutState,
        cheatsJsonArray: JSONArray? = null
    ): Boolean {
        return try {
            // Ensure any recent in-game SRAM / Flash progress is flushed to disk
            saveBattery(gameName)

            val root = JSONObject()
            root.put("app", "GBA_Native_K")
            root.put("version", "2.1.4")
            root.put("schemaVersion", 3)
            val clock = GbaBridge.nativeClockState()
            if (clock.isNotEmpty()) root.put("cartridgeClockBase64", Base64.encodeToString(clock, Base64.NO_WRAP))
            root.put("romId", gameName)
            root.put("gameTitle", gameName)
            root.put("romTitle", gameName) // For compatibility with companion web app
            root.put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))

            // Settings
            val settingsObj = JSONObject().apply {
                put("aspectMode", settings.aspectMode)
                put("fastForwardSpeed", settings.fastForwardSpeed.toDouble())
                put("fastForwardAudio", settings.fastForwardAudio)
                put("motionSensors", settings.motionSensors)
                put("solarLevel", settings.solarLevel)
                put("cartridgeRumble", settings.cartridgeRumble)
                put("videoFilter", settings.videoFilter)
                put("volume", settings.volume.toDouble())
                put("isMuted", settings.isMuted)
                put("gamepadOpacity", settings.gamepadOpacity.toDouble())
                put("orientationMode", settings.orientationMode)
                put("hideGamepad", settings.hideGamepad)
                put("movementMode", settings.movementMode)
            }
            root.put("settings", settingsObj)

            // Layout helper
            fun layoutToJson(layout: CustomLayoutState): JSONObject {
                fun elementToJson(e: ElementLayout): JSONObject = JSONObject().apply {
                    put("offsetX", e.offsetX.toDouble())
                    put("offsetY", e.offsetY.toDouble())
                    put("scale", e.scale.toDouble())
                }
                return JSONObject().apply {
                    put("dpad", elementToJson(layout.dpad))
                    put("buttonA", elementToJson(layout.buttonA))
                    put("buttonB", elementToJson(layout.buttonB))
                    put("buttonTA", elementToJson(layout.buttonTA))
                    put("buttonTB", elementToJson(layout.buttonTB))
                    put("shoulderL", elementToJson(layout.shoulderL))
                    put("shoulderR", elementToJson(layout.shoulderR))
                    put("selectStart", elementToJson(layout.selectStart))
                }
            }

            root.put("layoutPortrait", layoutToJson(layoutPortrait))
            root.put("layoutLandscape", layoutToJson(layoutLandscape))

            // Battery Save (.sav) Base64
            val batteryFile = getBatterySaveFile(gameName)
            if (batteryFile.exists() && batteryFile.length() > 0) {
                val b64 = Base64.encodeToString(batteryFile.readBytes(), Base64.NO_WRAP)
                root.put("batterySaveBase64", b64)
            } else {
                root.put("batterySaveBase64", JSONObject.NULL)
            }

            // Save States (1..5)
            val statesArr = JSONArray()
            for (slot in 1..5) {
                val sf = getStateFile(gameName, slot)
                if (sf.exists() && sf.length() > 1000) {
                    val sBytes = sf.readBytes()
                    val b64 = Base64.encodeToString(sBytes, Base64.NO_WRAP)
                    val sObj = JSONObject().apply {
                        put("slot", slot)
                        put("sizeBytes", sf.length())
                        put("lastModified", sf.lastModified())
                        put("dataBase64", b64)
                    }
                    statesArr.put(sObj)
                }
            }
            root.put("saveStates", statesArr)
            // Import still accepts legacy aliases. Export each binary only once:
            // five states with screenshots otherwise exceed the import size limit.

            if (cheatsJsonArray != null) {
                root.put("cheats", cheatsJsonArray)
            }

            context.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                out.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(root.toString())
                    writer.flush()
                }
            } ?: return false
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export data to JSON", e)
            false
        }
    }

    data class JsonImportResult(
        val success: Boolean,
        val newSettings: EmulatorSettings?,
        val newLayoutPortrait: CustomLayoutState?,
        val newLayoutLandscape: CustomLayoutState?,
        val batteryRestored: Boolean,
        val statesRestoredCount: Int,
        val importedCheatsArray: JSONArray? = null,
        val errorMessage: String? = null
    )

    @Synchronized
    fun importAllDataFromJsonUri(gameName: String, sourceUri: Uri): JsonImportResult {
        return try {
            val rawJson = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                val bytes = input.readBytesLimited(16 * 1024 * 1024)
                bytes.toString(Charsets.UTF_8)
            } ?: return JsonImportResult(false, null, null, null, false, 0, null, "Không mở được tệp")

            // Remove UTF-8 BOM if present and trim whitespace
            val jsonString = rawJson.trim().removePrefix("\uFEFF").trim()
            if (!jsonString.startsWith("{")) {
                return JsonImportResult(false, null, null, null, false, 0, null, "Định dạng không phải là tệp JSON")
            }

            val root = JSONObject(jsonString)
            val romId = root.optString("romId", "")
            require(romId.isEmpty() || romId == gameName) { "Backup thuộc ROM khác phiên bản." }
            require(listOf("batterySaveBase64", "saveStates", "states", "settings", "cheats", "layoutPortrait", "layoutLandscape").any { root.has(it) && !root.isNull(it) }) { "JSON không chứa dữ liệu backup." }
            val pendingFiles = linkedMapOf<File, ByteArray>()

            var importedSettings: EmulatorSettings? = null
            if (root.has("settings") && !root.isNull("settings")) {
                val sObj = root.optJSONObject("settings")
                if (sObj != null) {
                    importedSettings = EmulatorSettings(
                        aspectMode = sObj.optInt("aspectMode", GbaBridge.ASPECT_FIT),
                        motionSensors = sObj.optBoolean("motionSensors", false),
                        solarLevel = sObj.optInt("solarLevel", 0),
                        cartridgeRumble = sObj.optBoolean("cartridgeRumble", true),
                        videoFilter = sObj.optInt("videoFilter", 0),
                        fastForwardAudio = sObj.optBoolean("fastForwardAudio", false),
                        fastForwardSpeed = sObj.optDouble("fastForwardSpeed", 2.0).toFloat(),
                        volume = sObj.optDouble("volume", 1.0).toFloat(),
                        isMuted = sObj.optBoolean("isMuted", false),
                        gamepadOpacity = sObj.optDouble("gamepadOpacity", 0.85).toFloat(),
                        orientationMode = sObj.optInt("orientationMode", EmulatorSettings.ORIENTATION_AUTO),
                        hideGamepad = sObj.optBoolean("hideGamepad", false),
                        movementMode = sObj.optInt("movementMode", EmulatorSettings.MOVEMENT_DPAD)
                    ).validated()
                }
            }

            fun jsonToLayout(obj: JSONObject?): CustomLayoutState? {
                if (obj == null) return null
                fun jsonToElement(eObj: JSONObject?): ElementLayout {
                    if (eObj == null) return ElementLayout()
                    return ElementLayout(
                        offsetX = eObj.optDouble("offsetX", 0.0).toFloat(),
                        offsetY = eObj.optDouble("offsetY", 0.0).toFloat(),
                        scale = eObj.optDouble("scale", 1.0).toFloat()
                    ).validated()
                }
                return CustomLayoutState(
                    dpad = jsonToElement(obj.optJSONObject("dpad")),
                    buttonA = jsonToElement(obj.optJSONObject("buttonA")),
                    buttonB = jsonToElement(obj.optJSONObject("buttonB")),
                    buttonTA = jsonToElement(obj.optJSONObject("buttonTA")),
                    buttonTB = jsonToElement(obj.optJSONObject("buttonTB")),
                    shoulderL = jsonToElement(obj.optJSONObject("shoulderL")),
                    shoulderR = jsonToElement(obj.optJSONObject("shoulderR")),
                    selectStart = jsonToElement(obj.optJSONObject("selectStart"))
                )
            }

            val importedPortrait = jsonToLayout(root.optJSONObject("layoutPortrait"))
            val importedLandscape = jsonToLayout(root.optJSONObject("layoutLandscape"))

            var batteryRestored = false
            val b64 = root.optString("batterySaveBase64", "").trim()
            if (b64.isNotEmpty() && b64 != "null") {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                require(GbaBridge.nativeValidateBatterySize(bytes.size)) { "Kích thước battery save không hợp lệ." }
                pendingFiles[getBatterySaveFile(gameName)] = bytes
            }
            if (pendingFiles.containsKey(getBatterySaveFile(gameName)) && !root.has("cartridgeClockBase64")) {
                pendingFiles[File(savesDir, "${sanitizeFileName(gameName)}.rtc")] = ByteArray(0)
            }
            val clockBase64 = root.optString("cartridgeClockBase64", "")
            if (clockBase64.isNotBlank()) {
                val clock = Base64.decode(clockBase64, Base64.DEFAULT)
                require(GbaBridge.nativePlatform() == 0 && clock.size == 24 && String(clock, 0, 4, Charsets.US_ASCII) == "GBRT" && clock[4].toInt() == 1) { "Dữ liệu RTC không hợp lệ" }
                pendingFiles[File(savesDir, "${sanitizeFileName(gameName)}.rtc")] = clock
            }
            val statesArr = root.optJSONArray("saveStates") ?: root.optJSONArray("states")
            if (statesArr != null) {
                require(statesArr.length() <= 5) { "Backup chỉ hỗ trợ 5 slot." }
                val slots = mutableSetOf<Int>()
                for (i in 0 until statesArr.length()) {
                    val obj = statesArr.getJSONObject(i)
                    val slot = obj.getInt("slot")
                    require(slot in 1..5 && slots.add(slot)) { "Slot trùng hoặc không hợp lệ." }
                    val data = obj.optString("dataBase64", "").ifEmpty { obj.optString("stateBase64", "") }
                    val bytes = Base64.decode(data, Base64.DEFAULT)
                    require(bytes.size <= 2 * 1024 * 1024 && GbaBridge.nativeValidateState(bytes)) {
                        "Slot $slot sai định dạng hoặc không thuộc ROM đang mở. State của bản web không tương thích mGBA."
                    }
                    pendingFiles[getStateFile(gameName, slot)] = bytes
                }
            }
            val statesRestoredCount = pendingFiles.keys.count { it.parentFile == statesDir }

            // Universal cheats parsing (handles JSONArray, JSON string, or raw text)
            var importedCheats: JSONArray? = null
            if (root.has("cheats") && !root.isNull("cheats")) {
                val cheatsVal = root.get("cheats")
                if (cheatsVal is JSONArray) {
                    importedCheats = cheatsVal
                } else if (cheatsVal is String) {
                    val str = cheatsVal.trim()
                    if (str.startsWith("[")) {
                        try {
                            importedCheats = JSONArray(str)
                        } catch (_: Exception) {}
                    } else if (str.isNotBlank() && str != "null") {
                        val arr = JSONArray()
                        str.split(Regex("[\\r\\n]+")).forEachIndexed { idx, line ->
                            val cleanLine = line.trim()
                            if (cleanLine.isNotBlank()) {
                                val cObj = JSONObject().apply {
                                    put("id", java.util.UUID.randomUUID().toString())
                                    put("name", "Cheat #${idx + 1}")
                                    put("code", cleanLine)
                                    put("enabled", false)
                                    put("type", GbaBridge.CHEAT_AUTODETECT)
                                }
                                arr.put(cObj)
                            }
                        }
                        if (arr.length() > 0) importedCheats = arr
                    }
                }
            }

            // Validate all input before touching existing saves. Roll disk files back on failure.
            val originals = pendingFiles.keys.associateWith { if (it.exists()) it.readBytes() else null }
            try {
                pendingFiles.forEach { (file, bytes) ->
                    originals[file]?.let { atomicWrite(File(file.path + ".previous"), it) }
                    if (file.extension == "rtc" && bytes.isEmpty()) {
                        file.delete()
                    } else {
                        atomicWrite(file, bytes)
                    }
                }
                if (pendingFiles.containsKey(getBatterySaveFile(gameName))) {
                    check(loadBattery(gameName)) { "Core không khôi phục được battery save." }
                    clearSession(gameName)
                    batteryRestored = true
                } else {
                    // Clock-only backups must reach the running cartridge too, not just the disk.
                    pendingFiles[File(savesDir, "${sanitizeFileName(gameName)}.rtc")]
                        ?.takeIf { it.size == 24 }?.let { GbaBridge.nativeRestoreClock(it) }
                }
            } catch (e: Exception) {
                originals.forEach { (file, bytes) -> if (bytes == null) file.delete() else atomicWrite(file, bytes) }
                throw e
            }

            JsonImportResult(
                success = true,
                newSettings = importedSettings,
                newLayoutPortrait = importedPortrait,
                newLayoutLandscape = importedLandscape,
                batteryRestored = batteryRestored,
                statesRestoredCount = statesRestoredCount,
                importedCheatsArray = importedCheats,
                errorMessage = null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import data from JSON", e)
            JsonImportResult(false, null, null, null, false, 0, null, e.localizedMessage ?: e.message)
        }
    }

    @Synchronized
    fun exportBatterySaveToUri(gameName: String, destUri: Uri): Boolean {
        val source = getBatterySaveFile(gameName)
        if (!saveBattery(gameName) || !source.exists()) return false
        return try {
            context.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                FileInputStream(source).use { input ->
                    input.copyTo(out)
                }
            } ?: return false
            true
        } catch (e: Exception) {
            Log.e(TAG, "Export failed", e)
            false
        }
    }

    @Synchronized
    fun importBatterySaveFromUri(gameName: String, sourceUri: Uri): Boolean {
        val dest = getBatterySaveFile(gameName)
        return try {
            val bytes = context.contentResolver.openInputStream(sourceUri)?.use {
                it.readBytesLimited(if (GbaBridge.nativePlatform() == 1) 1048576 else 131072)
            } ?: return false
            require(GbaBridge.nativeValidateBatterySize(bytes.size)) { "Kích thước .sav không hợp lệ." }
            val previous = if (dest.exists()) dest.readBytes() else null
            previous?.let { atomicWrite(File(dest.path + ".previous"), it) }
            atomicWrite(dest, bytes)
            File(savesDir, "${sanitizeFileName(gameName)}.rtc").delete()
            if (loadBattery(gameName)) { clearSession(gameName); true } else {
                if (previous == null) dest.delete() else atomicWrite(dest, previous)
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Import failed", e)
            false
        }
    }

    fun migrateLegacySaves(title: String, id: String) {
        val claims = context.getSharedPreferences("legacy_save_claims", Context.MODE_PRIVATE)
        val key = sanitizeFileName(title)
        if (claims.contains(key)) return
        val pairs = listOf(getBatterySaveFile(title) to getBatterySaveFile(id)) +
            (1..5).map { getStateFile(title, it) to getStateFile(id, it) }
        pairs.forEach { (old, new) ->
            if (old.exists() && !new.exists()) atomicWrite(new, old.readBytes())
        }
        check(claims.edit().putString(key, id).commit())
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(bytes); atomic.finishWrite(output) }
        catch (e: Exception) { atomic.failWrite(output); throw e }
    }

    private fun java.io.InputStream.readBytesLimited(max: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(output.size() + count <= max) { "Tệp quá lớn." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
    }
}
