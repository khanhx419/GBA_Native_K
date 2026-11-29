#ifndef AUDIO_ENGINE_H
#define AUDIO_ENGINE_H

#include <cstdint>
#include <cstddef>
#include <atomic>
#include <aaudio/AAudio.h>
#include "audio_ring.h"

class AudioEngine {
public:
    AudioEngine();
    ~AudioEngine();

    bool start(int sampleRate = 44100);
    void stop();
    void pause();
    void resume();
    void reset();
    void disconnected() { mDisconnected.store(true); }
    bool isRunning() const { return mIsRunning.load(); }
    void service();

    void writeSamples(const int16_t* samples, size_t numFrames);
    void setMuted(bool muted);
    void setVolume(float volume);
    int getSampleRate() const { return mSampleRate; }

    aaudio_data_callback_result_t onAudioReady(
        void* audioData,
        int32_t numFrames);

private:
    static constexpr size_t RING_BUFFER_CAPACITY_FRAMES = 8192;
    static constexpr size_t MAX_QUEUED_FRAMES = 4800; // 100 ms at 48 kHz
    AudioRing<RING_BUFFER_CAPACITY_FRAMES> mRing;
    std::atomic<bool> mResetRequested{false};

    bool mRecoveryPending = false;
    int64_t mNextRecoveryNs = 0;
    AAudioStream* mStream = nullptr;
    int mSampleRate = 44100;
    std::atomic<bool> mMuted{false};
    std::atomic<float> mVolume{1.0f};
    std::atomic<bool> mDisconnected{false};
    std::atomic<bool> mIsRunning{false};
};

#endif // AUDIO_ENGINE_H
