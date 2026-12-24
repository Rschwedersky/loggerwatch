package com.loggerwatch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DeltaDataType
import java.time.Instant
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

class SleepHrReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("passive_sleep_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("last_sleep_state", "UNKNOWN") != "ASLEEP") return

        scheduleNext(context)

        val pendingResult = goAsync()
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "loggerwatch:SleepHrWake")
        wakeLock.acquire(25_000L)

        CoroutineScope(Dispatchers.IO).launch {
            val mode = if (pm.isPowerSaveMode) "ECONOMY" else "NORMAL"
            val rows = mutableListOf<String>()

            // 1. Read hardware step counter delta + brief wrist movement check
            val sensorMetrics = readHardwareSensors(context, prefs)
            val now = Instant.now()
            sensorMetrics.forEach { (metric, value) ->
                rows.add("$now,${now.toEpochMilli()},$mode,ASLEEP,$metric,$value")
            }

            // 2. Measure Heart Rate via Health Services MeasureClient
            val measureClient = HealthServices.getClient(context).measureClient
            var hrCaptured = false

            val callback =
                    object : MeasureCallback {
                        override fun onAvailabilityChanged(
                                dataType: DeltaDataType<*, *>,
                                availability: Availability
                        ) {}

                        override fun onDataReceived(data: DataPointContainer) {
                            if (hrCaptured) return
                            val bpm =
                                    data.getData(DataType.HEART_RATE_BPM).lastOrNull()?.value
                                            ?: return
                            hrCaptured = true

                            val hrTime = Instant.now()
                            rows.add(
                                    "$hrTime,${hrTime.toEpochMilli()},$mode,ASLEEP,HEART_RATE,$bpm"
                            )
                        }
                    }

            try {
                measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, callback)
                val deadline = System.currentTimeMillis() + 20_000L
                while (!hrCaptured && System.currentTimeMillis() < deadline) {
                    delay(500L)
                }
            } catch (_: Exception) {} finally {
                try {
                    measureClient
                            .unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, callback)
                            .await()
                } catch (_: Exception) {}

                if (rows.isNotEmpty()) {
                    PassiveSleepService.appendCsv(context, rows)
                }
                if (wakeLock.isHeld) wakeLock.release()
                pendingResult.finish()
            }
        }
    }

    private suspend fun readHardwareSensors(
            context: Context,
            prefs: android.content.SharedPreferences
    ): List<Pair<String, Double>> {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val results = mutableListOf<Pair<String, Double>>()

        var totalSteps: Float? = null
        val accelMagnitudes = mutableListOf<Double>()

        val listener =
                object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        when (event.sensor.type) {
                            Sensor.TYPE_STEP_COUNTER -> {
                                if (totalSteps == null) totalSteps = event.values[0]
                            }
                            Sensor.TYPE_ACCELEROMETER -> {
                                val x = event.values[0].toDouble()
                                val y = event.values[1].toDouble()
                                val z = event.values[2].toDouble()
                                accelMagnitudes.add(sqrt(x * x + y * y + z * z))
                            }
                        }
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                }

        val stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        val accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (stepSensor != null)
                sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
        if (accelSensor != null)
                sm.registerListener(listener, accelSensor, SensorManager.SENSOR_DELAY_NORMAL)

        // Sample for 2 seconds to capture step counter event & wrist micro-movements
        delay(2_000L)
        sm.unregisterListener(listener)

        totalSteps?.let { current ->
            val prev = prefs.getFloat("last_step_counter", -1f)
            prefs.edit().putFloat("last_step_counter", current).apply()
            val delta = if (prev >= 0f && current >= prev) (current - prev).toDouble() else 0.0
            results.add("STEPS_DELTA" to delta)
        }

        if (accelMagnitudes.size >= 2) {
            val mean = accelMagnitudes.average()
            val stdDev = sqrt(accelMagnitudes.map { (it - mean) * (it - mean) }.average())
            results.add(
                    "MOVEMENT_STD" to String.format(java.util.Locale.US, "%.4f", stdDev).toDouble()
            )
        }

        return results
    }

    companion object {
        private const val INTERVAL_MS = 5 * 60 * 1000L // 5 minutes

        fun scheduleNext(context: Context, delayMs: Long = INTERVAL_MS) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pendingIntent(context)
            am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + delayMs,
                    pi
            )
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingIntent(context))
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, SleepHrReceiver::class.java)
            return PendingIntent.getBroadcast(
                    context,
                    101,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
