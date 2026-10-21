package com.gba.nativeemu.scanner

object RamSearch {
    const val BASE = 0x02000000
    const val SIZE = 0x40000

    fun validAddress(address: Int, width: Int): Boolean =
        (width == 1 || width == 2 || width == 4) && address >= BASE &&
            address.toLong() + width <= BASE.toLong() + SIZE && address % width == 0

    fun read(snapshot: ByteArray, address: Int, width: Int): Int {
        require(snapshot.size == SIZE && validAddress(address, width))
        val offset = address - BASE
        var value = 0
        for (i in 0 until width) value = value or ((snapshot[offset + i].toInt() and 255) shl (8 * i))
        return value
    }

    fun search(snapshot: ByteArray, width: Int, comparison: Int, target: Int,
               previous: List<ScanResult>? = null): List<ScanResult> {
        require(snapshot.size == SIZE && width in listOf(1, 2, 4) && comparison in 0..3)
        val results = ArrayList<ScanResult>()
        fun consider(address: Int, old: Int?) {
            val value = read(snapshot, address, width)
            val unsigned = value.toLong() and 0xFFFFFFFFL
            val unsignedTarget = target.toLong() and 0xFFFFFFFFL
            val match = when (comparison) {
                0 -> unsigned == unsignedTarget
                1 -> unsigned > unsignedTarget
                2 -> unsigned < unsignedTarget
                else -> old == null || value != old
            }
            if (match) results.add(ScanResult(address, value, old ?: value))
        }
        if (previous == null) {
            for (offset in 0..(SIZE - width) step width) consider(BASE + offset, null)
        } else {
            previous.forEach { if (validAddress(it.address, width)) consider(it.address, it.value) }
        }
        return results
    }
}
