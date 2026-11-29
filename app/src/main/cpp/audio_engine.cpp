#include "audio_engine.h"
#include <cstring>
#include <algorithm>
#include <chrono>
#include <android/log.h>

#define LOG_TAG "GbaAudioEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static aaudio_data_callback_result_t aaudioCallback(
    AAudioStream* /*stream*/,
    void* userData,
    void* audioData,
    int32_t numFrames) {
    auto* engine = static_cast<AudioEngine*>(userData);
    return engine ? engine->onAudioReady(audioData, numFrames) : AAUDIO_CALLBACK_RESULT_STOP;
}

AudioEngine::AudioEngine() {

}

AudioEngine::~AudioEngine() {
    stop();
}

bool AudioEngine::start(int sampleRate) {
    if (mIsRunning.load()) {
        stop();
    }

    mSampleRate = sampleRate;
    mResetRequested.store(true);


    AAudioStreamBuilder* builder = nullptr;
    aaudio_result_t result = AAudio_createStreamBuilder(&builder);
    if (result != AAUDIO_OK) {
        LOGE("Failed to create AAudioStreamBuilder: %s", AAudio_convertResultToText(result));
        return false;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSampleRate(builder, mSampleRate);
    AAudioStreamBuilder_setDataCallback(builder, aaudioCallback, this);
    AAudioStreamBuilder_setErrorCallback(builder, [](AAudioStream*, void* data, aaudio_result_t) {
        // The callback must not close its own stream. The emulation worker recovers it.
        static_cast<AudioEngine*>(data)->disconnected();
    }, this);

    result = AAudioStreamBuilder_openStream(builder, &mStream);
    AAudioStreamBuilder_delete(builder);

    if (result != AAUDIO_OK || !mStream) {
        LOGE("Failed to open AAudioStream: %s", AAudio_convertResultToText(result));
        mStream = nullptr;
        return false;
    }

    result = AAudioStream_requestStart(mStream);
    if (result != AAUDIO_OK) {
        LOGE("Failed to start AAudioStream: %s", AAudio_convertResultToText(result));
        AAudioStream_close(mStream);
        mStream = nullptr;
        return false;
    }

    mIsRunning.store(true);
    LOGI("AAudio stream started successfully (%d Hz stereo)", mSampleRate);
    return true;
}

void AudioEngine::stop() {
    mRecoveryPending = false;
    mIsRunning.store(false);
    if (mStream) {
        AAudioStream_requestStop(mStream);
        AAudioStream_close(mStream);
        mStream = nullptr;
    }
}

void AudioEngine::pause() {
    if (mStream && mIsRunning.load()) {
        AAudioStream_requestPause(mStream);
    }
}

void AudioEngine::resume() {
    if (mStream && mIsRunning.load()) {
        AAudioStream_requestStart(mStream);
    }
}

void AudioEngine::service() {
    if (mDisconnected.exchange(false)) mRecoveryPending = true;
    const auto now = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
    if (mRecoveryPending && now >= mNextRecoveryNs) {
        // A route can remain unavailable briefly after disconnect. Keep trying
        // without opening streams repeatedly or using the realtime callback.
        const bool recovered = start(mSampleRate);
        mRecoveryPending = !recovered;
        mNextRecoveryNs = now + 1000000000LL;
    }
}

void AudioEngine::reset() {
    mResetRequested.store(true);

}

void AudioEngine::setMuted(bool muted) {
    mMuted.store(muted);
}

void AudioEngine::setVolume(float volume) {
    mVolume.store(std::clamp(volume, 0.0f, 1.0f));
}

void AudioEngine::writeSamples(const int16_t* samples, size_t numFrames) {
    if (!mIsRunning.load() || numFrames == 0) return;
    // Emulation and the audio device run on different clocks. Without a cap the
    // queue slowly fills to its capacity and stays there (~170 ms of lag).
    const size_t queued = mRing.size();
    if (queued >= MAX_QUEUED_FRAMES) return;
    mRing.write(samples, std::min(numFrames, MAX_QUEUED_FRAMES - queued));
}

aaudio_data_callback_result_t AudioEngine::onAudioReady(
    void* audioData,
    int32_t numFrames) {

    int16_t* out = static_cast<int16_t*>(audioData);

    if (mResetRequested.exchange(false, std::memory_order_acq_rel)) {
        mRing.discard();
    }
    const float volume = mMuted.load(std::memory_order_relaxed) ? 0.0f :
        mVolume.load(std::memory_order_relaxed);
    const size_t read = mRing.read(out, static_cast<size_t>(numFrames), volume);
    std::memset(out + read * 2, 0, (numFrames - read) * 2 * sizeof(int16_t));
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}
