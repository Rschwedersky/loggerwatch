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
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val mode = if (pm.isPowerSaveMode) "ECONOMY" else "NORMAL"
            val rows = mutableListOf<String>()

            var totalSteps: Float? = null
            var validBpm: Float? = null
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
                                Sensor.TYPE_HEART_RATE -> {
                                    val bpm = event.values.firstOrNull() ?: 0f
                                    // Ignore initial 0.0 / low-accuracy warm-up values until PPG
                                    // locks
                                    if (bpm > 30f &&
                                                    event.accuracy >=
                                                            SensorManager.SENSOR_STATUS_ACCURACY_LOW
                                    ) {
                                        validBpm = bpm
                                    }
                                }
                            }
                        }
                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                    }

            try {
                sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
                    sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL)
                }
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                    sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL)
                }
                sm.getDefaultSensor(Sensor.TYPE_HEART_RATE)?.let {
                    sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL)
                }

                // Wait at least 2s for accel/steps, and up to 18s for TYPE_HEART_RATE to lock
                val deadline = System.currentTimeMillis() + 18_000L
                delay(2_000L)
                while (validBpm == null && System.currentTimeMillis() < deadline) {
                    delay(500L)
                }
            } finally {
                sm.unregisterListener(listener)

                val now = Instant.now()
                val localIso =
                        ZonedDateTime.ofInstant(now, ZoneId.systemDefault())
                                .truncatedTo(ChronoUnit.MILLIS)
                                .toOffsetDateTime()
                                .toString()
                val epoch = now.toEpochMilli()

                totalSteps?.let { current ->
                    val prev = prefs.getFloat("last_step_counter", -1f)
                    prefs.edit().putFloat("last_step_counter", current).apply()
                    val delta =
                            if (prev >= 0f && current >= prev) (current - prev).toDouble() else 0.0
                    rows.add("$localIso,$epoch,$mode,ASLEEP,STEPS_DELTA,$delta")
                }

                if (accelMagnitudes.size >= 2) {
                    val mean = accelMagnitudes.average()
                    val std = sqrt(accelMagnitudes.map { (it - mean) * (it - mean) }.average())
                    rows.add(
                            "$localIso,$epoch,$mode,ASLEEP,MOVEMENT_STD,${String.format(Locale.US, "%.4f", std)}"
                    )
                }

                validBpm?.let { bpm -> rows.add("$localIso,$epoch,$mode,ASLEEP,HEART_RATE,$bpm") }

                if (rows.isNotEmpty()) {
                    PassiveSleepService.appendCsv(context, rows)
                }
                if (wakeLock.isHeld) wakeLock.release()
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val INTERVAL_MS = 5 * 60 * 1000L

        fun scheduleNext(context: Context, delayMs: Long = INTERVAL_MS) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + delayMs,
                    pendingIntent(context)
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
