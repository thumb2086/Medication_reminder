package com.example.medicationreminderapp

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit

class MissedDoseCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val medicationName = intent.getStringExtra("medicationName") ?: "Medication"
        val notificationId = intent.getIntExtra("notificationId", -1)
        val doseKey = intent.getIntExtra(
            "doseKey",
            intent.getIntExtra("requestCode", notificationId)
        )

        if (doseKey < 0) return

        val prefs = context.getSharedPreferences("medication_prefs", Context.MODE_PRIVATE)
        val isTaken = prefs.getBoolean(AlarmReceiver.dosePreferenceKey(doseKey), false)

        val missedNotificationKey = "missed_dose_notified_$doseKey"
        val alreadyNotified = prefs.getBoolean(missedNotificationKey, false)
        if (!isTaken && !alreadyNotified) {
            // Set the marker before dispatching SMS so a repeated broadcast
            // cannot send the same missed-dose alert twice.
            prefs.edit { putBoolean(missedNotificationKey, true) }
            val forwardingNumber = prefs.getString("forwarding_contact_number", null)
            if (!forwardingNumber.isNullOrBlank() &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.SEND_SMS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    val smsManager = context.getSystemService(SmsManager::class.java)
                    val message = "[Medication Reminder] The user may have missed their dose of $medicationName."
                    smsManager?.sendTextMessage(forwardingNumber, null, message, null, null)
                } catch (_: Exception) {
                    // Keep the receiver from crashing the process; the dose
                    // preference is still cleaned up below.
                }
            }
        }

        val activeSlot = intent.getIntExtra("slotNumber", -1)
        val activeDoseMatches = activeSlot in 1..8 &&
            prefs.getInt(AlarmReceiver.activeDoseKey(activeSlot), -1) == doseKey
        prefs.edit {
            remove(AlarmReceiver.dosePreferenceKey(doseKey))
            putBoolean(missedNotificationKey, true)
            if (activeDoseMatches) {
                remove(AlarmReceiver.activeDoseKey(activeSlot))
                remove(AlarmReceiver.activeDoseTimestampKey(activeSlot))
                remove(AlarmReceiver.activeDoseMedicationKey(activeSlot))
            }
        }
    }
}
