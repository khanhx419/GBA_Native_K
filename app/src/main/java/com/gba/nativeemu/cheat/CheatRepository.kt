package com.gba.nativeemu.cheat

import android.content.Context
import android.util.Log
import android.util.AtomicFile
import com.gba.nativeemu.storage.SaveRepository
import com.gba.nativeemu.core.GbaBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class CheatRepository(private val context: Context) {
    companion object {
        private const val TAG = "CheatRepository"

        fun sanitizeFileName(name: String): String {
            return name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        }

    }

    private val cheatsDir = File(context.filesDir, "cheats").apply { mkdirs() }

    private fun getCheatFile(gameTitle: String): File {
        val sanitized = sanitizeFileName(gameTitle)
        return File(cheatsDir, "${sanitized}_cheats.json")
    }

    fun migrateLegacyCheats(title: String, id: String) {
        val claims = context.getSharedPreferences("legacy_cheat_claims", Context.MODE_PRIVATE)
        val key = sanitizeFileName(title)
        if (claims.contains(key)) return
        val old = getCheatFile(title)
        if (old.exists() && !getCheatFile(id).exists()) {
            saveCheats(id, getCheats(title).map { it.copy(enabled = false) })
        }
        check(claims.edit().putString(key, id).commit())
    }

    fun getCheats(gameTitle: String): List<CheatItem> {
        val file = getCheatFile(gameTitle)
        if (!file.exists() || file.length() == 0L) return emptyList()

        return try {
            val content = file.readText(Charsets.UTF_8)
            val jsonArray = JSONArray(content)
            jsonArrayToCheats(jsonArray, preserveEnabled = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load cheats for $gameTitle", e)
            emptyList()
        }
    }

    fun saveCheats(gameTitle: String, cheats: List<CheatItem>) {
        try {
            val file = getCheatFile(gameTitle)
            val jsonArray = cheatsToJsonArray(cheats)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(jsonArray.toString(2).toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (e: Exception) { atomic.failWrite(output); throw e }
            Log.i(TAG, "Saved ${cheats.size} cheats for $gameTitle")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save cheats for $gameTitle", e)
            throw e
        }
    }

    fun addCheat(
        gameTitle: String,
        name: String,
        code: String,
        type: Int = GbaBridge.CHEAT_AUTODETECT,
        enabled: Boolean = true
    ): CheatItem {
        val current = getCheats(gameTitle).toMutableList()
        val parsed = CheatCode.parse(code, type)
        val newItem = CheatItem(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "Cheat #${current.size + 1}" },
            code = parsed.code,
            enabled = enabled,
            type = parsed.type
        )
        if (enabled) {
            require(GbaBridge.nativeAddCheat(newItem.name, newItem.code, newItem.type, validateOnly = true)) {
                "Mã bị chặn: chỉ hỗ trợ ghi trực tiếp EWRAM, không hook/patch/ghi gián tiếp."
            }
        }
        if (enabled) check(SaveRepository(context).saveCheatCheckpoint(gameTitle)) { "Không tạo được bản khôi phục trước cheat." }
        current.add(newItem)
        saveCheats(gameTitle, current)
        applyActiveCheats(gameTitle)
        return newItem
    }

    fun toggleCheat(gameTitle: String, id: String, enabled: Boolean) {
        if (enabled) {
            val item = getCheats(gameTitle).first { it.id == id }
            val parsed = CheatCode.parse(item.code, item.type)
            require(GbaBridge.nativeAddCheat(item.name, parsed.code, parsed.type, validateOnly = true)) {
                "Mã không hợp lệ hoặc tác động vùng nhớ bị chặn."
            }
        }
        if (enabled) check(SaveRepository(context).saveCheatCheckpoint(gameTitle)) { "Không tạo được bản khôi phục trước cheat." }
        val current = getCheats(gameTitle).map {
            if (it.id == id) it.copy(enabled = enabled) else it
        }
        saveCheats(gameTitle, current)
        applyActiveCheats(gameTitle)
    }

    fun disableAll(gameTitle: String) {
        GbaBridge.nativeClearCheats()
        saveCheats(gameTitle, getCheats(gameTitle).map { it.copy(enabled = false) })
    }

    fun deleteCheat(gameTitle: String, id: String) {
        val current = getCheats(gameTitle).filterNot { it.id == id }
        saveCheats(gameTitle, current)
        applyActiveCheats(gameTitle)
    }

    fun applyActiveCheats(gameTitle: String) {
        if (!GbaBridge.isLibraryLoaded || !GbaBridge.nativeIsRomLoaded()) {
            return
        }

        try {
            GbaBridge.nativeClearCheats()
            val active = getCheats(gameTitle).filter { it.enabled && it.code.isNotBlank() }
            var appliedCount = 0

            for (cheat in active) {
                val ok = runCatching {
                    val parsed = CheatCode.parse(cheat.code, cheat.type)
                    GbaBridge.nativeAddCheat(cheat.name, parsed.code, parsed.type)
                }.getOrDefault(false)
                if (!ok) {
                    val updated = getCheats(gameTitle).map { if (it.id == cheat.id) it.copy(enabled = false) else it }
                    saveCheats(gameTitle, updated)
                }
                if (ok) appliedCount++
            }
            Log.i(TAG, "Applied $appliedCount / ${active.size} active cheats to engine for $gameTitle")
        } catch (e: Exception) {
            Log.e(TAG, "Error applying cheats to native engine", e)
        }
    }

    fun cheatsToJsonArray(cheats: List<CheatItem>): JSONArray {
        val array = JSONArray()
        for (c in cheats) {
            val obj = JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
                put("code", c.code)
                put("enabled", c.enabled)
                put("type", c.type)
            }
            array.put(obj)
        }
        return array
    }

    fun jsonArrayToCheats(jsonArray: JSONArray, preserveEnabled: Boolean = false): List<CheatItem> {
        val list = mutableListOf<CheatItem>()
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            list.add(
                CheatItem(
                    id = obj.optString("id", UUID.randomUUID().toString()),
                    name = obj.optString("name", "Cheat"),
                    code = obj.optString("code", ""),
                    enabled = preserveEnabled && obj.optBoolean("enabled", false),
                    type = obj.optInt("type", GbaBridge.CHEAT_AUTODETECT)
                )
            )
        }
        return list
    }
}
