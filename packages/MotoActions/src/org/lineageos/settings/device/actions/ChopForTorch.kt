/*
 * SPDX-FileCopyrightText: 2015-2016 The CyanogenMod Project
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.device.actions

import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraManager.TorchCallback
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import org.lineageos.settings.device.MotoActionsSettings.GESTURE_CHOP_CHOP_KEY
import org.lineageos.settings.device.SensorHelper
import org.lineageos.settings.device.SensorHelper.Companion.SENSOR_TYPE_MMI_CHOP_CHOP

class ChopForTorch(
    context: Context,
    private val sharedPreferences: SharedPreferences,
    private val sensorHelper: SensorHelper,
) : UpdatedStateNotifier {

    private var torchCameraId: String? = null
    private var torchEnabled = false

    private val cameraManager =
        context.getSystemService(CameraManager::class.java).apply {
            val callback =
                object : TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId != torchCameraId) return
                        torchEnabled = enabled
                    }

                    override fun onTorchModeUnavailable(cameraId: String) {
                        if (cameraId != torchCameraId) return
                        torchEnabled = false
                    }
                }
            // Resolve the camera before registering: registration replays the current torch
            // status of every camera immediately, and that replay is dropped if the id is
            // still unknown, leaving torchEnabled stale when the torch is already on.
            torchCameraId = findTorchCameraId(this)
            registerTorchCallback(callback, null)
        }

    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val chopChopSensor: Sensor = sensorHelper.getSensor(SENSOR_TYPE_MMI_CHOP_CHOP)!!
    private val proximitySensor: Sensor = sensorHelper.getSensor(Sensor.TYPE_PROXIMITY)!!

    private var isEnabled = false
    private var proxIsCovered = false

    @Synchronized
    override fun updateState() {
        val enabled = sharedPreferences.getBoolean(GESTURE_CHOP_CHOP_KEY, true)
        if (enabled == isEnabled) {
            return
        }
        if (enabled) {
            Log.d(TAG, "Enabling")
            sensorHelper.registerListener(chopChopSensor, chopChopListener)
            sensorHelper.registerListener(proximitySensor, proximityListener)
        } else {
            Log.d(TAG, "Disabling")
            sensorHelper.unregisterListener(chopChopListener)
            sensorHelper.unregisterListener(proximityListener)
        }
        isEnabled = enabled
    }

    private val chopChopListener =
        object : SensorEventListener {
            @Synchronized
            override fun onSensorChanged(event: SensorEvent) {
                Log.d(TAG, "chop chop triggered")
                if (proxIsCovered) {
                    Log.d(TAG, "proximity sensor covered, ignoring chop-chop")
                    return
                }
                vibrator.vibrate(
                    VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE)
                )

                torchCameraId?.let { id ->
                    // Work out the target state once, up front: the torch callback fires on
                    // another thread and would race with us if we re-read torchEnabled here.
                    val enable = !torchEnabled
                    runCatching {
                        cameraManager.setTorchMode(id, enable)
                        torchEnabled = enable
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }

    private val proximityListener =
        object : SensorEventListener {
            @Synchronized
            override fun onSensorChanged(event: SensorEvent) {
                val maxRange = kotlin.math.round(proximitySensor.maximumRange * 10f) / 10f
                proxIsCovered = event.values[0] < maxRange
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }

    companion object {
        private const val TAG = "ChopForTorch"
    }
}

/**
 * Resolve the camera id to drive the torch on.
 *
 * This must return exactly the camera that SystemUI's FlashlightControllerImpl picks,
 * otherwise SystemUI discards our torch callbacks ("saved camera id was X but flashlight
 * with camera id Y called back") and the Quick Settings torch tile keeps showing a stale
 * state while the LED is really on or off.
 *
 * FlashlightControllerImpl.getCameraId() walks getCameraIdList() in order and returns the
 * first camera that is back facing and reports FLASH_INFO_AVAILABLE, so mirror that rule.
 * On devices with more than one back facing camera (main + macro/depth), picking any other
 * id silently breaks the tile.
 */
private fun findTorchCameraId(cameraManager: CameraManager): String? = runCatching {
    cameraManager.cameraIdList.firstOrNull { cameraId ->
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            characteristics.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    }
}.getOrNull()
