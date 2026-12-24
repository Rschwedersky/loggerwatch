package com.loggerwatch

import android.content.Context
import android.os.PowerManager
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import java.io.File
import java.io.FileWriter

class PassiveSleepService : PassiveListenerService() {

    private val prefs by lazy { getSharedPreferences("passive_sleep_prefs", Context.MODE_PRIVATE) }

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        if (info.userActivityState == UserActivityState.USER_ACTIVITY_UNKNOWN) return

        val stateName =
                when (info.userActivityState) {
                    UserActivityState.USER_ACTIVITY_ASLEEP -> "ASLEEP"
                    UserActivityState.USER_ACTIVITY_PASSIVE -> "PASSIVE"
                    UserActivityState.USER_ACTIVITY_EXERCISE -> "EXERCISE"
                    else -> "UNKNOWN"
                }

        prefs.edit().putString("last_sleep_state", stateName).apply()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val powerMode = if (pm.isPowerSaveMode) "ECONOMY" else "NORMAL"
        val stateMs = info.stateChangeTime.toEpochMilli()

        appendCsv(
                this,
                listOf("${info.stateChangeTime},$stateMs,$powerMode,$stateName,STATE_CHANGE,0")
        )

        if (stateName == "ASLEEP") {
            // Take first HR sample 30s after sleep onset, then every 5 min
            SleepHrReceiver.scheduleNext(this, delayMs = 30_000L)
        } else {
            SleepHrReceiver.cancel(this)
        }
    }

    companion object {
        fun appendCsv(context: Context, rows: List<String>) {
            synchronized(PassiveSleepService::class.java) {
                val file = File(context.getExternalFilesDir(null), "passive_sleep_log.csv")
                val isNew = !file.exists() || file.length() == 0L
                FileWriter(file, true).use { writer ->
                    if (isNew) {
                        writer.append(
                                "timestamp_iso,epoch_ms,power_mode,sleep_state,metric,value\n"
                        )
                    }
                    rows.forEach { writer.append("$it\n") }
                }
            }
        }
    }
}
