package com.gba.nativeemu.storage

object BackupRules {
    fun validBatterySize(size: Int): Boolean = size in listOf(512, 8192, 32768, 65536, 131072)
}

private fun Float.bounded(min: Float, max: Float, fallback: Float): Float =
    if (isFinite()) coerceIn(min, max) else fallback

fun EmulatorSettings.validated() = copy(
    solarLevel = solarLevel.coerceIn(0, 9),
    videoFilter = videoFilter.coerceIn(0, 4),
    aspectMode = aspectMode.takeIf { it in 0..5 } ?: 0,
    fastForwardSpeed = if (fastForwardSpeed == 0f) 0f else fastForwardSpeed.bounded(1f, 16f, 2f),
    volume = volume.bounded(0f, 1f, 1f),
    gamepadOpacity = gamepadOpacity.bounded(0.1f, 1f, 0.85f),
    orientationMode = orientationMode.takeIf { it in 0..2 } ?: 0,
    movementMode = movementMode.takeIf { it in 0..2 } ?: 0
)

fun ElementLayout.validated() = copy(
    offsetX = offsetX.bounded(-4096f, 4096f, 0f),
    offsetY = offsetY.bounded(-4096f, 4096f, 0f),
    scale = scale.bounded(0.6f, 1.6f, 1f)
)
