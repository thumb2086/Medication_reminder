package com.example.medicationreminderapp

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
interface BootReceiverEntryPoint {
    fun getAppRepository(): AppRepository
}

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val pendingResult = goAsync()
        val applicationContext = context.applicationContext
        val repository = EntryPointAccessors.fromApplication(
            applicationContext,
            BootReceiverEntryPoint::class.java
        ).getAppRepository()
        val scheduler = AlarmScheduler(applicationContext)

        // Room is the current source of truth.  The previous receiver read a
        // legacy SharedPreferences JSON snapshot, so edited/new reminders were
        // lost after reboot.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                repository.getMedicationsForScheduling().forEach(scheduler::schedule)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
