package com.gba.nativeemu

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gba.nativeemu.core.GbaBridge
import com.gba.nativeemu.storage.SaveRepository
import com.gba.nativeemu.cheat.CheatRepository
import android.content.Intent
import android.view.KeyEvent
import android.os.SystemClock
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class NativeSafetyTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory get() = File(context.cacheDir, "native-safety").apply { mkdirs() }

    // A generated homebrew ROM: branch past the header, write one SRAM byte,
    // then loop forever. No commercial ROM or BIOS is required by the tests.
    private fun rom(variant: Int = 0): ByteArray {
        val bytes = ByteArray(4096)
        fun word(offset: Int, value: Long) {
            for (i in 0..3) bytes[offset + i] = (value ushr (8 * i)).toByte()
        }
        word(0, 0xEA00002E)
        "SAFETY TEST".toByteArray().copyInto(bytes, 0xA0)
        bytes[0xB2] = 0x96.toByte()
        word(0xC0, 0xE59F0008) // ldr r0, [pc, #8] -> SRAM address at 0xD0
        word(0xC4, 0xE3A0105A) // mov r1, #0x5a
        word(0xC8, 0xE5C01000) // strb r1, [r0]
        word(0xCC, 0xEAFFFFFE) // b .
        word(0xD0, 0x0E000000)
        bytes[1024] = variant.toByte()
        return bytes
    }

    @Before fun load() {
        assertTrue(GbaBridge.isLibraryLoaded)
        assertTrue(GbaBridge.nativeLoadRom(rom(), 4096))
        repeat(3) { GbaBridge.nativeStepFrame(0) }
    }
    @After fun unload() { GbaBridge.nativeUnloadRom() }

    @Test fun repeatedBufferAndFileLoadsCloseRomExactlyOnce() {
        val file = File(directory, "loop.gba").apply { writeBytes(rom()) }
        repeat(20) {
            GbaBridge.nativeUnloadRom()
            assertFalse(GbaBridge.nativeIsRomLoaded())
            assertTrue(GbaBridge.nativeLoadRomFile(file.absolutePath))
            assertTrue(GbaBridge.nativeLoadRom(rom(), 4096))
        }
    }
    @Test fun invalidCheatsDoNotDoubleFreeOrPartiallyApply() {
        repeat(20) { assertFalse(GbaBridge.nativeAddCheat("invalid", "INVALID", 1)) }
        assertFalse(GbaBridge.nativeAddCheat("mixed", "82001000 1234\nINVALID", 1))
        GbaBridge.nativeStepFrame(0)
        assertNotEquals(0x1234, GbaBridge.nativeReadMemory(0x02001000, 2))
        assertTrue(GbaBridge.nativeAddCheat("valid", "82001000 4321", 1))
        GbaBridge.nativeStepFrame(0)
        assertEquals(0x4321, GbaBridge.nativeReadMemory(0x02001000, 2))
        GbaBridge.nativeClearCheats()
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 7, 2))
        GbaBridge.nativeStepFrame(0)
        assertEquals(7, GbaBridge.nativeReadMemory(0x02001000, 2))
    }
    @Test fun decodedSystemWritesHooksAndFillsAreRejected() {
        listOf("83000000 0001", "84000130 0001", "88000000 0001", "10000000 0001",
            "42001000 0001", "42001000 0001\n00000002 0002", "8203FFFF 0001")
            .forEach { assertFalse(it, GbaBridge.nativeAddCheat("blocked", it, 1)) }
        assertFalse(GbaBridge.nativeWriteMemory(0x03000000, 1, 2))
        assertFalse(GbaBridge.nativeWriteMemory(0x04000130, 1, 2))
        assertFalse(GbaBridge.nativeWriteMemory(0x0203FFFE, 1, 4))
        assertFalse(GbaBridge.nativeWriteMemory(0x02001000, 1, 3))
    }
    @Test fun batteryLivesIndependentlyOfSourceFileAndRoundTrips() {
        val input = File(directory, "input.sav").apply { writeBytes(ByteArray(32768) { 0x77 }) }
        assertTrue(GbaBridge.nativeLoadBattery(input.absolutePath))
        input.writeBytes(byteArrayOf(0)) // Must not invalidate any live mapping.
        repeat(4) { GbaBridge.nativeStepFrame(0) }
        val output = File(directory, "output.sav")
        assertTrue(GbaBridge.nativeSaveBattery(output.absolutePath))
        assertEquals(32768L, output.length())
        assertEquals(0x77.toByte(), output.readBytes()[1])
        assertFalse(GbaBridge.nativeLoadBattery(input.absolutePath))
        assertTrue(GbaBridge.nativeSaveBattery(output.absolutePath))
    }
    @Test fun stateRoundTripsAndRejectsOtherRomAndCorruptInput() {
        val file = File(directory, "slot.ss")
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 123, 2))
        assertTrue(GbaBridge.nativeSaveState(1, file.absolutePath))
        assertTrue(GbaBridge.nativeValidateState(file.readBytes()))
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 456, 2))
        assertTrue(GbaBridge.nativeLoadState(1, file.absolutePath))
        assertEquals(123, GbaBridge.nativeReadMemory(0x02001000, 2))
        assertTrue(GbaBridge.nativeLoadRom(rom(1), 4096))
        assertFalse(GbaBridge.nativeValidateState(file.readBytes()))
        assertFalse(GbaBridge.nativeLoadState(1, file.absolutePath))
        assertFalse(GbaBridge.nativeValidateState(ByteArray(1024)))
    }
    @Test fun invalidBackupDoesNotOverwriteGoodSave() {
        val repository = SaveRepository(context)
        val id = "test-rom-safety"
        val good = ByteArray(32768) { 0x55 }
        val save = repository.getBatterySaveFile(id).apply { writeBytes(good) }
        val json = File(directory, "invalid.json")
        try {
            json.writeText("""{"batterySaveBase64":"AA=="}""")
            assertFalse(repository.importAllDataFromJsonUri(id, Uri.fromFile(json)).success)
            assertArrayEquals(good, save.readBytes())
            json.writeText("""{"romId":"other-rom","settings":{}}""")
            assertFalse(repository.importAllDataFromJsonUri(id, Uri.fromFile(json)).success)
            json.writeText("{}")
            assertFalse(repository.importAllDataFromJsonUri(id, Uri.fromFile(json)).success)
        } finally { save.delete() }
    }

    @Test fun cheatCheckpointRestoresRamAndDisablesCheat() {
        val repository = SaveRepository(context)
        val cheats = CheatRepository(context)
        val id = "test-checkpoint"
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 9, 2))
        val item = cheats.addCheat(id, "test", "82001000 1234")
        assertTrue(repository.hasCheatCheckpoint(id))
        GbaBridge.nativeStepFrame(0)
        assertEquals(0x1234, GbaBridge.nativeReadMemory(0x02001000, 2))
        assertTrue(cheats.getCheats(id).single { it.id == item.id }.enabled)
        cheats.disableAll(id)
        assertTrue(repository.restoreCheatCheckpoint(id))
        GbaBridge.nativeStepFrame(0)
        assertEquals(9, GbaBridge.nativeReadMemory(0x02001000, 2))
        assertTrue(cheats.getCheats(id).none { it.enabled })
    }

    @Test fun jsonBackupRoundTripsAndMalformedSlotCannotPartiallyReplaceBattery() {
        val repository = SaveRepository(context)
        val id = "test-json-roundtrip"
        val json = File(directory, "backup.json")
        assertTrue(repository.saveBattery(id))
        assertTrue(repository.saveState(id, 1))
        val settings = com.gba.nativeemu.storage.EmulatorSettings()
        val layout = com.gba.nativeemu.storage.CustomLayoutState()
        assertTrue(repository.exportAllDataToJsonUri(id, Uri.fromFile(json), settings, layout, layout))
        val result = repository.importAllDataFromJsonUri(id, Uri.fromFile(json))
        assertTrue(result.errorMessage, result.success)
        assertTrue(result.batteryRestored)
        assertEquals(1, result.statesRestoredCount)
        val original = repository.getBatterySaveFile(id).readBytes()
        val root = org.json.JSONObject(json.readText())
        root.getJSONArray("saveStates").getJSONObject(0).put("dataBase64", "AA==")
        json.writeText(root.toString())
        assertFalse(repository.importAllDataFromJsonUri(id, Uri.fromFile(json)).success)
        assertArrayEquals(original, repository.getBatterySaveFile(id).readBytes())
    }

    @Test fun physicalButtonRemainsHeldAcrossRenderedFrames() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File(directory, "ui-loop.gba").apply { writeBytes(rom()) }
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.fromFile(file)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(600)
            instrumentation.runOnMainSync {
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A))
            }
            SystemClock.sleep(250)
            assertEquals(0, GbaBridge.nativeReadMemory(0x04000130, 2) and 1)
            instrumentation.runOnMainSync {
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A))
            }
            SystemClock.sleep(150)
            assertEquals(1, GbaBridge.nativeReadMemory(0x04000130, 2) and 1)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
