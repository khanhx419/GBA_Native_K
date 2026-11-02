package com.gba.nativeemu.core

import android.util.Log

object GbaBridge {
    var isLibraryLoaded: Boolean = false
        private set
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("gba_native")
            isLibraryLoaded = true
            Log.i("GbaBridge", "libgba_native.so loaded successfully")
        } catch (t: Throwable) {
            isLibraryLoaded = false
            loadError = t.message ?: t.toString()
            Log.e("GbaBridge", "FATAL: Failed to load libgba_native.so: $loadError", t)
        }
    }

    // GBA Key bitmasks
    const val KEY_A = 1 shl 0
    const val KEY_B = 1 shl 1
    const val KEY_SELECT = 1 shl 2
    const val KEY_START = 1 shl 3
    const val KEY_RIGHT = 1 shl 4
    const val KEY_LEFT = 1 shl 5
    const val KEY_UP = 1 shl 6
    const val KEY_DOWN = 1 shl 7
    const val KEY_R = 1 shl 8
    const val KEY_L = 1 shl 9

    // Video Filter modes
    const val FILTER_NEAREST = 0
    const val FILTER_BILINEAR = 1
    const val FILTER_LCD = 2
    const val FILTER_CRT = 3

    // Aspect Ratio modes
    const val ASPECT_FIT = 0      // Gốc 3:2
    const val ASPECT_STRETCH = 1  // Toàn màn hình an toàn (Thu hẹp 2 bên 16:9, tránh tai thỏ)
    const val ASPECT_1X = 2
    const val ASPECT_2X = 3
    const val ASPECT_3X = 4
    const val ASPECT_FULL = 5    // Tràn viền 100% cực đại

    // Cheat formats
    const val CHEAT_AUTODETECT = 0
    const val CHEAT_CODEBREAKER = 1
    const val CHEAT_GAMESHARK = 2
    const val CHEAT_ACTION_REPLAY = 3

    // Scanner types
    const val SCAN_TYPE_U8 = 1
    const val SCAN_TYPE_U16 = 2
    const val SCAN_TYPE_U32 = 4

    // Scanner compare modes
    const val SCAN_COMPARE_EXACT = 0
    const val SCAN_COMPARE_GREATER = 1
    const val SCAN_COMPARE_LESS = 2
    const val SCAN_COMPARE_CHANGED = 3

    external fun nativeInit(internalDir: String): Boolean
    external fun nativeLoadRom(romBytes: ByteArray, romSize: Int): Boolean
    external fun nativeLoadRomFile(romPath: String): Boolean
    external fun nativeUnloadRom()
    external fun nativeIsRomLoaded(): Boolean
    external fun nativeValidateBatterySize(size: Int): Boolean
    external fun nativeHasBattery(): Boolean
    external fun nativeClockState(): ByteArray
    external fun nativeRestoreClock(bytes: ByteArray): Boolean
    external fun nativeLoadBootRom(path: String): Boolean
    external fun nativeSensors(x: Int, y: Int, gyro: Int, solar: Int)
    external fun nativeRumble(): Boolean
    external fun nativeFramePeriodNs(): Double
    external fun nativeFrameCounter(): Long
    external fun nativePlatform(): Int
    external fun nativeRunFrames(keys: Int, frames: Int, budgetNs: Long): Int
    external fun nativeStepFrame(keyMask: Int)
    external fun nativeGetVideoBuffer(): IntArray
    external fun nativeSaveState(slot: Int, path: String): Boolean
    external fun nativeLoadState(slot: Int, path: String): Boolean
    external fun nativeStateError(): String
    external fun nativeStateScreenshot(path: String): IntArray?
    external fun nativeValidateState(bytes: ByteArray): Boolean
    external fun nativeSaveBattery(path: String): Boolean
    external fun nativeLoadBattery(path: String): Boolean
    external fun nativeAddCheat(name: String, code: String, type: Int, validateOnly: Boolean = false): Boolean
    external fun nativeClearCheats()
    external fun nativeWriteMemory(address: Int, value: Int, size: Int): Boolean
    external fun nativeReadMemory(address: Int, size: Int): Int
    external fun nativeSnapshotRam(): ByteArray
    external fun nativeSetFastForward(ratio: Float)
    external fun nativeFastForwardAudio(enabled: Boolean)
    external fun nativeSetAudioMute(muted: Boolean)
    external fun nativeSetAudioVolume(volume: Float)
    external fun nativeReset()
    external fun nativeDestroy()

    // OpenGL ES Renderer callbacks
    external fun nativeSurfaceCreated()
    external fun nativeSurfaceChanged(width: Int, height: Int)
    external fun nativeRenderFrame(keyMask: Int)
    external fun nativeRedrawFrame()
    external fun nativeSetFilter(filterType: Int)
    external fun nativeSetAspectRatio(mode: Int)
}
