package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.util.Calendar

/**
 * Schedules one independent alarm per medication time.
 *
 * The old implementation only used the selected time's original date, ignored
 * the medication date range, skipped alarms when exact-alarm permission was not
 * granted, and allowed request-code overflow for randomly generated IDs.
 */
class AlarmScheduler(private val context: Context) {

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun schedule(medication: Medication) {
        medication.times.toSortedMap().values.forEachIndexed { index, timeInMillis ->
            val requestCode = requestCodeFor(medication.id, index)
            val alarmTime = nextOccurrence(medication, timeInMillis)
            if (alarmTime == null) {
                cancelRequest(requestCode)
                return@forEachIndexed
            }

            val sourceCalendar = Calendar.getInstance().apply {
                this.timeInMillis = timeInMillis
            }
            val intent = Intent(context, AlarmReceiver::class.java).apply {
                // requestCode is also the unique dose/notification identity.  A
                // slot number is not unique when a medication has several doses.
                putExtra("notificationId", requestCode)
                putExtra("requestCode", requestCode)
                putExtra("medicationId", medication.id)
                putExtra("slotNumber", medication.slotNumber)
                putExtra("medicationName", medication.name)
                putExtra("dosage", medication.dosage)
                putExtra("endDate", medication.endDate)
                putExtra("alarmHour", sourceCalendar.get(Calendar.HOUR_OF_DAY))
                putExtra("alarmMinute", sourceCalendar.get(Calendar.MINUTE))
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            setAlarmSafely(alarmTime.timeInMillis, pendingIntent)
        }
    }

    fun cancel(medication: Medication) {
        medication.times.toSortedMap().keys.forEachIndexed { index, _ ->
            cancelRequest(requestCodeFor(medication.id, index))
        }
    }

    private fun cancelRequest(requestCode: Int) {
        val intent = Intent(context, AlarmReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }

        val missedDosePendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode + AlarmReceiver.MISSED_DOSE_CHECK_REQUEST_CODE_OFFSET,
            Intent(context, MissedDoseCheckReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (missedDosePendingIntent != null) {
            alarmManager.cancel(missedDosePendingIntent)
            missedDosePendingIntent.cancel()
        }
        context.getSharedPreferences("medication_prefs", Context.MODE_PRIVATE)
            .edit()
            .remove(AlarmReceiver.dosePreferenceKey(requestCode))
            .apply()
    }

    private fun setAlarmSafely(triggerAtMillis: Long, pendingIntent: PendingIntent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                alarmManager.canScheduleExactAlarms()
            ) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } else {
                // A missing exact-alarm permission must degrade to an inexact
                // reminder, not silently disable the user's medication alarms.
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        } catch (securityException: SecurityException) {
            Log.e(TAG, "Exact alarm unavailable; using inexact alarm", securityException)
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        }
    }

    /** Return the next occurrence inside the medication's start/end dates. */
    private fun nextOccurrence(medication: Medication, sourceTimeMillis: Long): Calendar? {
        val source = Calendar.getInstance().apply { timeInMillis = sourceTimeMillis }
        val now = System.currentTimeMillis()
        val start = Calendar.getInstance().apply {
            timeInMillis = medication.startDate
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = endOfDay(medication.endDate)

        val candidate = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, source.get(Calendar.HOUR_OF_DAY))
            set(Calendar.MINUTE, source.get(Calendar.MINUTE))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        if (candidate.before(start)) {
            candidate.timeInMillis = start.timeInMillis
            candidate.set(Calendar.HOUR_OF_DAY, source.get(Calendar.HOUR_OF_DAY))
            candidate.set(Calendar.MINUTE, source.get(Calendar.MINUTE))
        } else if (!candidate.after(Calendar.getInstance())) {
            candidate.add(Calendar.DAY_OF_YEAR, 1)
        }

        return if (candidate.timeInMillis <= end.timeInMillis) candidate else null
    }

    private fun endOfDay(dateMillis: Long): Calendar = Calendar.getInstance().apply {
        timeInMillis = dateMillis
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }

    private fun requestCodeFor(medicationId: Int, index: Int): Int {
        // Medication IDs currently come from Random.nextInt().  Bound the ID
        // before multiplying so a negative/extreme ID cannot overflow into -1
        // or collide with the receiver's sentinel values.
        val boundedId = Math.floorMod(medicationId, REQUEST_CODE_ID_MODULUS)
        return boundedId * REQUEST_CODE_STRIDE + index + 1
    }

    companion object {
        private const val TAG = "AlarmScheduler"
        private const val REQUEST_CODE_ID_MODULUS = 10_000_000
        private const val REQUEST_CODE_STRIDE = 100
    }
}
