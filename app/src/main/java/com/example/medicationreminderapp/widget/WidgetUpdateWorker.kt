package com.example.medicationreminderapp.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.medicationreminderapp.AppRepository
import com.example.medicationreminderapp.Medication
import com.example.medicationreminderapp.R
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetRepositoryEntryPoint {
    fun getAppRepository(): AppRepository
}

class WidgetUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            // Workers are not constructed by Hilt in this project, so obtain the
            // singleton through an entry point.  The repository waits for the
            // legacy-data migration and reads Room rather than stale JSON.
            val repository = EntryPointAccessors.fromApplication(
                applicationContext,
                WidgetRepositoryEntryPoint::class.java
            ).getAppRepository()
            val medications = repository.getMedicationsForScheduling()
            val nextMedication = findNextMedication(medications)

            val appWidgetManager = AppWidgetManager.getInstance(applicationContext)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(
                ComponentName(applicationContext, MedicationWidgetProvider::class.java)
            )
            appWidgetIds.forEach { appWidgetId ->
                updateAppWidget(applicationContext, appWidgetManager, appWidgetId, nextMedication)
            }
            Result.success()
        } catch (_: Exception) {
            Result.failure()
        }
    }

    private fun findNextMedication(medications: List<Medication>): Pair<Medication, Long>? {
        val now = System.currentTimeMillis()
        var next: Pair<Medication, Long>? = null

        medications.forEach { medication ->
            if (medication.times.isEmpty()) return@forEach
            val start = startOfDay(medication.startDate)
            val end = endOfDay(medication.endDate)
            medication.times.values.forEach { timeInMillis ->
                val source = Calendar.getInstance().apply { this.timeInMillis = timeInMillis }
                val candidate = Calendar.getInstance().apply {
                    timeInMillis = now
                    set(Calendar.HOUR_OF_DAY, source.get(Calendar.HOUR_OF_DAY))
                    set(Calendar.MINUTE, source.get(Calendar.MINUTE))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (candidate.timeInMillis < start) {
                    candidate.timeInMillis = start
                    candidate.set(Calendar.HOUR_OF_DAY, source.get(Calendar.HOUR_OF_DAY))
                    candidate.set(Calendar.MINUTE, source.get(Calendar.MINUTE))
                } else if (candidate.timeInMillis <= now) {
                    candidate.add(Calendar.DAY_OF_YEAR, 1)
                }

                val currentNext = next
                if (candidate.timeInMillis <= end.timeInMillis &&
                    (currentNext == null || candidate.timeInMillis < currentNext.second)
                ) {
                    next = medication to candidate.timeInMillis
                }
            }
        }
        return next
    }

    private fun startOfDay(timestamp: Long): Long = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun endOfDay(timestamp: Long): Calendar = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }

    private fun updateAppWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        nextMedicationInfo: Pair<Medication, Long>?
    ) {
        val views = RemoteViews(context.packageName, R.layout.medication_widget)
        if (nextMedicationInfo != null) {
            val (medication, time) = nextMedicationInfo
            views.setTextViewText(R.id.widget_medication_name, medication.name)
            views.setTextViewText(
                R.id.widget_medication_time,
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(time)
            )
        } else {
            views.setTextViewText(
                R.id.widget_medication_name,
                context.getString(R.string.no_medication_reminders)
            )
            views.setTextViewText(R.id.widget_medication_time, "")
        }
        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    companion object {
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<WidgetUpdateWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "medication_widget_update",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
