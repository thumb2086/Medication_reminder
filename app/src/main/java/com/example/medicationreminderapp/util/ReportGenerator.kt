package com.example.medicationreminderapp.util

import com.example.medicationreminderapp.ComplianceDataPoint
import com.example.medicationreminderapp.Timeframe
import java.util.Locale

class ReportGenerator {

    /** Build a standards-compatible CSV that can be shared or opened in a spreadsheet. */
    fun generateCsv(timeframe: Timeframe, data: List<ComplianceDataPoint>): String {
        return buildString {
            // BOM helps spreadsheet applications detect UTF-8 labels correctly.
            append('\uFEFF')
            append("Timeframe,Period,Compliance Rate (%)\n")
            data.forEach { point ->
                append(csvField(timeframe.name))
                append(',')
                append(csvField(point.label))
                append(',')
                append(String.format(Locale.US, "%.2f", point.complianceRate.coerceIn(0f, 100f)))
                append('\n')
            }
        }
    }

    private fun csvField(value: String): String {
        return if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }
}
