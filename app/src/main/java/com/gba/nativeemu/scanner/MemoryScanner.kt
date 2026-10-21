package com.gba.nativeemu.scanner

import com.gba.nativeemu.core.GbaBridge

data class ScanResult(
    val address: Int,
    var value: Int,
    val prevValue: Int,
    val formattedAddr: String = "0x" + (address.toLong() and 0xFFFFFFFFL).toString(16).uppercase().padStart(8, '0')
)

class MemoryScanner(private val beforeWrite: () -> Boolean = { true }) {

    var results: List<ScanResult> = emptyList()
        private set

    var currentValueType: Int = GbaBridge.SCAN_TYPE_U16
    var currentCompareType: Int = GbaBridge.SCAN_COMPARE_EXACT

    fun searchFirst(targetVal: Int, valType: Int, compType: Int): List<ScanResult> {
        currentValueType = valType
        currentCompareType = compType

        if (!GbaBridge.isLibraryLoaded || !GbaBridge.nativeIsRomLoaded()) {
            results = emptyList()
            return results
        }

        results = RamSearch.search(GbaBridge.nativeSnapshotRam(), valType, compType, targetVal)
        return results
    }

    fun searchNext(targetVal: Int, valType: Int, compType: Int): List<ScanResult> {
        require(valType == currentValueType) { "Đổi kiểu dữ liệu cần tìm lại từ đầu." }
        if (results.isEmpty() || !GbaBridge.isLibraryLoaded || !GbaBridge.nativeIsRomLoaded()) return results
        results = RamSearch.search(GbaBridge.nativeSnapshotRam(), valType, compType, targetVal, results)
        currentCompareType = compType
        return results
    }

    fun editValue(address: Int, newVal: Int, valType: Int): Boolean {
        if (!GbaBridge.isLibraryLoaded || !GbaBridge.nativeIsRomLoaded()) return false
        if (valType != currentValueType || !RamSearch.validAddress(address, valType)) return false
        if (valType == 1 && newVal !in 0..255 || valType == 2 && newVal !in 0..65535) return false
        if (!beforeWrite()) return false
        val ok = GbaBridge.nativeWriteMemory(address, newVal, valType)
        if (ok) {
            results = results.map {
                if (it.address == address) it.copy(value = newVal) else it
            }
        }
        return ok
    }

    fun generateCheatCode(address: Int, value: Int, valType: Int): String? {
        val uAddr = address.toLong() and 0xFFFFFFFFL
        if (!RamSearch.validAddress(address, valType)) return null
        val prefix16 = "82"
        val prefix8 = "32"
        val offsetHex = (uAddr and 0x00FFFFFFL).toString(16).uppercase().padStart(6, '0')

        return when (valType) {
            GbaBridge.SCAN_TYPE_U8 -> {
                val hexVal = (value and 0xFF).toString(16).uppercase().padStart(2, '0')
                "$prefix8$offsetHex 00$hexVal"
            }
            GbaBridge.SCAN_TYPE_U32 -> {
                val offsetHex2 = ((uAddr + 2) and 0x00FFFFFFL).toString(16).uppercase().padStart(6, '0')
                val low16 = (value and 0xFFFF).toString(16).uppercase().padStart(4, '0')
                val high16 = ((value ushr 16) and 0xFFFF).toString(16).uppercase().padStart(4, '0')
                "$prefix16$offsetHex $low16\n$prefix16$offsetHex2 $high16"
            }
            else -> {
                val hexVal = (value and 0xFFFF).toString(16).uppercase().padStart(4, '0')
                "$prefix16$offsetHex $hexVal"
            }
        }
    }

    fun reset() {
        results = emptyList()
    }
}
