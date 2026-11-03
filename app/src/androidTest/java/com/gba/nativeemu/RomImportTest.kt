package com.gba.nativeemu

import android.content.ContextWrapper
import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gba.nativeemu.core.RomManager
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RomImportTest {
    private fun awaitTemporaryCleanup(root: File) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        fun hasTemporary() = File(root, "roms").listFiles().orEmpty().any { it.extension == "tmp" }
        while (hasTemporary() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertFalse(hasTemporary())
    }
    private fun withImporter(test: (RomManager, File) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File.createTempFile("rom-import-", ".dir", base.cacheDir)
        check(root.delete() && root.mkdir())
        val context = object : ContextWrapper(base) { override fun getFilesDir() = root }
        try { test(RomManager(context), root) } finally { root.deleteRecursively() }
    }

    @Test fun freshImportWorksWithoutProviderMetadataAndKeepsRomIdentity() = withImporter { importer, _ ->
        runBlocking {
            val info = importer.importRomWithTimeout(Uri.parse("content://com.gba.nativeemu.test.roms/valid"))
            assertEquals("GBA", info.system)
            assertEquals("IMPORT TEST", info.title)
            assertEquals(4096L, info.fileSize)
            assertEquals(RomManager.hashRom(File(info.filePath)), info.romId)
            try {
                assertTrue(com.gba.nativeemu.core.GbaBridge.nativeLoadRomFile(info.filePath))
                assertEquals(1, com.gba.nativeemu.core.GbaBridge.nativeRunFrames(0, 1, 4_000_000))
            } finally { com.gba.nativeemu.core.GbaBridge.nativeUnloadRom() }
        }
    }

    @Test fun blockedCloudReadTimesOutAndNextRomCanStillOpen() = withImporter { importer, root ->
        runBlocking {
            val started = SystemClock.elapsedRealtime()
            try {
                importer.importRomWithTimeout(Uri.parse("content://com.gba.nativeemu.test.roms/slow"), 150)
                fail("A blocked provider must time out")
            } catch (_: TimeoutCancellationException) { }
            assertTrue("Timeout must not wait for a blocked provider", SystemClock.elapsedRealtime() - started < 1500)
            val info = importer.importRomWithTimeout(Uri.parse("content://com.gba.nativeemu.test.roms/valid"))
            assertTrue(File(info.filePath).exists())
            awaitTemporaryCleanup(root)
        }
    }

    @Test fun cancellingBlockedCloudReadDoesNotWaitForProvider() = withImporter { importer, root ->
        runBlocking {
            val job = launch { importer.importRomWithTimeout(Uri.parse("content://com.gba.nativeemu.test.roms/slow")) }
            delay(100)
            val started = SystemClock.elapsedRealtime()
            job.cancelAndJoin()
            assertTrue(SystemClock.elapsedRealtime() - started < 1500)
            val info = importer.importRomWithTimeout(Uri.parse("content://com.gba.nativeemu.test.roms/valid"))
            assertEquals("IMPORT TEST", info.title)
            awaitTemporaryCleanup(root)
        }
    }
}
