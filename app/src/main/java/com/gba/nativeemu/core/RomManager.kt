package com.gba.nativeemu.core

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class RomInfo(
    val title: String,
    val filePath: String,
    val fileSize: Long,
    val lastPlayed: Long,
    val romId: String = "",
    val system: String = "GBA"
) {
    val storageKey: String by lazy { romId.ifBlank { RomManager.hashRom(File(filePath)) } }
}

class RomManager(private val context: Context) {
    companion object {
        private const val TAG = "RomManager"
        private const val PREFS_NAME = "gba_rom_prefs"
        private const val KEY_RECENTS = "recent_roms"
        private val importWorkers = Executors.newCachedThreadPool { task ->
            Thread(task, "ROM-import").apply { isDaemon = true }
        }
        fun hashRom(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val romsDir = File(context.filesDir, "roms").apply { mkdirs() }
    @Volatile var lastImportError: String = ""
        private set

    suspend fun importRomWithTimeout(uri: Uri, timeoutMs: Long = 45_000, progress: (Long) -> Unit = {}): RomInfo =
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val cancelled = AtomicBoolean(false)
                val stream = AtomicReference<InputStream?>(null)
                val reader = importWorkers.submit {
                    try {
                        val info = importRomFromUri(uri, progress, cancelled, stream)
                            ?: error(lastImportError.ifBlank { "Không đọc được ROM." })
                        continuation.resume(info)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
                continuation.invokeOnCancellation {
                    cancelled.set(true)
                    reader.cancel(true)
                    // A document provider can block in open/read. Closing its stream
                    // must not hold the UI thread or delay the timeout notification.
                    importWorkers.execute { runCatching { stream.getAndSet(null)?.close() } }
                }
            }
        }

    fun getRecentRoms(): List<RomInfo> {
        val jsonStr = prefs.getString(KEY_RECENTS, null) ?: return emptyList()
        val list = mutableListOf<RomInfo>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val path = obj.getString("path")
                val file = File(path)
                if (file.exists()) {
                    list.add(
                        RomInfo(
                            title = obj.getString("title"),
                            filePath = path,
                            fileSize = file.length(),
                            lastPlayed = obj.getLong("lastPlayed"),
                            romId = obj.optString("romId", ""),
                            system = obj.optString("system", "GBA")
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading recent ROMs", e)
        }
        return list.sortedByDescending { it.lastPlayed }
    }

    fun recordRomPlayed(info: RomInfo) {
        val current = getRecentRoms().filter { it.filePath != info.filePath }.toMutableList()
        current.add(0, info.copy(lastPlayed = System.currentTimeMillis()))

        val arr = JSONArray()
        for (item in current.take(15)) {
            val obj = JSONObject().apply {
                put("title", item.title)
                put("path", item.filePath)
                put("lastPlayed", item.lastPlayed)
                put("romId", item.storageKey)
                put("system", item.system)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_RECENTS, arr.toString()).apply()
    }

    fun extractGbaTitle(file: File): String {
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(0xC0)
                val read = input.read(header)
                if (read >= 0xAC) {
                    val titleBytes = header.copyOfRange(0xA0, 0xAC)
                    val rawTitle = String(titleBytes, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
                    if (rawTitle.isNotBlank()) rawTitle else file.nameWithoutExtension
                } else {
                    file.nameWithoutExtension
                }
            }
        } catch (e: Exception) {
            file.nameWithoutExtension
        }
    }

    private fun cartridgeMetadata(file: File, fallback: String): Pair<String, String> {
        val header = ByteArray(0x150)
        file.inputStream().use { it.read(header) }
        val gba = header[3].toInt() and 255 == 0xEA && header[0xB2].toInt() and 255 == 0x96
        val system = if (gba) "GBA" else if (header[0x143].toInt() and 0x80 != 0) "GBC" else "GB"
        val title = if (gba) extractGbaTitle(file) else
            String(header, 0x134, if (system == "GBC") 11 else 16, Charsets.US_ASCII)
                .takeWhile { it.code in 32..126 }.trim()
        return system to title.ifBlank { fallback }
    }

    fun importRomFromUri(
        uri: Uri,
        progress: (Long) -> Unit = {},
        cancelled: AtomicBoolean = AtomicBoolean(false),
        activeStream: AtomicReference<InputStream?> = AtomicReference(null)
    ): RomInfo? {
        lastImportError = ""
        return try {
            // Display-name queries are optional and some providers stall or reject
            // them. Read the actual cartridge title from the copied ROM instead.
            val fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "game.gba"
            check(romsDir.isDirectory || romsDir.mkdirs()) { "Không tạo được thư mục ROM trong ứng dụng." }
            // A provider's display name must never become a path. Store by content hash.
            val temporary = File.createTempFile("rom-", ".tmp", romsDir)
            try {
                val input = context.contentResolver.openInputStream(uri) ?: return null
                activeStream.set(input)
                val digest = MessageDigest.getInstance("SHA-256")
                input.use { source -> temporary.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException("Đã huỷ đọc ROM")
                        var count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) {
                            val byte = source.read()
                            if (byte < 0) break
                            buffer[0] = byte.toByte(); count = 1
                        }
                        total += count
                        require(total <= 64L * 1024 * 1024) { "ROM quá lớn." }
                        out.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        if (total % (1024 * 1024) < count) progress(total)
                    }
                } }
                require(temporary.length() >= 0xC0) { "ROM quá ngắn." }
                if (cancelled.get()) throw CancellationException("Đã huỷ đọc ROM")
                val id = digest.digest().joinToString("") { "%02x".format(it) }
                val (system, title) = cartridgeMetadata(temporary, File(fileName).nameWithoutExtension)
                val destFile = File(romsDir, "$id.${system.lowercase()}")
                if (!destFile.exists()) check(temporary.renameTo(destFile))
                RomInfo(title, destFile.absolutePath, destFile.length(), System.currentTimeMillis(), id, system)
            } finally { activeStream.set(null); temporary.delete() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastImportError = when (e) {
                is SecurityException -> "Ứng dụng không còn quyền đọc tệp. Hãy chọn lại ROM từ Downloads/bộ nhớ máy."
                else -> e.localizedMessage ?: "Không đọc được ROM."
            }
            Log.e(TAG, "Failed to import ROM from URI", e)
            null
        }
    }
}
