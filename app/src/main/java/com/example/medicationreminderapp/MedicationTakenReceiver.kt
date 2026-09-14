package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MedicationTakenEntryPoint {
    fun getAppRepository(): AppRepository
}

class MedicationTakenReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra("notification_id", -1)
        val doseKey = intent.getIntExtra("requestCode", notificationId)
        val slotNumber = intent.getIntExtra("slotNumber", notificationId)

        if (notificationId < 0 || doseKey < 0) return

        val hiltEntryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            MedicationTakenEntryPoint::class.java
        )
        val repository = hiltEntryPoint.getAppRepository()

        // Track this dose, not the compartment.  A medication can have several
        // daily doses and an earlier missed-dose check must not be cleared by a
        // later dose from the same slot.
        val prefs = context.getSharedPreferences("medication_prefs", Context.MODE_PRIVATE)
        prefs.edit {
            putBoolean(AlarmReceiver.dosePreferenceKey(doseKey), true)
        }

        if (slotNumber >= 1) {
            repository.processMedicationTaken(slotNumber)
        }

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(notificationId)

        // Cancel only the missed-dose check for this dose.  The old code also
        // cancelled the AlarmReceiver PendingIntent, which stopped every future
        // reminder after the user acknowledged one notification.
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val missedDoseIntent = Intent(context, MissedDoseCheckReceiver::class.java)
        val missedDosePendingIntent = PendingIntent.getBroadcast(
            context,
            doseKey + AlarmReceiver.MISSED_DOSE_CHECK_REQUEST_CODE_OFFSET,
            missedDoseIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (missedDosePendingIntent != null) {
            alarmManager.cancel(missedDosePendingIntent)
            missedDosePendingIntent.cancel()
        }
    }
}
