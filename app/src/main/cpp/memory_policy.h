#pragma once
#include <cstdint>

// EWRAM only. IWRAM commonly contains the stack, interrupt state and executable code.
inline bool isCheatRamRange(uint32_t address, int width) {
    return (width == 1 || width == 2 || width == 4) &&
        address % width == 0 && address >= 0x02000000u &&
        address <= 0x02040000u - static_cast<uint32_t>(width);
}
