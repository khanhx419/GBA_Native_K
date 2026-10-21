#include <jni.h>
#include <string>
#include <sstream>
#include <vector>
#include <mutex>
#include <cstdio>
#include <algorithm>
#include "memory_policy.h"
#include <android/log.h>

#include <mgba/core/core.h>
#include <mgba/core/interface.h>
#include <mgba/core/blip_buf.h>
#include <mgba/core/cheats.h>
#include <mgba/core/serialize.h>
#include <mgba/internal/gba/cheats.h>
#include <mgba/internal/gba/gba.h>
#include <mgba/internal/gba/memory.h>
#include <mgba/internal/gba/serialize.h>
#include <mgba-util/vfs.h>

#include "audio_engine.h"
#include "video_renderer.h"

#define LOG_TAG "GbaBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex sCoreMutex;
static struct mCore* sCore = nullptr;
static bool sCoreInitialized = false;
static struct VFile* sRomVf = nullptr;
static void* sRomBufferCopy = nullptr;
static size_t sRomBufferSize = 0;

static uint32_t sVideoBuffer[VideoRenderer::GBA_WIDTH * VideoRenderer::GBA_HEIGHT];
static int16_t sAudioBuffer[4096 * 2];

static AudioEngine sAudioEngine;
static VideoRenderer sVideoRenderer;
static bool sIsVideoInitialized = false;


static void cleanUpCore() {
    sAudioEngine.stop();
    if (sCore) {
        if (sCoreInitialized) sCore->unloadROM(sCore);
        mCoreConfigDeinit(&sCore->config);
        if (sCoreInitialized) sCore->deinit(sCore);
        else free(sCore);
        sCoreInitialized = false;
        sCore = nullptr;
    }
    if (sRomVf) {
        sRomVf->close(sRomVf);
        sRomVf = nullptr;
    }
    if (sRomBufferCopy) {
        free(sRomBufferCopy);
        sRomBufferCopy = nullptr;
        sRomBufferSize = 0;
    }
}

// Validate raw mGBA states and extension bounds before parsing or replacing slots.
// mGBA otherwise only warns about a ROM CRC mismatch and still loads it.
static bool validateState(const uint8_t* bytes, size_t size) {
    if (!sCore || size < sCore->stateSize(sCore) || size > 2 * 1024 * 1024) return false;
    auto read32 = [&](size_t offset) -> uint32_t {
        return uint32_t(bytes[offset]) | (uint32_t(bytes[offset + 1]) << 8) |
            (uint32_t(bytes[offset + 2]) << 16) | (uint32_t(bytes[offset + 3]) << 24);
    };
    const uint32_t magic = read32(0);
    if (magic < GBASavestateMagic || magic > GBASavestateMagic + GBASavestateVersion ||
        read32(8) != static_cast<GBA*>(sCore->board)->romCrc32) return false;
    size_t cursor = sCore->stateSize(sCore);
    if (cursor == size) return true;
    while (cursor + 16 <= size) {
        const uint32_t tag = read32(cursor);
        const uint32_t length = read32(cursor + 4);
        const uint64_t offset = uint64_t(read32(cursor + 8)) | (uint64_t(read32(cursor + 12)) << 32);
        if (!tag) return true;
        if (!length || offset < cursor + 16 || offset > size || length > size - offset) return false;
        cursor += 16;
    }
    return false;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeInit(
    JNIEnv* env, jobject /*thiz*/, jstring internalDir) {
    LOGI("GbaBridge nativeInit completed");
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadRom(
    JNIEnv* env, jobject /*thiz*/, jbyteArray romBytes, jint romSize) {
    std::lock_guard<std::mutex> lock(sCoreMutex);

    cleanUpCore();

    if (!romBytes || romSize < 0xC0 || romSize > 64 * 1024 * 1024 || romSize > env->GetArrayLength(romBytes)) {
        LOGE("Invalid ROM buffer or size");
        return JNI_FALSE;
    }

    sRomBufferCopy = malloc(romSize);
    if (!sRomBufferCopy) {
        LOGE("Failed to allocate memory for ROM copy");
        return JNI_FALSE;
    }

    jbyte* buffer = env->GetByteArrayElements(romBytes, nullptr);
    if (!buffer) { cleanUpCore(); return JNI_FALSE; }
    memcpy(sRomBufferCopy, buffer, romSize);
    env->ReleaseByteArrayElements(romBytes, buffer, JNI_ABORT);
    sRomBufferSize = romSize;

    sRomVf = VFileFromMemory(sRomBufferCopy, sRomBufferSize);
    if (!sRomVf) {
        LOGE("Failed to create VFile from memory");
        cleanUpCore();
        return JNI_FALSE;
    }

    if (sRomVf->size(sRomVf) < 0xC0 || sRomVf->size(sRomVf) > 64 * 1024 * 1024) {
        cleanUpCore(); return JNI_FALSE;
    }
    sCore = mCoreFindVF(sRomVf);
    // Reject unknown/non-GBA files instead of casting another platform to GBA.
    if (sCore && sCore->platform(sCore) != mPLATFORM_GBA) {
        free(sCore); sCore = nullptr;
    }

    if (!sCore) {
        LOGE("Failed to create mCore for GBA");
        cleanUpCore();
        return JNI_FALSE;
    }

    mCoreInitConfig(sCore, nullptr);
    if (!sCore->init(sCore)) { cleanUpCore(); return JNI_FALSE; }
    sCoreInitialized = true;


    // Set 240x160 video buffer
    memset(sVideoBuffer, 0, sizeof(sVideoBuffer));
    sCore->setVideoBuffer(sCore, (color_t*)sVideoBuffer, VideoRenderer::GBA_WIDTH);

    // Audio setup (44.1kHz stereo)
    sCore->setAudioBufferSize(sCore, 2048);
    blip_set_rates(sCore->getAudioChannel(sCore, 0), sCore->frequency(sCore), 44100);
    blip_set_rates(sCore->getAudioChannel(sCore, 1), sCore->frequency(sCore), 44100);

    bool loaded = sCore->loadROM(sCore, sRomVf);
    if (!loaded) {
        LOGE("Failed to load ROM into mCore");
        cleanUpCore();
        return JNI_FALSE;
    }

    sRomVf = nullptr; // mGBA owns and closes the ROM VFile now.
    sCore->reset(sCore);
    sAudioEngine.reset();
    sAudioEngine.start(44100);

    LOGI("GBA ROM loaded successfully (%d bytes)", romSize);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadRomFile(
    JNIEnv* env, jobject /*thiz*/, jstring romPath) {
    std::lock_guard<std::mutex> lock(sCoreMutex);

    cleanUpCore();

    const char* pathStr = env->GetStringUTFChars(romPath, nullptr);
    if (!pathStr) return JNI_FALSE;

    sRomVf = VFileOpen(pathStr, O_RDONLY);
    env->ReleaseStringUTFChars(romPath, pathStr);

    if (!sRomVf) {
        LOGE("Failed to open ROM file");
        return JNI_FALSE;
    }

    if (sRomVf->size(sRomVf) < 0xC0 || sRomVf->size(sRomVf) > 64 * 1024 * 1024) {
        cleanUpCore(); return JNI_FALSE;
    }
    sCore = mCoreFindVF(sRomVf);
    // Reject unknown/non-GBA files instead of casting another platform to GBA.
    if (sCore && sCore->platform(sCore) != mPLATFORM_GBA) {
        free(sCore); sCore = nullptr;
    }

    if (!sCore) {
        LOGE("Failed to create mCore");
        cleanUpCore();
        return JNI_FALSE;
    }

    mCoreInitConfig(sCore, nullptr);
    if (!sCore->init(sCore)) { cleanUpCore(); return JNI_FALSE; }
    sCoreInitialized = true;

    memset(sVideoBuffer, 0, sizeof(sVideoBuffer));
    sCore->setVideoBuffer(sCore, (color_t*)sVideoBuffer, VideoRenderer::GBA_WIDTH);

    sCore->setAudioBufferSize(sCore, 2048);
    blip_set_rates(sCore->getAudioChannel(sCore, 0), sCore->frequency(sCore), 44100);
    blip_set_rates(sCore->getAudioChannel(sCore, 1), sCore->frequency(sCore), 44100);

    bool loaded = sCore->loadROM(sCore, sRomVf);
    if (!loaded) {
        LOGE("Failed to load ROM from file");
        cleanUpCore();
        return JNI_FALSE;
    }

    sRomVf = nullptr; // mGBA owns and closes the ROM VFile now.
    sCore->reset(sCore);
    sAudioEngine.reset();
    sAudioEngine.start(44100);

    LOGI("ROM loaded from file successfully");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeUnloadRom(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    cleanUpCore();
    LOGI("ROM unloaded");
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeIsRomLoaded(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return sCore != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeStepFrame(
    JNIEnv* /*env*/, jobject /*thiz*/, jint keyMask) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return;

    // Skip software scanline rasterization for intermediate fast-forward step
    if (sCore->board) {
        struct GBA* gba = static_cast<struct GBA*>(sCore->board);
        gba->video.frameskipCounter = 1;
    }

    sCore->setKeys(sCore, keyMask);
    sCore->runFrame(sCore);

    // Consume and discard audio samples so blip buffer does not overflow
    blip_t* left = sCore->getAudioChannel(sCore, 0);
    blip_t* right = sCore->getAudioChannel(sCore, 1);
    if (left && right) {
        int avail = blip_samples_avail(left);
        if (avail > 0) {
            if (avail > 4096) avail = 4096;
            blip_read_samples(left, sAudioBuffer, avail, 1);
            blip_read_samples(right, sAudioBuffer + 1, avail, 1);
            // Do NOT call sAudioEngine.writeSamples() on intermediate frames to prevent buffer bloat
        }
    }
}

JNIEXPORT jintArray JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeGetVideoBuffer(
    JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    constexpr int totalPixels = VideoRenderer::GBA_WIDTH * VideoRenderer::GBA_HEIGHT;
    jintArray result = env->NewIntArray(totalPixels);
    env->SetIntArrayRegion(result, 0, totalPixels, (jint*)sVideoBuffer);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSaveState(
    JNIEnv* env, jobject /*thiz*/, jint slot, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    const std::string destination(pathStr);
    const std::string temporary = destination + ".tmp";
    env->ReleaseStringUTFChars(path, pathStr);
    struct VFile* vf = VFileOpen(temporary.c_str(), O_CREAT | O_TRUNC | O_RDWR);

    if (!vf) {
        LOGE("Failed to open file for save state: %d", slot);
        return JNI_FALSE;
    }
    bool success = mCoreSaveStateNamed(sCore, vf, SAVESTATE_SAVEDATA | SAVESTATE_RTC);
    success = vf->sync(vf, nullptr, 0) && success;
    success = vf->close(vf) && success;
    success = success && std::rename(temporary.c_str(), destination.c_str()) == 0;
    if (!success) std::remove(temporary.c_str());

    LOGI("SaveState named: slot=%d, success=%d", slot, success);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeValidateState(JNIEnv* env, jobject, jbyteArray data) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!data) return JNI_FALSE;
    const auto size = env->GetArrayLength(data);
    if (size > 2 * 1024 * 1024) return JNI_FALSE;
    std::vector<uint8_t> bytes(size);
    env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte*>(bytes.data()));
    return validateState(bytes.data(), bytes.size()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadState(
    JNIEnv* env, jobject /*thiz*/, jint slot, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    struct VFile* vf = VFileOpen(pathStr, O_RDONLY);

    if (!vf) {
        LOGE("Failed to open file for load state: slot=%d, path=%s", slot, pathStr);
        env->ReleaseStringUTFChars(path, pathStr);
        return JNI_FALSE;
    }

    size_t fileSize = vf->size(vf);
    LOGI("nativeLoadState: slot=%d, size=%zu, path=%s", slot, fileSize, pathStr);

    if (fileSize < sCore->stateSize(sCore) || fileSize > 2 * 1024 * 1024) {
        vf->close(vf); env->ReleaseStringUTFChars(path, pathStr); return JNI_FALSE;
    }
    std::vector<uint8_t> contents(fileSize);
    const bool valid = vf->read(vf, contents.data(), fileSize) == static_cast<ssize_t>(fileSize) &&
        validateState(contents.data(), fileSize);
    vf->seek(vf, 0, SEEK_SET);
    if (!valid) { vf->close(vf); env->ReleaseStringUTFChars(path, pathStr); return JNI_FALSE; }
    // 1. Try standard mCoreLoadStateNamed with SAVESTATE_SAVEDATA | SAVESTATE_RTC
    bool success = mCoreLoadStateNamed(sCore, vf, SAVESTATE_SAVEDATA | SAVESTATE_RTC);
    LOGI("LoadState primary (SAVEDATA|RTC): slot=%d, success=%d", slot, success);

    // 2. If primary failed, try with flags = 0
    if (!success) {
        vf->seek(vf, 0, SEEK_SET);
        success = mCoreLoadStateNamed(sCore, vf, 0);
        LOGI("LoadState fallback (flags=0): slot=%d, success=%d", slot, success);
    }

    vf->close(vf);
    env->ReleaseStringUTFChars(path, pathStr);

    if (success) {
        sAudioEngine.reset();
    }

    LOGI("LoadState final: slot=%d, success=%d", slot, success);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSaveBattery(
    JNIEnv* env, jobject /*thiz*/, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return JNI_FALSE;

    void* sram = nullptr;
    size_t size = sCore->savedataClone(sCore, &sram);
    if (!sram || size == 0) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    const std::string destination(pathStr);
    const std::string temporary = destination + ".tmp";
    env->ReleaseStringUTFChars(path, pathStr);
    struct VFile* vf = VFileOpen(temporary.c_str(), O_CREAT | O_TRUNC | O_RDWR);

    if (!vf) {
        free(sram);
        return JNI_FALSE;
    }

    size_t written = vf->write(vf, sram, size);
    bool success = written == size && vf->sync(vf, nullptr, 0);
    success = vf->close(vf) && success;
    free(sram);
    success = success && std::rename(temporary.c_str(), destination.c_str()) == 0;
    if (!success) std::remove(temporary.c_str());
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadBattery(
    JNIEnv* env, jobject /*thiz*/, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    VFile* input = VFileOpen(pathStr, O_RDONLY);
    bool success = false;
    if (input) {
        const auto size = input->size(input);
        if (size == 512 || size == 8192 || size == 32768 || size == 65536 || size == 131072) {
            std::vector<uint8_t> bytes(static_cast<size_t>(size));
            if (input->read(input, bytes.data(), bytes.size()) == size) {
                VFile* memory = VFileMemChunk(bytes.data(), bytes.size());
                if (memory) {
                    success = sCore->loadSave(sCore, memory);
                    if (!success) memory->close(memory);
                }
            }
        }
        input->close(input);
    }
    env->ReleaseStringUTFChars(path, pathStr);

    LOGI("Battery save loaded: %d", success);
    if (success) {
        sCore->reset(sCore); // Games normally read battery data only during boot.
        sAudioEngine.reset();
    }
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeAddCheat(
    JNIEnv* env, jobject /*thiz*/, jstring name, jstring code, jint type, jboolean validateOnly) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || !name || !code || type < 0 || type > 3 || env->GetStringLength(code) > 8192) return JNI_FALSE;

    struct mCheatDevice* device = sCore->cheatDevice(sCore);
    if (!device) return JNI_FALSE;

    const char* nameStr = env->GetStringUTFChars(name, nullptr);
    const char* codeStr = env->GetStringUTFChars(code, nullptr);
    if (!nameStr || !codeStr) {
        if (nameStr) env->ReleaseStringUTFChars(name, nameStr);
        if (codeStr) env->ReleaseStringUTFChars(code, codeStr);
        return JNI_FALSE;
    }

    struct mCheatSet* set = device->createSet(device, nameStr);
    bool success = false;
    if (set) {
        std::stringstream ss(codeStr);
        std::string line;
        bool anyAdded = false;
        bool allValid = true;
        int lineCount = 0;
        while (std::getline(ss, line)) {
            size_t first = line.find_first_not_of(" \t\r\n");
            if (first == std::string::npos) continue;
            size_t last = line.find_last_not_of(" \t\r\n");
            std::string trimmed = line.substr(first, last - first + 1);
            if (trimmed.empty()) continue;
            const size_t valueLength = type <= 1 ? 4 : 8;
            if (++lineCount > 64 || trimmed.size() != 9 + valueLength || trimmed[8] != ' ' ||
                trimmed.substr(0, 8).find_first_not_of("0123456789ABCDEFabcdef") != std::string::npos ||
                trimmed.substr(9).find_first_not_of("0123456789ABCDEFabcdef") != std::string::npos) {
                allValid = false; break;
            }
            // AUTO means unencrypted CodeBreaker only; encrypted formats must be explicit.
            if (mCheatAddLine(set, trimmed.c_str(), type == 0 ? GBA_CHEAT_CODEBREAKER : type)) {
                anyAdded = true;
            } else { allValid = false; break; }
        }

        auto* gbaSet = reinterpret_cast<GBACheatSet*>(set);
        allValid = allValid && !gbaSet->hook && gbaSet->incompleteCheat == COMPLETE &&
            !gbaSet->incompletePatch && !gbaSet->remainingAddresses && mCheatPatchListSize(&set->romPatches) == 0 &&
            mCheatListSize(&set->list) > 0;
        for (size_t i = 0; allValid && i < mCheatListSize(&set->list); ++i) {
            const mCheat* cheat = mCheatListGetPointer(&set->list, i);
            allValid = cheat->type == CHEAT_ASSIGN && cheat->repeat == 1 &&
                isCheatRamRange(cheat->address, cheat->width);
        }
        if (anyAdded && allValid) {
            if (validateOnly) mCheatSetDeinit(set);
            else {
                mCheatAddSet(device, set);
                mCheatRefresh(device, set);
            }
            success = true;
        } else {
            mCheatSetDeinit(set); // This function already frees set.
        }
    }

    LOGI("Add cheat '%s' success=%d", nameStr, success);
    env->ReleaseStringUTFChars(name, nameStr);
    env->ReleaseStringUTFChars(code, codeStr);

    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeClearCheats(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return;

    struct mCheatDevice* device = sCore->cheatDevice(sCore);
    if (device) {
        mCheatDeviceClear(device);
        LOGI("Cheats cleared");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeWriteMemory(
    JNIEnv* /*env*/, jobject /*thiz*/, jint address, jint value, jint size) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return JNI_FALSE;
    uint32_t addr = static_cast<uint32_t>(address);
    if (!isCheatRamRange(addr, size)) return JNI_FALSE;
    uint32_t val = static_cast<uint32_t>(value);
    if (size == 1) {
        sCore->busWrite8(sCore, addr, static_cast<uint8_t>(val));
    } else if (size == 2) {
        sCore->busWrite16(sCore, addr, static_cast<uint16_t>(val));
    } else if (size == 4) {
        sCore->busWrite32(sCore, addr, val);
    }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeReadMemory(
    JNIEnv* /*env*/, jobject /*thiz*/, jint address, jint size) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return 0;
    uint32_t addr = static_cast<uint32_t>(address);
    if (size == 1) {
        return sCore->busRead8(sCore, addr);
    } else if (size == 2) {
        return sCore->busRead16(sCore, addr);
    } else if (size == 4) {
        return static_cast<jint>(sCore->busRead32(sCore, addr));
    }
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSnapshotRam(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || sCore->platform(sCore) != mPLATFORM_GBA) return env->NewByteArray(0);
    auto* gba = static_cast<GBA*>(sCore->board);
    // Scan EWRAM only; do not offer the stack/interrupt/executable IWRAM as editable data.
    jbyteArray result = env->NewByteArray(0x40000);
    if (result) env->SetByteArrayRegion(result, 0, 0x40000,
        reinterpret_cast<const jbyte*>(gba->memory.wram));
    return result;
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSetFastForward(
    JNIEnv* /*env*/, jobject /*thiz*/, jfloat ratio) {
    // Timing is controlled by the Kotlin frame pacer.
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSetAudioMute(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean muted) {
    sAudioEngine.setMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSetAudioVolume(
    JNIEnv* /*env*/, jobject /*thiz*/, jfloat volume) {
    sAudioEngine.setVolume(volume);
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeReset(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (sCore) {
        sCore->reset(sCore);
        sAudioEngine.reset();
        LOGI("Emulation reset");
    }
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeDestroy(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    cleanUpCore();
    sAudioEngine.stop();
    LOGI("GbaBridge destroyed");
}

// OpenGL ES surface callbacks
JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSurfaceCreated(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    sVideoRenderer.init();
    sIsVideoInitialized = true;
    LOGI("Surface created in GL thread");
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSurfaceChanged(
    JNIEnv* /*env*/, jobject /*thiz*/, jint width, jint height) {
    sVideoRenderer.setViewport(width, height);
    LOGI("Surface changed: %dx%d", width, height);
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRenderFrame(
    JNIEnv* /*env*/, jobject /*thiz*/, jint keyMask) {
    std::lock_guard<std::mutex> lock(sCoreMutex);

    if (sCore) {
        // Ensure full scanline rasterization for presented frame
        if (sCore->board) {
            struct GBA* gba = static_cast<struct GBA*>(sCore->board);
            gba->video.frameskipCounter = 0;
        }

        sCore->setKeys(sCore, keyMask);
        sCore->runFrame(sCore);

        // Feed audio
        blip_t* left = sCore->getAudioChannel(sCore, 0);
        blip_t* right = sCore->getAudioChannel(sCore, 1);
        if (left && right) {
            int avail = blip_samples_avail(left);
            if (avail > 0) {
                if (avail > 4096) avail = 4096;
                blip_read_samples(left, sAudioBuffer, avail, 1);
                blip_read_samples(right, sAudioBuffer + 1, avail, 1);
                sAudioEngine.writeSamples(sAudioBuffer, avail);
            }
        }
    }

    if (sIsVideoInitialized) {
        sVideoRenderer.updateTexture(sVideoBuffer);
        sVideoRenderer.render();
    }
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRedrawFrame(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (sIsVideoInitialized) {
        sVideoRenderer.render();
    }
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSetFilter(
    JNIEnv* /*env*/, jobject /*thiz*/, jint filterType) {
    sVideoRenderer.setFilter(static_cast<VideoFilter>(filterType));
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSetAspectRatio(
    JNIEnv* /*env*/, jobject /*thiz*/, jint mode) {
    sVideoRenderer.setAspectRatio(static_cast<AspectRatioMode>(mode));
}

} // extern "C"
