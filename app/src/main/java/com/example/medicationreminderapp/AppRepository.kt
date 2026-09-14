package com.example.medicationreminderapp

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import com.example.medicationreminderapp.data.database.MedicationDao
import com.example.medicationreminderapp.data.database.MedicationEntity
import com.example.medicationreminderapp.data.database.TakenRecordDao
import com.example.medicationreminderapp.data.database.TakenRecordEntity
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.*
import javax.inject.Inject
import javax.inject.Singleton

data class MedicationTakenRecord(val timestamp: Long)

data class ComplianceDataPoint(val label: String, val complianceRate: Float)

@Singleton
class AppRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val medicationDao: MedicationDao,
    private val takenRecordDao: TakenRecordDao
) {

    // Data StateFlows
    private val _medicationList = MutableStateFlow<List<Medication>>(emptyList())
    val medicationList: StateFlow<List<Medication>> = _medicationList.asStateFlow()

    private val _dailyStatusMap = MutableStateFlow<Map<String, Int>>(emptyMap())
    val dailyStatusMap: StateFlow<Map<String, Int>> = _dailyStatusMap.asStateFlow()

    /** All taken records are kept in Room, not only records for the last slot used. */
    private val _takenRecords = MutableStateFlow<List<TakenRecordEntity>>(emptyList())

    private val _complianceRate = MutableStateFlow(0f)
    val complianceRate: StateFlow<Float> = _complianceRate.asStateFlow()

    // Sensor Data
    private val _historicSensorData = MutableStateFlow<List<SensorDataPoint>>(emptyList())
    val historicSensorData: StateFlow<List<SensorDataPoint>> = _historicSensorData.asStateFlow()

    private val _isEngineeringMode = MutableStateFlow(false)
    val isEngineeringMode: StateFlow<Boolean> = _isEngineeringMode.asStateFlow()

    private val historicDataBuffer = mutableListOf<SensorDataPoint>()

    private val sharedPreferences: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val medicationMutationMutex = Mutex()
    private val migrationReady = CompletableDeferred<Unit>()
    private val doseDeduplicationWindowMs = 2 * 60 * 1000L
    private val activeDoseWindowMs = 30 * 60 * 1000L
    private val lastProcessedSlotPrefix = "last_processed_slot_"
    private val processedDosePrefix = "processed_dose_"
    private val maxRealtimeSensorPoints = 720
    private val maxHistoricSensorPoints = 4_800

    init {
        scope.launch {
            try {
                checkAndMigrateData()
            } finally {
                migrationReady.complete(Unit)
            }
        }

        // Now, the repository's data streams are powered by Room's Flows.
        medicationDao.getAllMedications().onEach { entities ->
            _medicationList.value = entities.map { it.toDomainModel() }
            updateDailyStatusMap()
        }.launchIn(scope)

        // Keep the complete history live.  Loading only the last medication's
        // records made the calendar, report, and compliance rate change whenever
        // a different slot was acknowledged.
        takenRecordDao.getAllRecords().onEach { records ->
            _takenRecords.value = records
            updateDailyStatusMap()
        }.launchIn(scope)
    }

    suspend fun getComplianceDataForTimeframe(timeframe: Timeframe): List<ComplianceDataPoint> {
        migrationReady.await()
        val allMedications = medicationDao.getAllMedications().first().map { it.toDomainModel() }

        suspend fun buildPoint(dayStarts: List<Long>, label: String): ComplianceDataPoint {
            if (dayStarts.isEmpty()) return ComplianceDataPoint(label, 0f)

            val periodStart = dayStarts.first()
            val periodEnd = endOfDay(dayStarts.last())
            val records = takenRecordDao.getRecordsBetween(periodStart, periodEnd)
            val expected = dayStarts.sumOf { day -> expectedDosesForDay(allMedications, day) }
            val taken = dayStarts.sumOf { day ->
                takenDosesForDay(records, allMedications, day)
            }
            val rate = if (expected == 0) {
                0f
            } else {
                // A duplicate callback must not produce a rate above 100%.
                (taken.toFloat() / expected.toFloat()).coerceIn(0f, 1f) * 100f
            }
            return ComplianceDataPoint(label, rate)
        }

        val today = startOfDay(System.currentTimeMillis())
        val results = mutableListOf<ComplianceDataPoint>()

        when (timeframe) {
            Timeframe.WEEKLY -> {
                for (i in 6 downTo 0) {
                    val day = Calendar.getInstance().apply {
                        timeInMillis = today
                        add(Calendar.DAY_OF_YEAR, -i)
                    }.timeInMillis
                    val dayStart = startOfDay(day)
                    val label = SimpleDateFormat("EEE", Locale.getDefault()).format(Date(dayStart))
                    results += buildPoint(listOf(dayStart), label)
                }
            }

            Timeframe.MONTHLY -> {
                for (i in 3 downTo 0) {
                    val weekStart = Calendar.getInstance().apply {
                        timeInMillis = today
                        add(Calendar.WEEK_OF_YEAR, -i)
                        set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY)
                    }
                    val dayStarts = dayStartsBetween(
                        startOfDay(weekStart.timeInMillis),
                        startOfDay(weekStart.timeInMillis).let { start ->
                            Calendar.getInstance().apply {
                                timeInMillis = start
                                add(Calendar.DAY_OF_YEAR, 6)
                            }.timeInMillis
                        }
                    )
                    results += buildPoint(dayStarts, "Week ${4 - i}")
                }
            }

            Timeframe.QUARTERLY -> {
                for (i in 2 downTo 0) {
                    val monthStart = Calendar.getInstance().apply {
                        timeInMillis = today
                        add(Calendar.MONTH, -i)
                        set(Calendar.DAY_OF_MONTH, 1)
                    }
                    val monthEnd = Calendar.getInstance().apply {
                        timeInMillis = monthStart.timeInMillis
                        add(Calendar.MONTH, 1)
                        add(Calendar.DAY_OF_YEAR, -1)
                    }
                    val monthStartMillis = startOfDay(monthStart.timeInMillis)
                    val dayStarts = dayStartsBetween(monthStartMillis, startOfDay(monthEnd.timeInMillis))
                    val label = SimpleDateFormat("MMM", Locale.getDefault()).format(Date(monthStartMillis))
                    results += buildPoint(dayStarts, label)
                }
            }
        }

        return results
    }

    private fun startOfDay(timestamp: Long): Long = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun endOfDay(timestamp: Long): Long = Calendar.getInstance().apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }.timeInMillis

    private fun dayStartsBetween(startTimestamp: Long, endTimestamp: Long): List<Long> {
        val day = Calendar.getInstance().apply { timeInMillis = startOfDay(startTimestamp) }
        val lastDay = startOfDay(endTimestamp)
        val days = mutableListOf<Long>()
        while (day.timeInMillis <= lastDay) {
            days += day.timeInMillis
            day.add(Calendar.DAY_OF_YEAR, 1)
        }
        return days
    }

    private fun medicationAppliesOnDay(medication: Medication, dayStart: Long): Boolean {
        val normalizedDay = startOfDay(dayStart)
        return normalizedDay >= startOfDay(medication.startDate) &&
            normalizedDay <= startOfDay(medication.endDate)
    }

    private fun expectedDosesForDay(medications: List<Medication>, dayStart: Long): Int =
        medications.filter { medicationAppliesOnDay(it, dayStart) }.sumOf { it.times.size }

    private fun takenDosesForDay(
        records: List<TakenRecordEntity>,
        medications: List<Medication>,
        dayStart: Long
    ): Int {
        val dayEnd = endOfDay(dayStart)
        return records.count { record ->
            record.takenTimestamp in dayStart..dayEnd &&
                medications.any { medication ->
                    medication.id == record.medicationId && medicationAppliesOnDay(medication, dayStart)
                }
        }
    }

    private fun MedicationEntity.toDomainModel(): Medication {
        val type = object : TypeToken<Map<Int, Long>>() {}.type
        val timesMap: Map<Int, Long> = try {
            gson.fromJson(this.times, type) ?: emptyMap()
        } catch (exception: Exception) {
            Log.e("AppRepository", "Invalid medication time data for id=$id", exception)
            emptyMap()
        }
        return Medication(
            id = this.id,
            name = this.name,
            dosage = this.dosage,
            startDate = this.startDate,
            endDate = this.endDate,
            times = timesMap,
            slotNumber = this.slotNumber,
            totalPills = this.totalPills,
            remainingPills = this.remainingPills,
            reminderThreshold = this.reminderThreshold,
            minTemp = this.minTemp,
            maxTemp = this.maxTemp,
            minHumidity = this.minHumidity,
            maxHumidity = this.maxHumidity,
            color = this.color
        )
    }

    private fun Medication.toEntity(): MedicationEntity {
        return MedicationEntity(
            id = this.id,
            name = this.name,
            dosage = this.dosage,
            startDate = this.startDate,
            endDate = this.endDate,
            times = gson.toJson(this.times),
            slotNumber = this.slotNumber,
            totalPills = this.totalPills,
            remainingPills = this.remainingPills,
            reminderThreshold = this.reminderThreshold,
            minTemp = this.minTemp,
            maxTemp = this.maxTemp,
            minHumidity = this.minHumidity,
            maxHumidity = this.maxHumidity,
            color = this.color
        )
    }


    // --- Medication Management ---

    /** Read the Room source of truth for boot-time alarm restoration. */
    suspend fun getMedicationsForScheduling(): List<Medication> {
        migrationReady.await()
        return medicationDao.getAllMedications().first().map { it.toDomainModel() }
    }

    /** Persist first, then let the caller schedule the IDs Room actually assigned. */
    suspend fun addMedications(newMedications: List<Medication>): List<Medication> {
        migrationReady.await()
        return medicationMutationMutex.withLock {
            val saved = newMedications.map { medication ->
                val entity = medication.toEntity().let {
                    // New medications must use Room's auto-generated primary key.
                    // Reusing a random UI ID made request-code collisions possible.
                    if (medication.id <= 0) it.copy(id = 0) else it
                }
                val insertedId = medicationDao.insertMedication(entity).toInt()
                medication.copy(id = if (insertedId > 0) insertedId else entity.id)
            }
            requestWidgetUpdate()
            saved
        }
    }

    /** Preserve pills already consumed when an existing reminder is edited. */
    suspend fun updateMedication(updatedMed: Medication): Medication {
        migrationReady.await()
        return medicationMutationMutex.withLock {
            val existing = medicationDao.getMedicationById(updatedMed.id)
                ?: throw IllegalStateException("Medication ${updatedMed.id} no longer exists")
            val consumedPills = (existing.totalPills - existing.remainingPills).coerceAtLeast(0)
            val totalPills = updatedMed.totalPills.coerceAtLeast(0)
            val adjustedRemaining = (totalPills - consumedPills)
                .coerceIn(0, totalPills)
            val saved = updatedMed.copy(
                totalPills = totalPills,
                remainingPills = adjustedRemaining
            )
            medicationDao.updateMedication(saved.toEntity())
            requestWidgetUpdate()
            saved
        }
    }

    suspend fun deleteMedication(medToDelete: Medication) {
        migrationReady.await()
        medicationMutationMutex.withLock {
            medicationDao.deleteMedicationById(medToDelete.id)
            requestWidgetUpdate()
        }
    }

    /**
     * Process both physical-box and notification acknowledgements through one
     * serialized path.  The short per-slot window prevents the same dose being
     * decremented once for each source when both callbacks arrive together.
     */
    suspend fun processMedicationTaken(
        slotNumber: Int,
        doseKey: Int? = null,
        medicationId: Int? = null
    ) {
        if (slotNumber !in 1..8) return
        migrationReady.await()
        medicationMutationMutex.withLock {
            val now = System.currentTimeMillis()
            val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val activeDoseKey = AlarmReceiver.activeDoseKey(slotNumber)
            val activeDoseAtKey = AlarmReceiver.activeDoseTimestampKey(slotNumber)
            val activeDoseMedicationKey = AlarmReceiver.activeDoseMedicationKey(slotNumber)
            val activeDose = if (doseKey == null) {
                val candidate = preferences.getInt(activeDoseKey, -1)
                val startedAt = preferences.getLong(activeDoseAtKey, 0L)
                candidate.takeIf {
                    candidate >= 0 && now >= startedAt && now - startedAt <= activeDoseWindowMs
                }
            } else {
                doseKey
            }
            val activeDoseIsCurrent = activeDose != null &&
                preferences.getInt(activeDoseKey, -1) == activeDose
            val processedDoseKey = activeDose?.let { "$processedDosePrefix$it" }
            if (processedDoseKey != null && preferences.getBoolean(processedDoseKey, false)) {
                return@withLock
            }

            // A physical button report without a currently active Android
            // notification has no dose identity, so retain a short slot-level
            // guard for duplicate BLE reports. Identified notification doses use
            // their own key and are not blocked by another dose in the same slot.
            if (activeDose == null) {
                val lastProcessedKey = "$lastProcessedSlotPrefix$slotNumber"
                val lastProcessed = preferences.getLong(lastProcessedKey, 0L)
                if (lastProcessed > 0L && now - lastProcessed < doseDeduplicationWindowMs) {
                    return@withLock
                }
            }

            val medicationEntity = medicationDao.getMedicationBySlotNumber(slotNumber)
                ?: return@withLock
            val expectedMedicationId = medicationId
                ?: activeDose?.let {
                    preferences.getInt(activeDoseMedicationKey, -1).takeIf { id -> id >= 0 }
                }
            if (expectedMedicationId != null && medicationEntity.id != expectedMedicationId) {
                return@withLock
            }
            if (medicationEntity.remainingPills <= 0) return@withLock

            val updatedEntity = medicationEntity.copy(
                remainingPills = medicationEntity.remainingPills - 1
            )
            medicationDao.updateMedication(updatedEntity)
            takenRecordDao.insertTakenRecord(
                TakenRecordEntity(
                    medicationId = medicationEntity.id,
                    takenTimestamp = now
                )
            )

            preferences.edit {
                putLong("$lastProcessedSlotPrefix$slotNumber", now)
                if (processedDoseKey != null) putBoolean(processedDoseKey, true)
                if (activeDoseIsCurrent) {
                    remove(activeDoseKey)
                    remove(activeDoseAtKey)
                    remove(activeDoseMedicationKey)
                }
            }

            activeDose?.let { processedKey ->
                clearDoseNotification(processedKey)
            }

            val updatedMedication = updatedEntity.toDomainModel()
            if (updatedMedication.remainingPills <= updatedMedication.reminderThreshold) {
                sendLowStockNotification(updatedMedication)
            }
            requestWidgetUpdate()
        }
    }

    private fun clearDoseNotification(doseKey: Int) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(doseKey)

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

    private fun requestWidgetUpdate() {
        try {
            com.example.medicationreminderapp.widget.MedicationWidgetProvider.requestUpdate(context)
        } catch (exception: Exception) {
            Log.w("AppRepository", "Unable to request widget refresh", exception)
        }
    }

    private fun sendLowStockNotification(medication: Medication) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "low_stock_channel"

        val channel = NotificationChannel(channelId, "Low Stock Warnings", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Notifications for when medication stock is running low"
            enableVibration(true)
            val audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), audioAttributes)
        }
        notificationManager.createNotificationChannel(channel)

        val title = context.getString(R.string.low_stock_warning_title)
        val message = context.getString(R.string.low_stock_warning_message, medication.name, medication.remainingPills)

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        notificationManager.notify(medication.id, notification)
    }
    
    private fun updateDailyStatusMap() {
        val medications = _medicationList.value
        val records = _takenRecords.value
        if (medications.isEmpty()) {
            _dailyStatusMap.value = emptyMap()
            updateComplianceRate()
            return
        }

        val firstDay = startOfDay(medications.minOf { it.startDate })
        val lastDay = startOfDay(medications.maxOf { it.endDate })
        val today = startOfDay(System.currentTimeMillis())
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val statusMap = mutableMapOf<String, Int>()

        dayStartsBetween(firstDay, lastDay).forEach { dayStart ->
            val expected = expectedDosesForDay(medications, dayStart)
            val taken = takenDosesForDay(records, medications, dayStart)
            val status = when {
                expected == 0 -> STATUS_NOT_APPLICABLE
                taken >= expected -> STATUS_ALL_TAKEN
                dayStart < today && taken == 0 -> STATUS_NONE_TAKEN
                dayStart < today -> STATUS_PARTIALLY_TAKEN
                // Today's unfinished doses are pending, rather than already
                // missed.  Future days have the same no-dot representation.
                else -> STATUS_NOT_APPLICABLE
            }
            statusMap[dateFormat.format(Date(dayStart))] = status
        }

        _dailyStatusMap.value = statusMap
        updateComplianceRate()
    }

    private fun updateComplianceRate() {
        val medications = _medicationList.value
        if (medications.isEmpty()) {
            _complianceRate.value = 0f
            return
        }

        val today = startOfDay(System.currentTimeMillis())
        val firstDay = Calendar.getInstance().apply {
            timeInMillis = today
            add(Calendar.DAY_OF_YEAR, -29)
        }.timeInMillis
        val records = _takenRecords.value
        var expected = 0
        var taken = 0
        dayStartsBetween(firstDay, today).forEach { dayStart ->
            expected += expectedDosesForDay(medications, dayStart)
            taken += takenDosesForDay(records, medications, dayStart)
        }
        _complianceRate.value = if (expected == 0) {
            0f
        } else {
            (taken.toFloat() / expected.toFloat()).coerceIn(0f, 1f)
        }
    }

    // --- Sensor Data Management ---

    fun clearHistoricData() {
        historicDataBuffer.clear()
        _historicSensorData.value = emptyList()
    }

    fun addSensorDataPoint(temperature: Float, humidity: Float) {
        val now = System.currentTimeMillis() / 1000
        val newDataPoint = SensorDataPoint(now, temperature, humidity)
        val currentList = _historicSensorData.value.toMutableList()
        currentList.add(newDataPoint)
        currentList.sortBy { it.timestamp }
        if (currentList.size > maxRealtimeSensorPoints) {
            currentList.subList(0, currentList.size - maxRealtimeSensorPoints).clear()
        }
        _historicSensorData.value = currentList
    }
    
    fun bufferHistoricData(timestamp: Long, temperature: Float, humidity: Float) {
        if (historicDataBuffer.size < maxHistoricSensorPoints) {
            historicDataBuffer.add(SensorDataPoint(timestamp, temperature, humidity))
        }
    }

    fun commitHistoricDataBuffer() {
        val sortedData = historicDataBuffer.sortedBy { it.timestamp }.toList()
        _historicSensorData.value = sortedData
    }

    fun setEngineeringMode(isEnabled: Boolean) {
        _isEngineeringMode.value = isEnabled
        sharedPreferences.edit { putBoolean(KEY_ENGINEERING_MODE, isEnabled) }
    }

    // --- Persistence & Migration ---

    private suspend fun checkAndMigrateData() {
        if (sharedPreferences.getBoolean(KEY_MIGRATION_DONE, false)) return

        Log.i("AppRepository", "Starting data migration from SharedPreferences to Room.")
        var migrationSucceeded = true

        val medJson = sharedPreferences.getString(KEY_MEDICATION_DATA, null)
        if (!medJson.isNullOrBlank()) {
            try {
                val oldMeds: List<Medication> = gson.fromJson(
                    medJson,
                    object : TypeToken<List<Medication>>() {}.type
                ) ?: emptyList()
                oldMeds.forEach { medicationDao.insertMedication(it.toEntity()) }
                Log.i("AppRepository", "Migrated ${oldMeds.size} medications.")
            } catch (exception: Exception) {
                migrationSucceeded = false
                Log.e("AppRepository", "Failed to migrate old medication data.", exception)
            }
        }

        val recordsJson = sharedPreferences.getString(KEY_TAKEN_RECORDS, null)
        if (!recordsJson.isNullOrBlank()) {
            try {
                val oldRecords: List<MedicationTakenRecord> = gson.fromJson(
                    recordsJson,
                    object : TypeToken<List<MedicationTakenRecord>>() {}.type
                ) ?: emptyList()
                val migratedMedications = medicationDao.getAllMedications()
                    .first()
                    .map { it.toDomainModel() }
                var migratedRecords = 0
                oldRecords.forEach { record ->
                    val medication = migratedMedications.firstOrNull {
                        record.timestamp in startOfDay(it.startDate)..endOfDay(it.endDate)
                    }
                    if (medication != null && record.timestamp > 0L &&
                        takenRecordDao.findRecord(medication.id, record.timestamp) == null
                    ) {
                        takenRecordDao.insertTakenRecord(
                            TakenRecordEntity(
                                medicationId = medication.id,
                                takenTimestamp = record.timestamp
                            )
                        )
                        migratedRecords++
                    }
                }
                Log.i(
                    "AppRepository",
                    "Migrated $migratedRecords/${oldRecords.size} taken records by active date range."
                )
            } catch (exception: Exception) {
                migrationSucceeded = false
                Log.e("AppRepository", "Failed to migrate old taken-record data.", exception)
            }
        }

        // Mark the one-time migration only after both passes succeeded.  Room's
        // REPLACE/IGNORE policies make a retry safe if the process is killed
        // before this write.
        if (migrationSucceeded) {
            sharedPreferences.edit { putBoolean(KEY_MIGRATION_DONE, true) }
            Log.i("AppRepository", "Data migration finished.")
        } else {
            Log.w("AppRepository", "Data migration will be retried on next startup.")
        }
    }

    companion object {
        const val PREFS_NAME = "MedicationReminderAppPrefs"
        const val KEY_MEDICATION_DATA = "medication_data"
        const val KEY_TAKEN_RECORDS = "taken_records"
        const val KEY_ENGINEERING_MODE = "engineering_mode"
        const val KEY_MIGRATION_DONE = "migration_to_room_done"
        
        const val STATUS_NOT_APPLICABLE = 0
        const val STATUS_NONE_TAKEN = 1
        const val STATUS_ALL_TAKEN = 2
        const val STATUS_PARTIALLY_TAKEN = 3
    }
}
