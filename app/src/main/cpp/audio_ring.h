#pragma once
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstddef>

// Single producer/single consumer. A full queue drops NEW samples, never moves
// the consumer's cursor or overwrites samples that it may still be reading.
template <size_t Capacity> class AudioRing {
    int16_t samples[Capacity * 2]{};
    std::atomic<size_t> writeHead{0}, readHead{0};
public:
    size_t write(const int16_t* input, size_t frames) {
        const size_t w = writeHead.load(std::memory_order_relaxed);
        const size_t r = readHead.load(std::memory_order_acquire);
        frames = std::min(frames, Capacity - (w - r));
        for (size_t i = 0; i < frames; ++i) {
            const size_t index = (w + i) % Capacity;
            samples[index * 2] = input[i * 2];
            samples[index * 2 + 1] = input[i * 2 + 1];
        }
        writeHead.store(w + frames, std::memory_order_release);
        return frames;
    }
    size_t read(int16_t* output, size_t frames, float volume) {
        const size_t r = readHead.load(std::memory_order_relaxed);
        const size_t w = writeHead.load(std::memory_order_acquire);
        frames = std::min(frames, w - r);
        for (size_t i = 0; i < frames; ++i) {
            const size_t index = (r + i) % Capacity;
            output[i * 2] = static_cast<int16_t>(samples[index * 2] * volume);
            output[i * 2 + 1] = static_cast<int16_t>(samples[index * 2 + 1] * volume);
        }
        readHead.store(r + frames, std::memory_order_release);
        return frames;
    }
    // Frames currently queued (approximate when called concurrently).
    size_t size() const {
        return writeHead.load(std::memory_order_acquire) - readHead.load(std::memory_order_acquire);
    }
    // Only the consumer may flush while callbacks are active.
    void discard() {
        readHead.store(writeHead.load(std::memory_order_acquire), std::memory_order_release);
    }
};
