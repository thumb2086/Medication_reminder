package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/** Re-delivers the same dose notification without creating a new dose identity. */
class SnoozeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra("notificationId", -1)
        val requestCode = intent.getIntExtra("requestCode", notificationId)
        if (notificationId < 0 || requestCode < 0) return

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(notificationId)

        val snoozeIntent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("notificationId", notificationId)
            putExtra("requestCode", requestCode)
            putExtra("slotNumber", intent.getIntExtra("slotNumber", -1))
            putExtra("medicationId", intent.getIntExtra("medicationId", -1))
            putExtra("medicationName", intent.getStringExtra("medicationName"))
            putExtra("dosage", intent.getStringExtra("dosage"))
            putExtra("endDate", intent.getLongExtra("endDate", Long.MAX_VALUE))
            putExtra("alarmHour", intent.getIntExtra("alarmHour", -1))
            putExtra("alarmMinute", intent.getIntExtra("alarmMinute", -1))
        }
        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeTime = Calendar.getInstance().apply {
            add(Calendar.MINUTE, SNOOZE_MINUTES)
        }
        setAlarmSafely(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager, snoozeTime.timeInMillis, snoozePendingIntent)
    }

    private fun setAlarmSafely(
        alarmManager: AlarmManager,
        triggerAtMillis: Long,
        pendingIntent: PendingIntent
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            // Exact alarms are optional.  Keep the snooze functional when the
            // user has not granted the exact-alarm special access.
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        }
    }

    companion object {
        private const val SNOOZE_MINUTES = 10
    }
}
