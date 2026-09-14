package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MedicationTakenEntryPoint {
    fun getAppRepository(): AppRepository
}

class MedicationTakenReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra("notification_id", -1)
        val doseKey = intent.getIntExtra("requestCode", notificationId)
        val slotNumber = intent.getIntExtra("slotNumber", -1)
        val medicationId = intent.getIntExtra("medicationId", -1)

        if (notificationId < 0 || doseKey < 0) return

        val hiltEntryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            MedicationTakenEntryPoint::class.java
        )
        val repository = hiltEntryPoint.getAppRepository()

        // Pass the dose key into the repository.  It atomically performs the
        // duplicate check and inventory update under its Room mutation lock;
        // pre-marking the preference here would make the repository skip the
        // actual inventory decrement on every notification tap.
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (slotNumber in 1..8) {
                    repository.processMedicationTaken(
                        slotNumber = slotNumber,
                        doseKey = doseKey,
                        medicationId = medicationId.takeIf { it >= 0 }
                    )
                }
            } finally {
                pendingResult.finish()
            }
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
