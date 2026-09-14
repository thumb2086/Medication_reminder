#include "globals.h"

namespace {
const char* alarmHourKey(uint8_t slot) {
    static char key[9];
    snprintf(key, sizeof(key), "alarmH%u", slot);
    return key;
}

const char* alarmMinuteKey(uint8_t slot) {
    static char key[9];
    snprintf(key, sizeof(key), "alarmM%u", slot);
    return key;
}

const char* alarmEnabledKey(uint8_t slot) {
    static char key[9];
    snprintf(key, sizeof(key), "alarmE%u", slot);
    return key;
}
}

void initializeHistoryFile() {
    Serial.println("DEBUG: initializeHistoryFile");
    if (!SPIFFS.exists("/history.dat")) {
        Serial.println("DEBUG: /history.dat not found, creating new file.");
        File file = SPIFFS.open("/history.dat", FILE_WRITE);
        if (!file) {
            Serial.println("DEBUG: Failed to create /history.dat");
            return;
        }
        DataPoint empty = {0, 0, 0};
        for (int i = 0; i < MAX_HISTORY; i++) {
            file.write((uint8_t*)&empty, sizeof(DataPoint));
        }
        file.close();
        Serial.println("DEBUG: /history.dat created successfully.");
    } else {
        Serial.println("DEBUG: /history.dat already exists.");
    }
}

void loadHistoryMetadata() {
    Serial.println("DEBUG: loadHistoryMetadata");
    preferences.begin("medbox-meta", true);
    historyCount = preferences.getInt("hist_count", 0);
    historyIndex = preferences.getInt("hist_index", 0);
    preferences.end();

    // Do not trust flash metadata blindly.  A corrupted value previously caused
    // negative seeks or writes outside the ring buffer.
    historyCount = constrain(historyCount, 0, MAX_HISTORY);
    historyIndex = constrain(historyIndex, 0, MAX_HISTORY - 1);
    Serial.printf("DEBUG: Loaded history metadata - Count: %d, Index: %d\n", historyCount, historyIndex);
}

void addDataToHistory(float temp, float hum, int16_t rssi) {
    File file = SPIFFS.open("/history.dat", "r+");
    if (!file) {
        Serial.println("DEBUG: Failed to open /history.dat for writing.");
        return;
    }

    DataPoint dp = {temp, hum, rssi};
    if (!file.seek(historyIndex * sizeof(DataPoint)) ||
        file.write((uint8_t*)&dp, sizeof(DataPoint)) != sizeof(DataPoint)) {
        Serial.println("DEBUG: Failed to write history point.");
        file.close();
        return;
    }
    file.close();

    const int writtenIndex = historyIndex;
    historyIndex = (historyIndex + 1) % MAX_HISTORY;
    if (historyCount < MAX_HISTORY) historyCount++;
    Serial.printf("DEBUG: Added data to history at index %d. New count: %d\n", writtenIndex, historyCount);

    preferences.begin("medbox-meta", false);
    preferences.putInt("hist_count", historyCount);
    preferences.putInt("hist_index", historyIndex);
    preferences.putFloat("last_temp", temp);
    preferences.putFloat("last_hum", hum);
    preferences.end();

    if (currentEncoderMode == MODE_VIEW_ADJUST) {
        const int maxOffset = max(0, historyCount - HISTORY_WINDOW_SIZE);
        rotaryEncoder.setBoundaries(0, maxOffset, false);
    }
}

void loadHistoryWindow(int offset) {
    offset = constrain(offset, 0, max(0, historyCount - HISTORY_WINDOW_SIZE));
    Serial.printf("DEBUG: loadHistoryWindow with offset %d\n", offset);
    const int points = min(historyCount, HISTORY_WINDOW_SIZE);
    if (points == 0) {
        Serial.println("DEBUG: No history points to load.");
        return;
    }

    File file = SPIFFS.open("/history.dat", "r");
    if (!file) {
        Serial.println("DEBUG: Failed to open /history.dat for reading.");
        return;
    }

    const int startIdx = (historyIndex - offset - points + MAX_HISTORY) % MAX_HISTORY;
    Serial.printf("DEBUG: Loading %d points starting from index %d\n", points, startIdx);
    for (int i = 0; i < points; i++) {
        const int idx = (startIdx + i) % MAX_HISTORY;
        file.seek(idx * sizeof(DataPoint));
        if (file.read((uint8_t*)&historyWindowBuffer[i], sizeof(DataPoint)) != sizeof(DataPoint)) {
            historyWindowBuffer[i] = {0, 0, 0};
        }
    }
    file.close();
    Serial.println("DEBUG: History window loaded.");
}

void loadPersistentStates() {
    Serial.println("DEBUG: loadPersistentStates");
    preferences.begin("medbox-meta", true);
    isEngineeringMode = preferences.getBool("engMode", false);

    bool hasNewAlarmData = false;
    for (uint8_t slot = 1; slot <= MAX_ALARM_SLOTS; ++slot) {
        alarmHours[slot - 1] = preferences.getUChar(alarmHourKey(slot), 0);
        alarmMinutes[slot - 1] = preferences.getUChar(alarmMinuteKey(slot), 0);
        alarmEnabled[slot - 1] = preferences.getBool(alarmEnabledKey(slot), false);
        alarmHours[slot - 1] = constrain(alarmHours[slot - 1], 0, 23);
        alarmMinutes[slot - 1] = constrain(alarmMinutes[slot - 1], 0, 59);
        hasNewAlarmData = hasNewAlarmData || preferences.isKey(alarmHourKey(slot)) ||
                          preferences.isKey(alarmMinuteKey(slot)) ||
                          preferences.isKey(alarmEnabledKey(slot));
    }

    // Migrate the old single-alarm layout to compartment 1 once.  The old code
    // used alarmH/alarmM/alarmOn and therefore lost every alarm except the last.
    if (!hasNewAlarmData && preferences.isKey("alarmH")) {
        alarmHours[0] = constrain(preferences.getUChar("alarmH", 0), 0, 23);
        alarmMinutes[0] = constrain(preferences.getUChar("alarmM", 0), 0, 59);
        alarmEnabled[0] = preferences.getBool("alarmOn", false);
        Serial.println("DEBUG: Migrated legacy alarm to slot 1.");
    }

    float savedTemp = preferences.getFloat("last_temp", 0.0);
    float savedHum = preferences.getFloat("last_hum", 0.0);
    preferences.end();

    Serial.printf("DEBUG: Loaded persistent states - EngMode: %d\n", isEngineeringMode);
    for (uint8_t slot = 1; slot <= MAX_ALARM_SLOTS; ++slot) {
        if (alarmEnabled[slot - 1]) {
            Serial.printf("DEBUG: Alarm slot %u: %02u:%02u\n", slot,
                          alarmHours[slot - 1], alarmMinutes[slot - 1]);
        }
    }

    if (savedTemp != 0.0 || savedHum != 0.0) {
        cachedTemp = savedTemp;
        cachedHum = savedHum;
        sensorDataValid = true;
        Serial.printf("Restored last sensor data: T=%.1f, H=%.1f\n", cachedTemp, cachedHum);
    }
}
