#include "../../main/cpp/audio_ring.h"
#include "../../main/cpp/memory_policy.h"
#include <cassert>
#include <thread>
#include <iostream>

int main() {
    assert(isCheatRamRange(0x02000000, 1));
    assert(isCheatRamRange(0x0203FFFC, 4));
    assert(!isCheatRamRange(0x0203FFFE, 4));
    assert(!isCheatRamRange(0x02000001, 2));
    assert(!isCheatRamRange(0x03000000, 2));
    assert(!isCheatRamRange(0x04000130, 2));
    assert(!isCheatRamRange(0x08000000, 4));
    assert(!isCheatRamRange(0x02000000, 3));
    AudioRing<4> small;
    const int16_t input[] = {1, -1, 2, -2, 3, -3, 4, -4, 5, -5};
    int16_t output[10]{};
    assert(small.write(input, 5) == 4);
    assert(small.read(output, 2, 1) == 2 && output[2] == 2);
    assert(small.write(input + 8, 1) == 1);
    assert(small.read(output, 5, 1) == 3 && output[0] == 3 && output[4] == 5);
    assert(small.read(output, 1, 1) == 0);
    small.write(input, 4);
    assert(small.size() == 4);
    small.discard();
    assert(small.size() == 0);
    assert(small.read(output, 1, 1) == 0);

    AudioRing<128> ring;
    constexpr int count = 200000;
    std::thread producer([&] {
        for (int i = 0; i < count; ++i) {
            const int16_t sample[] = {static_cast<int16_t>(i % 30000), static_cast<int16_t>(-(i % 30000))};
            while (!ring.write(sample, 1)) std::this_thread::yield();
        }
    });
    for (int i = 0; i < count; ++i) {
        int16_t frame[2];
        while (!ring.read(frame, 1, 1)) std::this_thread::yield();
        assert(frame[0] == i % 30000 && frame[1] == -(i % 30000));
    }
    producer.join();
    std::cout << "Native safety checks passed (200000 stereo frames).\n";
}
