package com.gba.nativeemu.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.math.PI

/** Optional Android adapters. No sensor is required to open a normal cartridge. */
class CartridgeSensors(context: Context) : SensorEventListener, AutoCloseable {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val window = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    private var x = 0
    private var y = 0
    private var gyro = 0
    private var solar = 0
    private var rumbling = false

    fun start(motion: Boolean, solarLevel: Int) {
        close()
        solar = solarLevel
        GbaBridge.nativeSensors(0, 0, 0, solar)
        if (motion) {
            listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE).forEach { type ->
                manager.getDefaultSensor(type)?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val ax = event.values[0]; val ay = event.values[1]
            val (screenX, screenY) = when (window.defaultDisplay.rotation) {
                android.view.Surface.ROTATION_90 -> ay to -ax
                android.view.Surface.ROTATION_180 -> -ax to -ay
                android.view.Surface.ROTATION_270 -> -ay to ax
                else -> ax to ay
            }
            x = (-screenX * 33554432.0).coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt()
            y = (-screenY * 33554432.0).coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt()
        } else if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            // SDL's reference implementation scales turns per sample by sensitivity.
            gyro = (event.values[2] / (2 * PI) / 60 * 2.2e9)
                .coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt()
        }
        GbaBridge.nativeSensors(x, y, gyro, solar)
    }

    fun rumble(enabled: Boolean) {
        if (enabled && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createOneShot(90, VibrationEffect.DEFAULT_AMPLITUDE))
            rumbling = true
        } else if (rumbling) { vibrator.cancel(); rumbling = false }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun close() {
        manager.unregisterListener(this)
        rumble(false)
        x = 0; y = 0; gyro = 0
        GbaBridge.nativeSensors(0, 0, 0, solar)
    }
}
