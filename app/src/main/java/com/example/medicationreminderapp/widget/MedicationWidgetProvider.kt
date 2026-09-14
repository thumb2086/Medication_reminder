package com.example.medicationreminderapp.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent

class MedicationWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        WidgetUpdateWorker.enqueue(context)
    }

    companion object {
        /** Refresh all installed instances after Room data changes. */
        fun requestUpdate(context: Context) {
            val updateIntent = Intent(context, MedicationWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                component = ComponentName(context, MedicationWidgetProvider::class.java)
            }
            context.sendBroadcast(updateIntent)
        }
    }
}
