package com.loggerwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.IBinder
import android.os.PowerManager
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DeltaDataType
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ActiveSleepService : Service(), SensorEventListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var windowJob: Job? = null

    private var lastStepTotal: Float? = null
    private var currentStepTotal: Float? = null
    private var latestTempCelsius: Float? = null
    private var tempSensorType: Int? = null
    private val accelMagnitudes = mutableListOf<Double>()

    private val hrCallback =
            object : MeasureCallback {
                override fun onAvailabilityChanged(
                        dataType: DeltaDataType<*, *>,
                        availability: Availability
                ) {}

                override fun onDataReceived(data: DataPointContainer) {
                    val bpm = data.getData(DataType.HEART_RATE_BPM).lastOrNull()?.value ?: return
                    val ts = localIsoNow()
                    val mode = currentPowerMode()
                    PassiveSleepService.appendCsv(
                            this@ActiveSleepService,
                            listOf("$ts,${System.currentTimeMillis()},$mode,ASLEEP,HEART_RATE,$bpm")
                    )
                }
            }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (currentPowerMode() == "ECONOMY") {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "loggerwatch:ActiveSleep")
            wakeLock?.acquire(10 * 60 * 60 * 1000L)
        }

        registerSensors()
        startMotionAndTempFlushLoop()
        return START_STICKY
    }

    private fun startAsForeground() {
        val channelId = "active_sleep_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                    NotificationChannel(
                            channelId,
                            "Active Sleep Logger",
                            NotificationManager.IMPORTANCE_LOW
                    )
            )
        }
        val notification =
                Notification.Builder(this, channelId)
                        .setContentTitle("LoggerWatch")
                        .setContentText("Recording sleep sensors (HR, Motion, Temp)...")
                        .setSmallIcon(android.R.drawable.ic_menu_recent_history)
                        .setOngoing(true)
                        .build()

        startForeground(202, notification)
    }

    private fun registerSensors() {
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }

        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }

        val tempSensor =
                sm.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)
                        ?: sm.getSensorList(Sensor.TYPE_ALL).firstOrNull { s ->
                            val n = s.name.lowercase(Locale.US)
                            n.contains("temp") || n.contains("skin")
                        }

        tempSensor?.let {
            tempSensorType = it.type
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }

        val measureClient = HealthServices.getClient(this).measureClient
        measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, hrCallback)
    }

    private fun startMotionAndTempFlushLoop() {
        windowJob?.cancel()
        windowJob =
                serviceScope.launch {
                    while (isActive) {
                        delay(10_000L)

                        if (currentPowerMode() == "ECONOMY") {
                            stopSelf()
                            break
                        }

                        val ts = localIsoNow()
                        val epoch = System.currentTimeMillis()
                        val mode = currentPowerMode()
                        val rows = mutableListOf<String>()

                        val curSteps = currentStepTotal
                        if (curSteps != null) {
                            val prev = lastStepTotal
                            lastStepTotal = curSteps
                            val delta =
                                    if (prev != null && curSteps >= prev)
                                            (curSteps - prev).toDouble()
                                    else 0.0
                            rows.add("$ts,$epoch,$mode,ASLEEP,STEPS_DELTA,$delta")
                        }

                        val samples =
                                synchronized(accelMagnitudes) {
                                    val copy = accelMagnitudes.toList()
                                    accelMagnitudes.clear()
                                    copy
                                }
                        if (samples.size >= 2) {
                            val mean = samples.average()
                            val std = sqrt(samples.map { (it - mean) * (it - mean) }.average())
                            rows.add(
                                    "$ts,$epoch,$mode,ASLEEP,MOVEMENT_STD,${String.format(Locale.US, "%.4f", std)}"
                            )
                        }

                        latestTempCelsius?.let { temp ->
                            rows.add(
                                    "$ts,$epoch,$mode,ASLEEP,SKIN_TEMP,${String.format(Locale.US, "%.2f", temp)}"
                            )
                        }

                        if (rows.isNotEmpty()) {
                            PassiveSleepService.appendCsv(this@ActiveSleepService, rows)
                        }
                    }
                }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when {
            event.sensor.type == Sensor.TYPE_STEP_COUNTER -> {
                currentStepTotal = event.values[0]
            }
            event.sensor.type == Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0].toDouble()
                val y = event.values[1].toDouble()
                val z = event.values[2].toDouble()
                synchronized(accelMagnitudes) { accelMagnitudes.add(sqrt(x * x + y * y + z * z)) }
            }
            tempSensorType != null && event.sensor.type == tempSensorType -> {
                if (event.values.isNotEmpty()) {
                    latestTempCelsius = event.values[0]
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun currentPowerMode(): String {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (pm.isPowerSaveMode) "ECONOMY" else "NORMAL"
    }

    private fun localIsoNow(): String {
        return ZonedDateTime.ofInstant(Instant.now(), ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.MILLIS)
                .toOffsetDateTime()
                .toString()
    }

    override fun onDestroy() {
        windowJob?.cancel()
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sm.unregisterListener(this)

        serviceScope.launch {
            try {
                HealthServices.getClient(this@ActiveSleepService)
                        .measureClient
                        .unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, hrCallback)
                        .await()
            } catch (_: Exception) {}
            serviceScope.cancel()
        }

        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
