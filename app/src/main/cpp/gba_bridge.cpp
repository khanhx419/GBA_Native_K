#include <jni.h>
#include <string>
#include <sstream>
#include <vector>
#include <mutex>
#include <cstdio>
#include <algorithm>
#include <chrono>
#include <atomic>
#include <limits>
#include <mgba/internal/gba/savedata.h>
#include <mgba/internal/gb/gb.h>
#include <mgba/internal/gb/mbc.h>
#include <mgba/gba/interface.h>
#include <mgba/internal/gb/serialize.h>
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
static std::string sStateError;
static struct VFile* sRomVf = nullptr;
static void* sRomBufferCopy = nullptr;
static size_t sRomBufferSize = 0;

static constexpr unsigned VIDEO_STRIDE = 256, VIDEO_HEIGHT = 224;
static uint32_t sVideoBuffer[VIDEO_STRIDE * VIDEO_HEIGHT];
static std::mutex sVideoMutex;
static std::vector<uint32_t> sPresented;
static unsigned sWidth = 240, sHeight = 160, sPresentedWidth = 240, sPresentedHeight = 160;
static uint64_t sVideoSequence = 0, sUploadedSequence = 0;
static bool sFastForward = false;
static bool sFastForwardAudio = false;
static float sSpeed = 1.0f;
static int64_t sLastPresentation = 0;
static int64_t clockNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}
static void publishVideo() {
    std::lock_guard<std::mutex> lock(sVideoMutex);
    sPresentedWidth = sWidth; sPresentedHeight = sHeight;
    sPresented.resize(sWidth * sHeight);
    for (unsigned y = 0; y < sHeight; ++y)
        std::copy_n(sVideoBuffer + y * VIDEO_STRIDE, sWidth, sPresented.data() + y * sWidth);
    ++sVideoSequence;
}

static int16_t sAudioBuffer[4096 * 2];

static AudioEngine sAudioEngine;
static VideoRenderer sVideoRenderer;
static bool sIsVideoInitialized = false;
static void stepCore(int keyMask, bool display, bool audio) {
    if (!sCore) return;
    if (sCore->platform(sCore) == mPLATFORM_GBA)
        static_cast<GBA*>(sCore->board)->video.frameskipCounter = display ? 0 : 1;
    else static_cast<GB*>(sCore->board)->video.frameskipCounter = display ? 0 : 1;
    sCore->setKeys(sCore, keyMask);
    sCore->runFrame(sCore);
    unsigned width, height;
    sCore->desiredVideoDimensions(sCore, &width, &height);
    sWidth = std::min(width, VIDEO_STRIDE); sHeight = std::min(height, VIDEO_HEIGHT);
    auto* left = sCore->getAudioChannel(sCore, 0);
    auto* right = sCore->getAudioChannel(sCore, 1);
    if (left && right) {
        int available = std::min({blip_samples_avail(left), blip_samples_avail(right), 4096});
        if (available > 0) {
            blip_read_samples(left, sAudioBuffer, available, 1);
            blip_read_samples(right, sAudioBuffer + 1, available, 1);
            if (audio && (!sFastForward || (sFastForwardAudio && sSpeed > 1.0f))) sAudioEngine.writeSamples(sAudioBuffer, available);
        }
    }
    if (display) publishVideo();
}


static std::atomic<int32_t> sTiltX{0}, sTiltY{0}, sGyroZ{0};
static std::atomic<int> sSolar{0};
static std::atomic<bool> sRumble{false};
static mRotationSource sRotation = {
    [](mRotationSource*) {},
    [](mRotationSource*) { return sTiltX.load(); },
    [](mRotationSource*) { return sTiltY.load(); },
    [](mRotationSource*) { return sGyroZ.load(); }
};
static mRumble sRumbleSource = { [](mRumble*, int enabled) { sRumble.store(enabled != 0); } };
static GBALuminanceSource sLuminance = {
    [](GBALuminanceSource*) {},
    [](GBALuminanceSource*) -> uint8_t { return uint8_t(255 - GBA_LUX_LEVELS[std::clamp(sSolar.load(), 0, 9)]); }
};
static void flushCartridgeClock() {
    if (sCore && sCore->platform(sCore) == mPLATFORM_GB) {
        auto* gb = static_cast<GB*>(sCore->board);
        if (gb->memory.mbcType == GB_MBC3_RTC) GBMBCRTCWrite(gb);
        else if (gb->memory.mbcType == GB_HuC3) GBMBCHuC3Write(gb);
        else if (gb->memory.mbcType == GB_TAMA5) GBMBCTAMA5Write(gb);
    }
}

static bool validBatterySize(size_t size) {
    if (!sCore) return false;
    if (sCore->platform(sCore) == mPLATFORM_GBA)
        return size == 512 || size == 8192 || size == 32768 || size == 65536 || size == 131072;
    auto* gb = static_cast<GB*>(sCore->board);
    const size_t ram = gb->sramSize;
    if (ram && size == ram) return true;
    switch (gb->memory.mbcType) {
    case GB_MBC3_RTC: return size == ram + sizeof(GBMBCRTCSaveBuffer) || size == ram + sizeof(GBMBCRTCSaveBuffer) - 4;
    case GB_HuC3: return size == ram + sizeof(GBMBCHuC3SaveBuffer);
    case GB_TAMA5: return size == ram + sizeof(GBMBCTAMA5SaveBuffer);
    default: return false;
    }
}

static void cleanUpCore() {
    sAudioEngine.stop();
    sRumble.store(false);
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
static bool validateState(const uint8_t* bytes, size_t size, std::string* error = nullptr) {
    auto fail = [&](const char* message) { if (error) *error = message; return false; };
    if (!sCore || size < sCore->stateSize(sCore) || size > 2 * 1024 * 1024)
        return fail("State bị thiếu dữ liệu hoặc kích thước không hợp lệ.");
    auto read32 = [&](size_t offset) -> uint32_t {
        return uint32_t(bytes[offset]) | (uint32_t(bytes[offset + 1]) << 8) |
            (uint32_t(bytes[offset + 2]) << 16) | (uint32_t(bytes[offset + 3]) << 24);
    };
    const uint32_t magic = read32(0);
    if (sCore->platform(sCore) == mPLATFORM_GBA) {
        if (magic < GBASavestateMagic || magic > GBASavestateMagic + GBASavestateVersion)
            return fail("State không đúng định dạng mGBA hoặc được tạo bởi bản mới hơn.");
        if (read32(8) != static_cast<GBA*>(sCore->board)->romCrc32)
            return fail("State thuộc ROM khác phiên bản. Hãy mở đúng file ROM đã dùng khi lưu.");
    } else {
        if (magic < GBSavestateMagic || magic > GBSavestateMagic + GBSavestateVersion)
            return fail("State không đúng định dạng GB/GBC hoặc được tạo bởi bản mới hơn.");
        if (read32(4) != static_cast<GB*>(sCore->board)->romCrc32)
            return fail("State thuộc ROM khác phiên bản. Hãy mở đúng file ROM đã dùng khi lưu.");
    }
    size_t cursor = sCore->stateSize(sCore);
    if (cursor == size) return true;
    while (cursor + 16 <= size) {
        const uint32_t tag = read32(cursor);
        const uint32_t length = read32(cursor + 4);
        const uint64_t offset = uint64_t(read32(cursor + 8)) | (uint64_t(read32(cursor + 12)) << 32);
        if (!tag) return true;
        if (!length || offset < cursor + 16 || offset > size || length > size - offset)
            return fail("Dữ liệu bổ sung của state bị hỏng hoặc ghi chưa hoàn tất.");
        cursor += 16;
    }
    return fail("State bị cắt mất phần dữ liệu bổ sung.");
}

// Keep the screenshot in the same atomic file as the machine state. USE_PNG is
// disabled, so mGBA's normal raw-state writer does not capture pixels itself.
static bool saveStateWithScreen(VFile* vf) {
    if (!mCoreSaveStateNamed(sCore, vf, SAVESTATE_SAVEDATA | SAVESTATE_RTC | SAVESTATE_METADATA)) return false;
    mStateExtdata extdata;
    mStateExtdataInit(&extdata);
    bool ok = mCoreExtractExtdata(sCore, vf, &extdata);
    std::vector<uint32_t> pixels(sWidth * sHeight);
    for (unsigned y = 0; y < sHeight; ++y)
        std::copy_n(sVideoBuffer + y * VIDEO_STRIDE, sWidth, pixels.data() + y * sWidth);
    mStateExtdataItem screenshot{static_cast<int32_t>(pixels.size() * sizeof(uint32_t)), pixels.data(), nullptr};
    mStateExtdataPut(&extdata, EXTDATA_SCREENSHOT, &screenshot);
    if (sCore && sCore->platform(sCore) == mPLATFORM_GBA &&
        (static_cast<GBA*>(sCore->board)->memory.hw.devices & HW_RTC)) {
        const auto& rtc = static_cast<GBA*>(sCore->board)->memory.hw.rtc;
        auto* rtcBytes = static_cast<uint8_t*>(malloc(24));
        if (rtcBytes) {
            memset(rtcBytes, 0, 24);
            memcpy(rtcBytes, "GBRT\x01", 5);
            uint64_t offset = static_cast<int64_t>(rtc.offset);
            for (int i = 0; i < 8; ++i) rtcBytes[8 + i] = uint8_t(offset >> (8 * i));
            rtcBytes[16] = rtc.control;
            mStateExtdataItem rtcItem{24, rtcBytes, free};
            mStateExtdataPut(&extdata, EXTDATA_RTC, &rtcItem);
        }
    }
    if (ok) {
        vf->truncate(vf, sCore->stateSize(sCore));
        ok = vf->seek(vf, sCore->stateSize(sCore), SEEK_SET) >= 0 && mStateExtdataSerialize(&extdata, vf);
    }
    mStateExtdataDeinit(&extdata);
    return ok;
}

static void restoreStateRtcExtdata(VFile* vf) {
    if (!sCore || sCore->platform(sCore) != mPLATFORM_GBA) return;
    mStateExtdata extdata;
    mStateExtdataInit(&extdata);
    if (mCoreExtractExtdata(sCore, vf, &extdata)) {
        mStateExtdataItem item{};
        if (mStateExtdataGet(&extdata, EXTDATA_RTC, &item) && item.data && item.size == 24) {
            const auto* data = static_cast<const uint8_t*>(item.data);
            if (memcmp(data, "GBRT", 4) == 0 && data[4] == 1) {
                uint64_t offset = 0;
                for (int i = 0; i < 8; ++i) offset |= uint64_t(data[8 + i]) << (8 * i);
                const auto signedOffset = static_cast<int64_t>(offset);
                if (signedOffset >= std::numeric_limits<time_t>::min() &&
                    signedOffset <= std::numeric_limits<time_t>::max()) {
                    auto& hw = static_cast<GBA*>(sCore->board)->memory.hw;
                    if (!(hw.devices & HW_RTC)) GBAHardwareInitRTC(&hw);
                    hw.rtc.offset = static_cast<time_t>(signedOffset);
                    hw.rtc.control = data[16];
                }
            }
        }
    }
    mStateExtdataDeinit(&extdata);
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeInit(
    JNIEnv* env, jobject /*thiz*/, jstring internalDir) {
    LOGI("GbaBridge nativeInit completed");
    return JNI_TRUE;
}

static bool loadRomVf(VFile* vf) {
    sRomVf = vf;
    if (!vf || vf->size(vf) < 0xC0 || vf->size(vf) > 64 * 1024 * 1024) { cleanUpCore(); return false; }
    sCore = mCoreFindVF(vf);
    if (!sCore) { cleanUpCore(); return false; }
    mCoreInitConfig(sCore, nullptr);
    if (!sCore->init(sCore)) { cleanUpCore(); return false; }
    sCoreInitialized = true;
    memset(sVideoBuffer, 0, sizeof(sVideoBuffer));
    sCore->setVideoBuffer(sCore, (color_t*)sVideoBuffer, VIDEO_STRIDE);
    sCore->setAudioBufferSize(sCore, 2048);
    blip_set_rates(sCore->getAudioChannel(sCore, 0), sCore->frequency(sCore), 48000);
    blip_set_rates(sCore->getAudioChannel(sCore, 1), sCore->frequency(sCore), 48000);
    if (!sCore->loadROM(sCore, vf)) { cleanUpCore(); return false; }
    sRomVf = nullptr;
    sCore->reset(sCore);
    if (sCore->platform(sCore) == mPLATFORM_GB) {
        VFile* memorySave = VFileMemChunk(nullptr, 0);
        if (memorySave && !sCore->loadSave(sCore, memorySave)) memorySave->close(memorySave);
    }
    sCore->setPeripheral(sCore, mPERIPH_ROTATION, &sRotation);
    sCore->setPeripheral(sCore, mPERIPH_RUMBLE, &sRumbleSource);
    if (sCore->platform(sCore) == mPLATFORM_GBA)
        sCore->setPeripheral(sCore, mPERIPH_GBA_LUMINANCE, &sLuminance);
    sCore->desiredVideoDimensions(sCore, &sWidth, &sHeight);
    if (sWidth > VIDEO_STRIDE || sHeight > VIDEO_HEIGHT) { cleanUpCore(); return false; }
    sFastForward = false; sSpeed = 1.0f; sLastPresentation = 0;
    publishVideo();
    sAudioEngine.reset();
    // A busy or missing route must not leave the game silent for the whole session:
    // let the worker's service() retry opening the stream.
    if (!sAudioEngine.start(48000)) sAudioEngine.disconnected();
    return true;
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadRom(JNIEnv* env, jobject, jbyteArray rom, jint size) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!rom || size < 0xC0 || size > env->GetArrayLength(rom) || size > 64 * 1024 * 1024) return JNI_FALSE;
    std::vector<uint8_t> bytes(size);
    env->GetByteArrayRegion(rom, 0, size, reinterpret_cast<jbyte*>(bytes.data()));
    cleanUpCore();
    return loadRomVf(VFileMemChunk(bytes.data(), bytes.size()));
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadRomFile(JNIEnv* env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!path) return JNI_FALSE;
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return JNI_FALSE;
    auto* vf = VFileOpen(chars, O_RDONLY);
    env->ReleaseStringUTFChars(path, chars);
    cleanUpCore();
    return loadRomVf(vf);
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeValidateBatterySize(JNIEnv*, jobject, jint size) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return size > 0 && validBatterySize(static_cast<size_t>(size));
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeHasBattery(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore) return false;
    return sCore->platform(sCore) == mPLATFORM_GBA ?
        GBASavedataSize(&static_cast<GBA*>(sCore->board)->memory.savedata) > 0 :
        static_cast<GB*>(sCore->board)->sramSize > 0;
}
JNIEXPORT jbyteArray JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeClockState(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || sCore->platform(sCore) != mPLATFORM_GBA ||
        !(static_cast<GBA*>(sCore->board)->memory.hw.devices & HW_RTC)) return env->NewByteArray(0);
    const auto& rtc = static_cast<GBA*>(sCore->board)->memory.hw.rtc;
    uint8_t data[24] = {'G','B','R','T',1};
    uint64_t offset = static_cast<int64_t>(rtc.offset);
    for (int i = 0; i < 8; ++i) data[8 + i] = uint8_t(offset >> (8 * i));
    data[16] = rtc.control;
    jbyteArray result = env->NewByteArray(24);
    if (result) env->SetByteArrayRegion(result, 0, 24, reinterpret_cast<const jbyte*>(data));
    return result;
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRestoreClock(JNIEnv* env, jobject, jbyteArray bytes) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || sCore->platform(sCore) != mPLATFORM_GBA || !bytes || env->GetArrayLength(bytes) != 24) return false;
    auto& hw = static_cast<GBA*>(sCore->board)->memory.hw;
    uint8_t data[24]; env->GetByteArrayRegion(bytes, 0, 24, reinterpret_cast<jbyte*>(data));
    if (memcmp(data, "GBRT", 4) || data[4] != 1) return false;
    uint64_t offset = 0;
    for (int i = 0; i < 8; ++i) offset |= uint64_t(data[8 + i]) << (8 * i);
    const auto signedOffset = static_cast<int64_t>(offset);
    if (signedOffset < std::numeric_limits<time_t>::min() || signedOffset > std::numeric_limits<time_t>::max()) return false;
    if (!(hw.devices & HW_RTC)) GBAHardwareInitRTC(&hw);
    hw.rtc.offset = static_cast<time_t>(signedOffset); hw.rtc.control = data[16];
    return true;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadBootRom(JNIEnv* env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || !path) return JNI_FALSE;
    const char* text = env->GetStringUTFChars(path, nullptr);
    if (!text) return JNI_FALSE;
    VFile* vf = VFileOpen(text, O_RDONLY);
    env->ReleaseStringUTFChars(path, text);
    if (!vf) return JNI_FALSE;
    const auto size = vf->size(vf);
    const bool valid = sCore->platform(sCore) == mPLATFORM_GBA ?
        size == 16384 && GBAIsBIOS(vf) : (size == 256 || size == 2304) && GBIsBIOS(vf);
    if (!valid) { vf->close(vf); return JNI_FALSE; }
    if (sCore->platform(sCore) == mPLATFORM_GB) {
        auto* gb = static_cast<GB*>(sCore->board);
        if (gb->biosVf) { gb->biosVf->close(gb->biosVf); gb->biosVf = nullptr; }
    }
    if (!sCore->loadBIOS(sCore, vf, 0)) { vf->close(vf); return JNI_FALSE; }
    sCore->opts.useBios = true; sCore->opts.skipBios = false;
    sCore->reset(sCore); sAudioEngine.reset(); publishVideo();
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSensors(JNIEnv*, jobject, jint x, jint y, jint gyro, jint solar) {
    sTiltX.store(x); sTiltY.store(y); sGyroZ.store(gyro); sSolar.store(std::clamp(int(solar), 0, 9));
}
JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRumble(JNIEnv*, jobject) { return sRumble.load(); }

JNIEXPORT jdouble JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeFramePeriodNs(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return sCore ? 1e9 * sCore->frameCycles(sCore) / sCore->frequency(sCore) : 16742706.0;
}
JNIEXPORT jlong JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeFrameCounter(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return sCore ? sCore->frameCounter(sCore) : 0;
}
JNIEXPORT jint JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativePlatform(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return sCore ? sCore->platform(sCore) : -1;
}
JNIEXPORT jint JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRunFrames(JNIEnv*, jobject, jint keys, jint frames, jlong budget) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || frames <= 0) return 0;
    sAudioEngine.service();
    const auto started = clockNs();
    int done = 0;
    do {
        const auto now = clockNs();
        const bool display = !sFastForward || now - sLastPresentation >= 16000000;
        stepCore(keys, display, true);
        if (display) sLastPresentation = now;
        ++done;
    } while (done < std::clamp(int(frames), 1, 64) && clockNs() - started < std::clamp(int64_t(budget), int64_t(1000000), int64_t(8000000)));
    return done;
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

    stepCore(keyMask, false, false);
}

JNIEXPORT jintArray JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeGetVideoBuffer(
    JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    const int totalPixels = sWidth * sHeight;
    jintArray result = env->NewIntArray(totalPixels);
    if (result) for (unsigned y = 0; y < sHeight; ++y)
        env->SetIntArrayRegion(result, y * sWidth, sWidth, (jint*)(sVideoBuffer + y * VIDEO_STRIDE));
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeSaveState(
    JNIEnv* env, jobject /*thiz*/, jint slot, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || !path) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    if (!pathStr) return JNI_FALSE;
    const std::string destination(pathStr);
    const std::string temporary = destination + ".tmp";
    env->ReleaseStringUTFChars(path, pathStr);
    struct VFile* vf = VFileOpen(temporary.c_str(), O_CREAT | O_TRUNC | O_RDWR);

    if (!vf) {
        LOGE("Failed to open file for save state: %d", slot);
        return JNI_FALSE;
    }
    bool success = saveStateWithScreen(vf);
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

JNIEXPORT jstring JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeStateError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    return env->NewStringUTF(sStateError.c_str());
}

JNIEXPORT jintArray JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeStateScreenshot(JNIEnv* env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || !path) return nullptr;
    const char* text = env->GetStringUTFChars(path, nullptr);
    if (!text) return nullptr;
    VFile* vf = VFileOpen(text, O_RDONLY);
    env->ReleaseStringUTFChars(path, text);
    if (!vf) return nullptr;
    const auto size = vf->size(vf);
    std::vector<uint8_t> bytes;
    bool valid = size > 0 && size <= 2 * 1024 * 1024;
    if (valid) {
        bytes.resize(size);
        valid = vf->read(vf, bytes.data(), size) == size && validateState(bytes.data(), size);
    }
    mStateExtdata extdata;
    mStateExtdataInit(&extdata);
    jintArray result = nullptr;
    if (valid && mCoreExtractExtdata(sCore, vf, &extdata)) {
        mStateExtdataItem item{};
        mStateExtdataGet(&extdata, EXTDATA_SCREENSHOT, &item);
        unsigned width = 0, height = 0;
        if (item.size == 240 * 160 * 4) { width = 240; height = 160; }
        else if (item.size == 160 * 144 * 4) { width = 160; height = 144; }
        else if (item.size == 256 * 224 * 4) { width = 256; height = 224; }
        if (item.data && width) {
            result = env->NewIntArray(width * height + 2);
            const jint dimensions[] = {static_cast<jint>(width), static_cast<jint>(height)};
            if (result) {
                env->SetIntArrayRegion(result, 0, 2, dimensions);
                env->SetIntArrayRegion(result, 2, width * height, static_cast<const jint*>(item.data));
            }
        }
    }
    mStateExtdataDeinit(&extdata);
    vf->close(vf);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeLoadState(
    JNIEnv* env, jobject /*thiz*/, jint slot, jstring path) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    sStateError.clear();
    if (!sCore) { sStateError = "Chưa mở ROM."; return JNI_FALSE; }
    if (!path) { sStateError = "Không mở được tệp state."; return JNI_FALSE; }

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    if (!pathStr) { sStateError = "Không mở được tệp state."; return JNI_FALSE; }
    struct VFile* vf = VFileOpen(pathStr, O_RDONLY);

    if (!vf) {
        sStateError = "Không mở được tệp state.";
        LOGE("Failed to open file for load state: slot=%d, path=%s", slot, pathStr);
        env->ReleaseStringUTFChars(path, pathStr);
        return JNI_FALSE;
    }

    size_t fileSize = vf->size(vf);
    LOGI("nativeLoadState: slot=%d, size=%zu, path=%s", slot, fileSize, pathStr);

    if (fileSize < sCore->stateSize(sCore) || fileSize > 2 * 1024 * 1024) {
        sStateError = "State bị thiếu dữ liệu hoặc kích thước không hợp lệ.";
        vf->close(vf); env->ReleaseStringUTFChars(path, pathStr); return JNI_FALSE;
    }
    std::vector<uint8_t> contents(fileSize);
    const bool read = vf->read(vf, contents.data(), fileSize) == static_cast<ssize_t>(fileSize);
    if (!read) sStateError = "Không đọc đủ dữ liệu state.";
    const bool valid = read && validateState(contents.data(), fileSize, &sStateError);
    vf->seek(vf, 0, SEEK_SET);
    if (!valid) { vf->close(vf); env->ReleaseStringUTFChars(path, pathStr); return JNI_FALSE; }
    VFile* previous = VFileMemChunk(nullptr, 0);
    if (!previous || !saveStateWithScreen(previous)) {
        sStateError = "Không tạo được bản khôi phục an toàn trước khi tải.";
        if (previous) previous->close(previous);
        vf->close(vf); env->ReleaseStringUTFChars(path, pathStr); return JNI_FALSE;
    }
    const int flags = SAVESTATE_SAVEDATA | SAVESTATE_RTC | SAVESTATE_SCREENSHOT;
    bool success = mCoreLoadStateNamed(sCore, vf, flags);
    if (success) {
        restoreStateRtcExtdata(vf);
    } else {
        sStateError = "mGBA từ chối trạng thái CPU/BIOS trong state. Phiên hiện tại đã được khôi phục.";
        previous->seek(previous, 0, SEEK_SET);
        if (mCoreLoadStateNamed(sCore, previous, flags))
            restoreStateRtcExtdata(previous);
        else
            sStateError = "Tải và khôi phục state đều thất bại. Hãy khởi động lại ROM.";
    }
    previous->close(previous);
    sCore->desiredVideoDimensions(sCore, &sWidth, &sHeight);
    sLastPresentation = 0;
    publishVideo();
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

    if (!path) return JNI_FALSE;
    flushCartridgeClock();
    void* sram = nullptr;
    size_t size = sCore->savedataClone(sCore, &sram);
    if (!sram || size == 0) { free(sram); return JNI_FALSE; }

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    if (!pathStr) { free(sram); return JNI_FALSE; }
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
    if (!sCore || !path) return JNI_FALSE;

    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    if (!pathStr) return JNI_FALSE;
    VFile* input = VFileOpen(pathStr, O_RDONLY);
    bool success = false;
    if (input) {
        const auto size = input->size(input);
        if (size > 0 && size <= 1048576 && validBatterySize(size)) {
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
        sLastPresentation = 0;
        publishVideo();
    }
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeAddCheat(
    JNIEnv* env, jobject /*thiz*/, jstring name, jstring code, jint type, jboolean validateOnly) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (!sCore || sCore->platform(sCore) != mPLATFORM_GBA || !name || !code || type < 0 || type > 3 || env->GetStringLength(code) > 8192) return JNI_FALSE;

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
    if (sCore->platform(sCore) != mPLATFORM_GBA || !isCheatRamRange(addr, size)) return JNI_FALSE;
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
    std::lock_guard<std::mutex> lock(sCoreMutex);
    const bool next = ratio != 1.0f;
    if (ratio != sSpeed) {
        sFastForward = next; sSpeed = ratio; sAudioEngine.reset(); sLastPresentation = 0;
        if (sCore) for (int channel = 0; channel < 2; ++channel)
            blip_set_rates(sCore->getAudioChannel(sCore, channel), sCore->frequency(sCore),
                48000.0 / std::max(1.0f, ratio));
    }
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeFastForwardAudio(JNIEnv*, jobject, jboolean enabled) {
    std::lock_guard<std::mutex> lock(sCoreMutex);
    if (sFastForwardAudio != bool(enabled)) sAudioEngine.reset();
    sFastForwardAudio = enabled;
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
        sLastPresentation = 0;
        publishVideo();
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
    sUploadedSequence = 0;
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

    stepCore(keyMask, true, true);
}

JNIEXPORT void JNICALL
Java_com_gba_nativeemu_core_GbaBridge_nativeRedrawFrame(JNIEnv*, jobject) {
    // GL never holds the core lock and never executes emulation.
    if (!sIsVideoInitialized) return;
    std::vector<uint32_t> pixels;
    unsigned width = 0, height = 0;
    {
        std::lock_guard<std::mutex> lock(sVideoMutex);
        if (sVideoSequence != sUploadedSequence && !sPresented.empty()) {
            pixels = sPresented; width = sPresentedWidth; height = sPresentedHeight;
            sUploadedSequence = sVideoSequence;
        }
    }
    if (!pixels.empty()) {
        sVideoRenderer.setSourceSize(width, height);
        sVideoRenderer.updateTexture(pixels.data());
    }
    sVideoRenderer.render();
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
