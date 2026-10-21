package com.gba.nativeemu

import com.gba.nativeemu.cheat.CheatCode
import com.gba.nativeemu.core.RomManager
import com.gba.nativeemu.scanner.RamSearch
import com.gba.nativeemu.storage.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CoreSafetyTest {
    private fun rejects(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: IllegalArgumentException) {}
    }

    @Test fun rawRamConvertsOnlyExplicitByteOrHalfword() {
        assertEquals("82025840 0001", CheatCode.parse("02025840:0001").code)
        assertEquals("32025840 00FF", CheatCode.parse("02025840 FF").code)
        assertEquals(1, CheatCode.parse("82025840 0001").type)
    }
    @Test fun rejectsSystemMemoryAndMisalignment() {
        listOf("83000000 0001", "84000000 0001", "88000000 0001", "02040000 0001",
            "82025841 0001", "32025840 FFFF", "04000130 FF").forEach { rejects { CheatCode.parse(it) } }
    }
    @Test fun rejectsJunkInsteadOfSilentlyDeletingCharacters() {
        listOf("82025840 0001 #BAD", "0x82025840 0001", "82025840 --0001", "", "82025840 0Z01")
            .forEach { rejects { CheatCode.parse(it) } }
    }
    @Test fun encryptedCodesRequireExplicitFormatAndPreserveBits() {
        rejects { CheatCode.parse("DEADBEEF 12345678") }
        assertEquals("DEADBEEF 12345678", CheatCode.parse("deadbeef 12345678", 2).code)
        assertEquals(3, CheatCode.parse("DEADBEEF12345678", 3).type)
    }
    @Test fun validatesEveryLineAndCapsCodeSize() {
        rejects { CheatCode.parse("82025840 0001\n84000000 0001") }
        rejects { CheatCode.parse(List(65) { "82025840 0001" }.joinToString("\n")) }
        assertEquals(2, CheatCode.parse("82025840 0001\r\n82025842 0063").code.lines().size)
    }
    @Test fun changedMeansDifferentFromOwnPreviousValue() {
        val snapshot = ByteArray(RamSearch.SIZE)
        snapshot[100] = 7
        val first = RamSearch.search(snapshot, 1, 0, 7)
        snapshot[100] = 8
        assertEquals(1, RamSearch.search(snapshot, 1, 3, 999, first).size)
        snapshot[100] = 7
        assertTrue(RamSearch.search(snapshot, 1, 3, 999, first).isEmpty())
    }
    @Test fun initialUnknownScanKeepsCandidatesPastOld5000Limit() {
        val snapshot = ByteArray(RamSearch.SIZE)
        val first = RamSearch.search(snapshot, 1, 3, 0)
        assertEquals(RamSearch.SIZE, first.size)
        snapshot[250000] = 42
        val next = RamSearch.search(snapshot, 1, 3, 0, first)
        assertEquals(RamSearch.BASE + 250000, next.single().address)
    }
    @Test fun readsFullUnsigned32BitAndSearchesAtCorrectWidth() {
        val snapshot = ByteArray(RamSearch.SIZE)
        for (i in 16..19) snapshot[i] = 0xFF.toByte()
        val result = RamSearch.search(snapshot, 4, 0, -1)
        assertEquals(RamSearch.BASE + 16, result.single().address)
        assertEquals(-1, result.single().value)
    }
    @Test fun ramBoundsRejectMirrorsStackAndCrossBoundaryWrites() {
        assertTrue(RamSearch.validAddress(0x0203FFFC, 4))
        assertFalse(RamSearch.validAddress(0x0203FFFE, 4))
        assertFalse(RamSearch.validAddress(0x03000000, 2))
        assertFalse(RamSearch.validAddress(0x02000001, 2))
        assertFalse(RamSearch.validAddress(0x02000000, 3))
    }
    @Test fun rejectsUnexpectedBatterySizes() {
        listOf(512, 8192, 32768, 65536, 131072).forEach { assertTrue(BackupRules.validBatterySize(it)) }
        listOf(0, 1, 1024, 131073).forEach { assertFalse(BackupRules.validBatterySize(it)) }
    }
    @Test fun importedSettingsCannotFreezePacerOrBreakLayout() {
        val settings = EmulatorSettings(fastForwardSpeed = -1f, volume = Float.NaN,
            gamepadOpacity = 20f, aspectMode = 99).validated()
        assertEquals(1f, settings.fastForwardSpeed)
        assertEquals(1f, settings.volume)
        assertEquals(1f, settings.gamepadOpacity)
        assertEquals(0, settings.aspectMode)
        assertEquals(1f, ElementLayout(scale = Float.POSITIVE_INFINITY).validated().scale)
    }
    @Test fun romIdentityDependsOnContentsInsteadOfTitleOrFilename() {
        val first = File.createTempFile("rom-first", ".gba")
        val second = File.createTempFile("rom-second", ".gba")
        try {
            first.writeBytes(ByteArray(192) { 1 })
            second.writeBytes(first.readBytes())
            assertEquals(RomManager.hashRom(first), RomManager.hashRom(second))
            second.appendBytes(byteArrayOf(2))
            assertNotEquals(RomManager.hashRom(first), RomManager.hashRom(second))
        } finally { first.delete(); second.delete() }
    }
}
