package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import java.util.Calendar

class AlarmReceiver : BroadcastReceiver() {
    companion object {
        const val MISSED_DOSE_CHECK_REQUEST_CODE_OFFSET = 1_000_000
        private const val PREFS_NAME = "medication_prefs"

        fun dosePreferenceKey(doseKey: Int): String = "medication_taken_$doseKey"
        fun activeDoseKey(slotNumber: Int): String = "active_dose_slot_$slotNumber"
        fun activeDoseTimestampKey(slotNumber: Int): String = "active_dose_time_$slotNumber"
        fun activeDoseMedicationKey(slotNumber: Int): String = "active_dose_medication_$slotNumber"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val medicationName = intent.getStringExtra("medicationName") ?: "藥物"
        val dosage = intent.getStringExtra("dosage") ?: ""
        val requestCode = intent.getIntExtra("requestCode", -1)
        val notificationId = intent.getIntExtra("notificationId", requestCode)
        val slotNumber = intent.getIntExtra("slotNumber", -1)
        val medicationId = intent.getIntExtra("medicationId", -1)
        val endDate = intent.getLongExtra("endDate", Long.MAX_VALUE)

        if (requestCode < 0 || notificationId < 0) return
        if (endDate != Long.MAX_VALUE && System.currentTimeMillis() > endOfDay(endDate).timeInMillis) {
            return
        }

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val takenIntent = Intent(context, MedicationTakenReceiver::class.java).apply {
            putExtra("notification_id", notificationId)
            putExtra("requestCode", requestCode)
            putExtra("slotNumber", slotNumber)
            putExtra("medicationId", medicationId)
        }
        val takenPendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            takenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val snoozeIntent = Intent(context, SnoozeReceiver::class.java).apply {
            putExtra("notificationId", notificationId)
            putExtra("requestCode", requestCode)
            putExtra("slotNumber", slotNumber)
            putExtra("medicationId", medicationId)
            putExtra("medicationName", medicationName)
            putExtra("dosage", dosage)
            putExtra("endDate", endDate)
            putExtra("alarmHour", intent.getIntExtra("alarmHour", -1))
            putExtra("alarmMinute", intent.getIntExtra("alarmMinute", -1))
        }
        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, MainActivity.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("該吃藥了！")
            .setContentText("請服用 $medicationName, 劑量 $dosage")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .addAction(R.drawable.ic_launcher_foreground, "我已服用", takenPendingIntent)
            .addAction(R.drawable.ic_launcher_foreground, context.getString(R.string.snooze_10_minutes), snoozePendingIntent)
            .build()

        notificationManager.notify(notificationId, notification)

        scheduleMissedDoseCheck(
            context = context,
            doseKey = requestCode,
            notificationId = notificationId,
            medicationName = medicationName,
            slotNumber = slotNumber,
            medicationId = medicationId
        )
        scheduleNextAlarm(context, intent, requestCode, endDate)
    }

    private fun scheduleMissedDoseCheck(
        context: Context,
        doseKey: Int,
        notificationId: Int,
        medicationName: String,
        slotNumber: Int,
        medicationId: Int
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val missedDoseIntent = Intent(context, MissedDoseCheckReceiver::class.java).apply {
            putExtra("doseKey", doseKey)
            putExtra("requestCode", doseKey)
            putExtra("notificationId", notificationId)
            putExtra("medicationName", medicationName)
            putExtra("slotNumber", slotNumber)
        }
        val missedDosePendingIntent = PendingIntent.getBroadcast(
            context,
            doseKey + MISSED_DOSE_CHECK_REQUEST_CODE_OFFSET,
            missedDoseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val checkTime = Calendar.getInstance().apply { add(Calendar.MINUTE, 30) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            // The request code is reused on the next day; clear the previous
            // processing marker before opening a new dose window.
            remove("processed_dose_$doseKey")
            remove("missed_dose_notified_$doseKey")
            putBoolean(dosePreferenceKey(doseKey), false)
            if (slotNumber in 1..8) {
                putInt(activeDoseKey(slotNumber), doseKey)
                putLong(activeDoseTimestampKey(slotNumber), System.currentTimeMillis())
                putInt(activeDoseMedicationKey(slotNumber), medicationId)
            }
        }
        setAlarmSafely(alarmManager, checkTime.timeInMillis, missedDosePendingIntent)
    }

    private fun scheduleNextAlarm(
        context: Context,
        originalIntent: Intent,
        requestCode: Int,
        endDate: Long
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val alarmHour = originalIntent.getIntExtra("alarmHour", -1)
        val alarmMinute = originalIntent.getIntExtra("alarmMinute", -1)
        val nextAlarmTime = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            if (alarmHour in 0..23) set(Calendar.HOUR_OF_DAY, alarmHour)
            if (alarmMinute in 0..59) set(Calendar.MINUTE, alarmMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        // Do not keep rescheduling a medication after its configured end date.
        if (endDate != Long.MAX_VALUE && nextAlarmTime.timeInMillis > endOfDay(endDate).timeInMillis) {
            return
        }

        val nextIntent = Intent(context, AlarmReceiver::class.java).apply {
            originalIntent.extras?.let { putExtras(it) }
        }
        val nextPendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            nextIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        setAlarmSafely(alarmManager, nextAlarmTime.timeInMillis, nextPendingIntent)
    }

    private fun setAlarmSafely(
        alarmManager: AlarmManager,
        timeInMillis: Long,
        pendingIntent: PendingIntent
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                alarmManager.canScheduleExactAlarms()
            ) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    timeInMillis,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    timeInMillis,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                timeInMillis,
                pendingIntent
            )
        }
    }

    private fun endOfDay(dateMillis: Long): Calendar = Calendar.getInstance().apply {
        timeInMillis = dateMillis
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }
}
