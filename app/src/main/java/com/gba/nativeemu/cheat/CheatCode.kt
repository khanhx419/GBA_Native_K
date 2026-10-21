package com.gba.nativeemu.cheat

/** Formatting must never invent an address or strip invalid text into a valid code. */
object CheatCode {
    data class Parsed(val code: String, val type: Int)

    fun parse(raw: String, requestedType: Int = 0): Parsed {
        require(raw.length <= 8192) { "Mã quá dài (tối đa 8192 ký tự)." }
        require(requestedType in 0..3) { "Định dạng cheat không hợp lệ." }
        val lines = raw.lineSequence().map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toList()
        require(lines.isNotEmpty() && lines.size <= 64) { "Cần từ 1 đến 64 dòng mã." }
        var inferredType = requestedType
        val normalized = lines.map { line ->
            val match = Regex("^([0-9A-F]{8})(?:\\s+|\\s*[:=]\\s*)?([0-9A-F]{2}|[0-9A-F]{4}|[0-9A-F]{8})$").matchEntire(line)
            require(match != null) { "Sai cú pháp: $line" }
            var address = match.groupValues[1]
            val value = match.groupValues[2]
            if (value.length == 8) {
                require(requestedType == 2 || requestedType == 3) {
                    "Mã 8+8 cần chọn đúng GameShark hoặc Action Replay; không tự đoán."
                }
            } else {
                require(requestedType == 0 || requestedType == 1) { "Mã này cần chọn CodeBreaker / Raw RAM." }
                inferredType = 1
                if (address.startsWith("02")) {
                    address = (if (value.length == 2) "32" else "82") + address.substring(2)
                }
                val width = if (address.startsWith("32")) 1 else 2
                require(address.startsWith("32") || address.startsWith("82")) {
                    "Chỉ cho phép ghi trực tiếp EWRAM; mã hook, IWRAM, BIOS, I/O và ROM bị chặn."
                }
                val target = address.toLong(16) and 0x0FFFFFFF
                require(target >= 0x02000000 && target + width <= 0x02040000 && target % width == 0L) {
                    "Địa chỉ nằm ngoài EWRAM hoặc sai căn chỉnh."
                }
                require(width != 1 || value.toInt(16) <= 255) { "Giá trị 8-bit phải trong 0..255." }
            }
            "$address ${value.padStart(4, '0')}"
        }
        return Parsed(normalized.joinToString("\n"), inferredType)
    }
}
