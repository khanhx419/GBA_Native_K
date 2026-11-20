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

    private fun gbRom(color: Boolean = false, rtc: Boolean = false): ByteArray {
        val bytes = ByteArray(32768)
        byteArrayOf(0, 0xC3.toByte(), 0x50, 1).copyInto(bytes, 0x100)
        val logo = "CEED6666CC0D000B03730083000C000D0008111F8889000EDCCCC6EE6DDDDD999BBBB67636E0EECCCDDDC999FBBB9333E"
        logo.chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyInto(bytes, 0x104)
        "HOMEBREW".toByteArray().copyInto(bytes, 0x134)
        bytes[0x143] = if (color) 0x80.toByte() else 0
        bytes[0x147] = if (rtc) 0x10 else 0x03 // MBC3+RTC+RAM, or MBC1+RAM+battery
        bytes[0x149] = 2 // 8KB RAM
        byteArrayOf(0x3E, 0x0A, 0xEA.toByte(), 0, 0, 0x3E, 0x5A, 0xEA.toByte(), 0, 0xA0.toByte(), 0x18, 0xFE.toByte())
            .copyInto(bytes, 0x150)
        var checksum = 0
        for (i in 0x134..0x14C) checksum = checksum - (bytes[i].toInt() and 255) - 1
        bytes[0x14D] = checksum.toByte()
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

    @Test fun slotThreeKeepsScreenshotAndLoadsAfterReopeningRom() {
        val game = rom().apply {
            fun word(offset: Int, value: Long) {
                for (i in 0..3) this[offset + i] = (value ushr (8 * i)).toByte()
            }
            // Mode 3: continuously draw EWRAM[0x1000] into the first video pixel.
            word(0xC0, 0xE59F0018); word(0xC4, 0xE59F1018); word(0xC8, 0xE1C010B0)
            word(0xCC, 0xE59F0014); word(0xD0, 0xE59F2014)
            word(0xD4, 0xE1D210B0); word(0xD8, 0xE1C010B0); word(0xDC, 0xEAFFFFFC)
            word(0xE0, 0x04000000); word(0xE4, 0x0403)
            word(0xE8, 0x06000000); word(0xEC, 0x02001000)
        }
        assertTrue(GbaBridge.nativeLoadRom(game, game.size))
        val repository = SaveRepository(context)
        val id = "screenshot-slot-three"
        try {
            assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 31, 2))
            repeat(3) { GbaBridge.nativeRunFrames(0, 1, 4_000_000) }
            val pixels = GbaBridge.nativeGetVideoBuffer()
            val frame = GbaBridge.nativeFrameCounter()
            assertTrue(repository.saveState(id, 3))
            val screenshot = GbaBridge.nativeStateScreenshot(repository.getStateFile(id, 3).path)!!
            assertEquals(240, screenshot[0]); assertEquals(160, screenshot[1])
            assertArrayEquals(pixels, screenshot.copyOfRange(2, screenshot.size))
            val preview = repository.statePreview(id, 3)!!
            assertEquals(240, preview.width); assertEquals(160, preview.height)
            val color = pixels[0]
            assertEquals(0xFF000000.toInt() or ((color and 255) shl 16) or
                (color and 0xFF00) or ((color ushr 16) and 255), preview.getPixel(0, 0))
            preview.recycle()
            assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 31 shl 10, 2))
            repeat(3) { GbaBridge.nativeRunFrames(0, 1, 4_000_000) }
            val bluePixels = GbaBridge.nativeGetVideoBuffer()
            assertNotEquals(pixels[0], bluePixels[0])
            val corruptBytes = repository.getStateFile(id, 3).readBytes()
            for (i in 0x68..0x6B) corruptBytes[i] = 0xFF.toByte()
            val corrupt = File(directory, "bad-state-with-red-screen.ss").apply { writeBytes(corruptBytes) }
            assertFalse(GbaBridge.nativeLoadState(3, corrupt.path))
            assertArrayEquals(bluePixels, GbaBridge.nativeGetVideoBuffer())
            assertTrue(repository.loadState(id, 3))
            assertArrayEquals(pixels, GbaBridge.nativeGetVideoBuffer())
            GbaBridge.nativeUnloadRom()
            assertTrue(GbaBridge.nativeLoadRom(game, game.size))
            assertTrue(repository.lastStateError, repository.loadState(id, 3))
            assertEquals(frame, GbaBridge.nativeFrameCounter())
            assertEquals(31, GbaBridge.nativeReadMemory(0x02001000, 2))
            assertArrayEquals(pixels, GbaBridge.nativeGetVideoBuffer())
            GbaBridge.nativeRunFrames(0, 1, 4_000_000)
            assertEquals(frame + 1, GbaBridge.nativeFrameCounter())
            assertTrue(repository.deleteState(id, 3))
            assertNull(repository.statePreview(id, 3))
        } finally { repository.deleteState(id, 3) }
    }

    @Test fun legacyStateWithoutScreenshotLoadsAndFailureExplainsWrongRom() {
        val repository = SaveRepository(context)
        val id = "legacy-state-test"
        try {
            assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 72, 2))
            assertTrue(repository.saveState(id, 3))
            val file = repository.getStateFile(id, 3)
            // Raw GBA machine state without optional extension data, as in older saves.
            file.writeBytes(file.readBytes().copyOf(0x61000))
            assertTrue(repository.lastStateError, repository.loadState(id, 3))
            assertEquals(72, GbaBridge.nativeReadMemory(0x02001000, 2))
            assertNull(repository.statePreview(id, 3))
            assertTrue(GbaBridge.nativeLoadRom(rom(2), 4096))
            assertFalse(repository.loadState(id, 3))
            assertTrue(repository.lastStateError, repository.lastStateError.contains("ROM khác phiên bản"))
            file.writeBytes(byteArrayOf(1, 2, 3))
            assertFalse(repository.loadState(id, 3))
            assertTrue(repository.lastStateError, repository.lastStateError.contains("thiếu dữ liệu"))
        } finally { repository.deleteState(id, 3) }
    }

    @Test fun gbAndGbcScreenshotsSurviveStateReload() {
        for (color in listOf(false, true)) {
            val game = gbRom(color)
            assertTrue(GbaBridge.nativeLoadRom(game, game.size))
            repeat(5) { GbaBridge.nativeRunFrames(0, 1, 4_000_000) }
            val pixels = GbaBridge.nativeGetVideoBuffer()
            val state = File(directory, "screen-${color}.ss")
            assertTrue(GbaBridge.nativeSaveState(3, state.path))
            val image = GbaBridge.nativeStateScreenshot(state.path)!!
            assertEquals(160, image[0]); assertEquals(144, image[1])
            assertArrayEquals(pixels, image.copyOfRange(2, image.size))
            assertTrue(GbaBridge.nativeLoadRom(game, game.size))
            assertTrue(GbaBridge.nativeLoadState(3, state.path))
            assertArrayEquals(pixels, GbaBridge.nativeGetVideoBuffer())
        }
    }

    @Test fun repeatedSlotThreeSavesReloadWithBatteryAndFastForward() {
        // An optional user-owned ROM can be supplied without bundling it in the tests.
        val verificationRom = InstrumentationRegistry.getArguments().getString("verificationRom")
        val game = verificationRom?.let { File(it).readBytes() } ?: rom(8)
        val repository = SaveRepository(context)
        val id = "repeated-slot-three"
        try {
            assertTrue(GbaBridge.nativeLoadRom(game, game.size))
            for (speed in listOf(1f, 2f, 0f)) {
                GbaBridge.nativeSetFastForward(speed)
                repeat(120) { GbaBridge.nativeRunFrames(0, 1, 4_000_000) }
                if (verificationRom == null) assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 912, 2))
                val frame = GbaBridge.nativeFrameCounter()
                assertTrue(repository.saveState(id, 3))
                val pixels = GbaBridge.nativeGetVideoBuffer()
                val ram = GbaBridge.nativeSnapshotRam()
                val batteryBefore = File(directory, "slot-three-before.sav")
                val batteryAfter = File(directory, "slot-three-after.sav")
                assertTrue(GbaBridge.nativeSaveBattery(batteryBefore.path))
                assertTrue(GbaBridge.nativeLoadRom(game, game.size))
                assertTrue(repository.lastStateError, repository.loadState(id, 3))
                assertEquals(frame, GbaBridge.nativeFrameCounter())
                assertArrayEquals(ram, GbaBridge.nativeSnapshotRam())
                assertArrayEquals(pixels, GbaBridge.nativeGetVideoBuffer())
                assertTrue(GbaBridge.nativeSaveBattery(batteryAfter.path))
                assertArrayEquals(batteryBefore.readBytes(), batteryAfter.readBytes())
            }
        } finally { repository.deleteState(id, 3) }
    }

    @Test fun saveDialogShowsCapturedImageAndLoadReturnsToGame() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File(directory, "save-dialog.gba").apply { writeBytes(rom(7)) }
        val id = com.gba.nativeemu.core.RomManager.hashRom(file)
        val repository = SaveRepository(context)
        repository.deleteState(id, 1)
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW; data = Uri.fromFile(file); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        fun find(label: String, clickable: Boolean = true): android.view.accessibility.AccessibilityNodeInfo? {
            val deadline = SystemClock.uptimeMillis() + 10000
            while (SystemClock.uptimeMillis() < deadline) {
                val queue = java.util.ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                instrumentation.uiAutomation.rootInActiveWindow?.let { queue.add(it) }
                while (!queue.isEmpty()) {
                    val node = queue.removeFirst()
                    if (node.text?.toString() == label || node.contentDescription?.toString() == label) {
                        if (!clickable || node.isClickable) return node
                        var parent = node.parent
                        while (parent != null) {
                            if (parent.isClickable) return parent
                            parent = parent.parent
                        }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let { queue.add(it) }
                }
                SystemClock.sleep(100)
            }
            return null
        }
        fun click(label: String) {
            val node = find(label)
            assertNotNull(label, node)
            assertTrue(label, node!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            click("Menu"); click("Lưu / Tải")
            assertNotNull(find("Quản lý Lưu / Tải Game", false))
            assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 123, 2))
            click("LƯU")
            assertNotNull(find("Ảnh lúc lưu Vị trí 1", false))
            instrumentation.uiAutomation.takeScreenshot()?.let { screen ->
                File(directory, "slot-preview-ui.png").outputStream().use {
                    screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                screen.recycle()
            }
            assertTrue(repository.stateExists(id, 1))
            assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 456, 2))
            click("TẢI")
            // The game's menu becomes accessible again only after the dialog closes.
            assertNotNull(find("Menu"))
            assertEquals(123, GbaBridge.nativeReadMemory(0x02001000, 2))
            val frame = GbaBridge.nativeFrameCounter()
            SystemClock.sleep(150)
            assertTrue(GbaBridge.nativeFrameCounter() > frame)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
            repository.deleteState(id, 1)
        }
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

    @Test fun fiveScreenshottedSlotsStayWithinBackupImportLimit() {
        val repository = SaveRepository(context)
        val id = "five-screenshots-backup"
        val input = File(directory, "flash-one-megabit.sav").apply { writeBytes(ByteArray(131072) { 0xFF.toByte() }) }
        val backup = File(directory, "five-slots.json")
        try {
            assertTrue(GbaBridge.nativeLoadBattery(input.path))
            GbaBridge.nativeRunFrames(0, 1, 4_000_000)
            for (slot in 1..5) assertTrue(repository.saveState(id, slot))
            val settings = com.gba.nativeemu.storage.EmulatorSettings()
            val layout = com.gba.nativeemu.storage.CustomLayoutState()
            assertTrue(repository.exportAllDataToJsonUri(id, Uri.fromFile(backup), settings, layout, layout))
            assertTrue("Exported backups must fit the import limit", backup.length() < 16 * 1024 * 1024)
            for (slot in 1..5) repository.deleteState(id, slot)
            val result = repository.importAllDataFromJsonUri(id, Uri.fromFile(backup))
            assertTrue(result.errorMessage, result.success)
            assertEquals(5, result.statesRestoredCount)
            for (slot in 1..5) {
                assertTrue(repository.lastStateError, repository.loadState(id, slot))
                assertNotNull(repository.statePreview(id, slot))
            }
        } finally {
            for (slot in 1..5) repository.deleteState(id, slot)
            repository.getBatterySaveFile(id).delete()
            backup.delete(); input.delete()
        }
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
        val previewBefore = GbaBridge.nativeStateScreenshot(repository.getStateFile(id, 1).path)
        val result = repository.importAllDataFromJsonUri(id, Uri.fromFile(json))
        assertTrue(result.errorMessage, result.success)
        assertTrue(result.batteryRestored)
        assertEquals(1, result.statesRestoredCount)
        assertArrayEquals(previewBefore, GbaBridge.nativeStateScreenshot(repository.getStateFile(id, 1).path))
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
            val properties = android.view.MotionEvent.PointerProperties().apply { id = 0 }
            val coordinates = android.view.MotionEvent.PointerCoords().apply { setAxisValue(android.view.MotionEvent.AXIS_X, 1f) }
            val motion = android.view.MotionEvent.obtain(0, SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_MOVE,
                1, arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_JOYSTICK, 0)
            instrumentation.runOnMainSync { assertTrue(activity.onGenericMotionEvent(motion)) }
            motion.recycle()
            SystemClock.sleep(150)
            assertEquals(0, GbaBridge.nativeReadMemory(0x04000130, 2) and (GbaBridge.KEY_A or GbaBridge.KEY_RIGHT))
            instrumentation.runOnMainSync { activity.onInputDeviceRemoved(123) }
            SystemClock.sleep(150)
            assertEquals(GbaBridge.KEY_A or GbaBridge.KEY_RIGHT,
                GbaBridge.nativeReadMemory(0x04000130, 2) and (GbaBridge.KEY_A or GbaBridge.KEY_RIGHT))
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
    @Test fun gbAndGbcRunSaveAndRestoreWithoutGbaMemoryCasts() {
        for (color in listOf(false, true)) {
            val game = gbRom(color)
            assertTrue(GbaBridge.nativeLoadRom(game, game.size))
            assertEquals(1, GbaBridge.nativePlatform())
            assertEquals(160 * 144, GbaBridge.nativeGetVideoBuffer().size)
            assertTrue(GbaBridge.nativeFramePeriodNs() in 16_000_000.0..17_000_000.0)
            repeat(8) { GbaBridge.nativeRunFrames(0, 8, 4_000_000) }
            assertFalse(GbaBridge.nativeAddCheat("GBA on GB", "82001000 0001", 1))
            assertFalse(GbaBridge.nativeWriteMemory(0x02001000, 1, 2))
            assertEquals(0, GbaBridge.nativeSnapshotRam().size)
            val state = File(directory, "gb-state.ss")
            assertTrue(GbaBridge.nativeSaveState(1, state.path))
            assertTrue(GbaBridge.nativeValidateState(state.readBytes()))
            assertTrue(GbaBridge.nativeLoadState(1, state.path))
            val battery = File(directory, "gb-save.sav")
            assertTrue(GbaBridge.nativeSaveBattery(battery.path))
            assertEquals(8192L, battery.length())
            assertFalse(GbaBridge.nativeValidateBatterySize(512))
            assertTrue(GbaBridge.nativeValidateBatterySize(8192))
            assertTrue(GbaBridge.nativeLoadBattery(battery.path))
        }
    }

    @Test fun mbc3BatteryContainsRtcAndCanReopen() {
        val game = gbRom(color = true, rtc = true)
        assertTrue(GbaBridge.nativeLoadRom(game, game.size))
        repeat(8) { GbaBridge.nativeRunFrames(0, 4, 4_000_000) }
        val battery = File(directory, "rtc.sav")
        assertTrue(GbaBridge.nativeSaveBattery(battery.path))
        assertTrue(battery.length() > 8192)
        assertTrue(GbaBridge.nativeLoadRom(game, game.size))
        assertTrue(GbaBridge.nativeLoadBattery(battery.path))
        val copy = File(directory, "rtc-copy.sav")
        assertTrue(GbaBridge.nativeSaveBattery(copy.path))
        assertEquals(battery.length(), copy.length())
    }

    @Test fun failedStateLoadDoesNotChangeRamOrBattery() {
        val valid = File(directory, "valid-state.ss")
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 123, 2))
        assertTrue(GbaBridge.nativeSaveState(1, valid.path))
        val corrupted = valid.readBytes()
        // Header and extension offsets remain valid, CPU cycles force deserialize failure.
        for (i in 0x68..0x6B) corrupted[i] = 0xFF.toByte()
        val bad = File(directory, "bad-cpu.ss").apply { writeBytes(corrupted) }
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 456, 2))
        val before = File(directory, "before.sav")
        val after = File(directory, "after.sav")
        assertTrue(GbaBridge.nativeSaveBattery(before.path))
        assertFalse(GbaBridge.nativeLoadState(1, bad.path))
        assertEquals(456, GbaBridge.nativeReadMemory(0x02001000, 2))
        assertTrue(GbaBridge.nativeSaveBattery(after.path))
        assertArrayEquals(before.readBytes(), after.readBytes())
    }

    @Test fun fastForwardRunsSameEmulatedFramesAndReturnsCleanlyToOneX() {
        val initial = File(directory, "ff-start.ss")
        assertTrue(GbaBridge.nativeSaveState(1, initial.path))
        val startingFrame = GbaBridge.nativeFrameCounter()
        repeat(30) { GbaBridge.nativeRunFrames(0, 1, 4_000_000) }
        assertEquals(startingFrame + 30, GbaBridge.nativeFrameCounter())
        val normalRam = GbaBridge.nativeSnapshotRam()
        assertTrue(GbaBridge.nativeLoadState(1, initial.path))
        GbaBridge.nativeSetFastForward(8f)
        var remaining = 30
        while (remaining > 0) remaining -= GbaBridge.nativeRunFrames(0, remaining, 4_000_000)
        assertEquals(startingFrame + 30, GbaBridge.nativeFrameCounter())
        assertArrayEquals(normalRam, GbaBridge.nativeSnapshotRam())
        GbaBridge.nativeSetFastForward(0f)
        assertTrue(GbaBridge.nativeRunFrames(0, 64, 1_000_000) in 1..64)
        GbaBridge.nativeSetFastForward(1f)
        assertEquals(1, GbaBridge.nativeRunFrames(0, 1, 1_000_000))
    }

    @Test fun settingsAreIsolatedPerRomAndSessionCanResume() {
        val manager = com.gba.nativeemu.storage.SettingsManager(context)
        manager.selectGame("settings-a")
        manager.saveSettings(com.gba.nativeemu.storage.EmulatorSettings(fastForwardSpeed = 4f))
        manager.selectGame("settings-b")
        manager.saveSettings(com.gba.nativeemu.storage.EmulatorSettings(fastForwardSpeed = 1.5f))
        manager.selectGame("settings-a")
        assertEquals(4f, manager.loadSettings().fastForwardSpeed)
        val repository = SaveRepository(context)
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 99, 2))
        assertTrue(repository.saveSession("resume-test"))
        assertTrue(repository.thumbnailFile("resume-test").exists())
        assertTrue(GbaBridge.nativeWriteMemory(0x02001000, 11, 2))
        assertTrue(repository.resumeSession("resume-test"))
        assertEquals(99, GbaBridge.nativeReadMemory(0x02001000, 2))
        repository.clearSession("resume-test")
        assertFalse(repository.resumeSession("resume-test"))
    }

    @Test fun invalidBootRomIsRejectedWithoutReplacingGame() {
        val before = GbaBridge.nativeFrameCounter()
        val bad = File(directory, "bad-bios.bin").apply { writeBytes(ByteArray(256)) }
        assertFalse(GbaBridge.nativeLoadBootRom(bad.path))
        // A plausible interrupt table must not bypass the platform's BIOS size check.
        bad.writeBytes(ByteArray(256) { if (it % 4 == 3) 0xEA.toByte() else 0 })
        assertFalse(GbaBridge.nativeLoadBootRom(bad.path))
        assertTrue(GbaBridge.nativeIsRomLoaded())
        assertEquals(before, GbaBridge.nativeFrameCounter())
    }

    @Test fun backgroundRunnerDoesNotAutosaveAndStopsBeforeSwitchingCore() {
        val repository = SaveRepository(context)
        val file = repository.getBatterySaveFile("auto-test")
        file.delete()
        val runner = com.gba.nativeemu.core.EmulationRunner({ 0 }, {}, {})
        try {
            runner.resume()
            val beforeRun = GbaBridge.nativeFrameCounter()
            SystemClock.sleep(5500)
            assertTrue(GbaBridge.nativeFrameCounter() > beforeRun)
            assertFalse("Playing past the old five-second interval must not create a save", file.exists())
            runner.pause()
            val before = GbaBridge.nativeFrameCounter()
            SystemClock.sleep(200)
            assertEquals(before, GbaBridge.nativeFrameCounter())
            com.gba.nativeemu.core.EmulationRunner.stopCurrent()
            assertFalse(file.exists())
        } finally { runner.close(); file.delete() }
    }

    @Test fun landscapeGameStartsAtOneXAndSpeedControlsStayInSettings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File(directory, "menu-speed.gba").apply { writeBytes(rom()) }
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW; data = Uri.fromFile(file); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }) as MainActivity
        fun find(label: String, clickable: Boolean = false): android.view.accessibility.AccessibilityNodeInfo? {
            val deadline = SystemClock.uptimeMillis() + 10000
            while (SystemClock.uptimeMillis() < deadline) {
                val queue = java.util.ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                instrumentation.uiAutomation.rootInActiveWindow?.let { queue.add(it) }
                while (!queue.isEmpty()) {
                    val node = queue.removeFirst()
                    assertFalse("Speed telemetry must stay off the game overlay", node.text?.contains("thực tế") == true)
                    if (node.text?.toString() == label || node.contentDescription?.toString() == label) {
                        node.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                        if (!clickable || node.isClickable) return node
                        node.parent?.takeIf { it.isClickable }?.let { return it }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let { queue.add(it) }
                }
                SystemClock.sleep(100)
            }
            return null
        }
        try {
            val menu = find("Menu", true)
            assertNotNull(menu)
            assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE, activity.resources.configuration.orientation)
            instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
            assertNotNull(find("Tốc độ hiện tại: 1x"))
            assertTrue(find("2.0x", true)!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            assertNotNull(find("Tốc độ hiện tại: 2.0x"))
            assertTrue(find("1x", true)!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            assertNotNull(find("Tốc độ hiện tại: 1x"))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test fun gbaClockOffsetSurvivesBatteryReloadBeforeHardwareDetection() {
        val game = rom()
        game.copyOfRange(0xC0, 0xD4).copyInto(game, 0x200)
        // Branch to relocated program, keeping the GPIO register area free.
        byteArrayOf(0x7E, 0, 0, 0xEA.toByte()).copyInto(game, 0)
        assertTrue(GbaBridge.nativeLoadRom(game, game.size))
        repeat(4) { GbaBridge.nativeStepFrame(0) }
        val clock = ByteArray(24)
        "GBRT".toByteArray().copyInto(clock)
        clock[4] = 1
        clock[8] = 0x10; clock[9] = 0x0E // offset = 3600 seconds, little endian
        clock[16] = 0x40
        assertTrue(GbaBridge.nativeRestoreClock(clock))
        assertArrayEquals(clock, GbaBridge.nativeClockState())
        val repository = SaveRepository(context)
        assertTrue(repository.saveBattery("rtc-offset-test"))
        assertTrue(GbaBridge.nativeLoadRom(game, game.size))
        assertEquals(0, GbaBridge.nativeClockState().size)
        assertTrue(repository.loadBattery("rtc-offset-test"))
        assertArrayEquals(clock, GbaBridge.nativeClockState())
    }

    @Test fun pauseAndCloseDoNotCreateAutomaticSaves() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File(directory, "manual-only.gba").apply { writeBytes(rom(3)) }
        val id = com.gba.nativeemu.core.RomManager.hashRom(file)
        val repository = SaveRepository(context)
        val battery = repository.getBatterySaveFile(id)
        val session = repository.sessionFile(id)
        assertFalse(battery.exists())
        assertFalse(session.exists())
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW; data = Uri.fromFile(file); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(750)
            instrumentation.runOnMainSync { activity.moveTaskToBack(true) }
            instrumentation.waitForIdleSync()
            assertFalse("Pause must not save battery automatically", battery.exists())
            assertFalse("Pause must not save a session automatically", session.exists())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
        assertFalse("Destroy must not save battery automatically", battery.exists())
        assertFalse("Destroy must not save a session automatically", session.exists())
    }

}
