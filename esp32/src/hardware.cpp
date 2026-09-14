
#include "globals.h"
#include <Wire.h>

namespace {
const int SERVO_FREQ = 50;
const int SERVO_RESOLUTION = 16;
const unsigned long SERVO_HOLD_TIME = 500;
bool servoActive = false;
unsigned long servoDetachAt = 0;

bool attachServoAtAngle(int angle) {
    if (!ledcAttach(SERVO_PIN, SERVO_FREQ, SERVO_RESOLUTION)) {
        Serial.println("ERROR: LEDC attach failed for Servo!");
        return false;
    }

    angle = constrain(angle, 0, 180);
    const int duty = map(angle, 0, 180, 1638, 8192);
    ledcWrite(SERVO_PIN, duty);
    return true;
}
}

// This blocking helper is used only by the power-on self-test.
void runServo(int angle) {
    if (!attachServoAtAngle(angle)) return;
    delay(SERVO_HOLD_TIME);
    ledcDetach(SERVO_PIN);
}

void guideToSlot(int slot) {
    if (slot < 1 || slot > 8) {
        Serial.printf("Error: Invalid slot number %d for guide.\n", slot);
        return;
    }

    const int angle = constrain(map(slot, 1, 8, 0, 180), 0, 180);
    // Do not hold up the BLE callback for the servo's 500 ms travel time.
    pendingServoAngle = angle;
    servoRequestPending = true;
    Serial.printf("Guiding to slot %d (angle: %d)\n", slot, angle);
}

void serviceServo() {
    if (servoRequestPending) {
        noInterrupts();
        const int angle = pendingServoAngle;
        servoRequestPending = false;
        interrupts();

        if (servoActive) {
            ledcDetach(SERVO_PIN);
            servoActive = false;
        }
        servoActive = attachServoAtAngle(angle);
        if (servoActive) servoDetachAt = millis() + SERVO_HOLD_TIME;
    }

    if (servoActive && static_cast<long>(millis() - servoDetachAt) >= 0) {
        ledcDetach(SERVO_PIN);
        servoActive = false;
    }
}

void runPOST() {
    Serial.println("DEBUG: runPOST - Starting Power-On Self-Test");
    // Initialize low-power components
    pixels.begin();
    pixels.setBrightness(5); // Lowered brightness to reduce eye strain
    pixels.clear();
    pixels.show();

    pinMode(BUZZER_PIN, OUTPUT);
    digitalWrite(BUZZER_PIN, LOW);
    pinMode(BUZZER_PIN_2, OUTPUT);
    digitalWrite(BUZZER_PIN_2, LOW);

    u8g2.clearBuffer();
    u8g2.setFont(u8g2_font_ncenB08_tr);
    u8g2.drawStr((128 - u8g2.getStrWidth("Hardware Check...")) / 2, 38, "Hardware Check...");
    u8g2.sendBuffer();
    delay(500);

    // Test LED and Buzzer (even if disconnected)
    Serial.println("DEBUG: Testing RGB LED strip.");
    pixels.fill(pixels.Color(255, 0, 0)); pixels.show(); delay(300);
    pixels.fill(pixels.Color(0, 255, 0)); pixels.show(); delay(300);
    pixels.fill(pixels.Color(0, 0, 255)); pixels.show(); delay(300);
    pixels.clear(); pixels.show();

    Serial.println("DEBUG: Testing buzzer.");
    tone(BUZZER_PIN, 1000, 100);
    tone(BUZZER_PIN_2, 1000, 100);
    delay(200);
    tone(BUZZER_PIN, 1500, 100);
    tone(BUZZER_PIN_2, 1500, 100);
    delay(200);

    // Perform the motor test using the new reliable method
    Serial.println("DEBUG: Testing motor with user-validated LEDC method.");
    u8g2.clearBuffer();
    u8g2.setFont(u8g2_font_ncenB08_tr);
    u8g2.drawStr((128 - u8g2.getStrWidth("Motor Test...")) / 2, 38, "Motor Test...");
    u8g2.sendBuffer();

    runServo(0);
    delay(500); // Wait between movements
    runServo(180);
    delay(500);
    runServo(0);
    delay(500);

    // Final "OK" message
    u8g2.clearBuffer();
    u8g2.setFont(u8g2_font_ncenB08_tr);
    u8g2.drawStr((128 - u8g2.getStrWidth("Check OK")) / 2, 38, "Check OK");
    u8g2.sendBuffer();
    delay(1000);
    Serial.println("DEBUG: POST finished.");
}

void playTickSound() {
    tone(BUZZER_PIN, 2000, 20);
    tone(BUZZER_PIN_2, 2000, 20);
}

void playConfirmSound() {
    // tone() is asynchronous on ESP32.  Do not add delay() here: this function is
    // also called from the input path and a delay would stop BLE/Wi-Fi servicing.
    tone(BUZZER_PIN, 1500, 50);
    tone(BUZZER_PIN_2, 1500, 50);
    tone(BUZZER_PIN, 1000, 110);
    tone(BUZZER_PIN_2, 1000, 110);
}

void updateSensorReadings() {
    if (millis() - lastSensorReadTime >= SENSOR_READ_INTERVAL) {
        lastSensorReadTime = millis();
        float h = dht.readHumidity();
        float t = dht.readTemperature();
        if (!isnan(h) && !isnan(t)) {
            cachedHum = h;
            cachedTemp = t - TEMP_CALIBRATION_OFFSET;
            sensorDataValid = true;
        } else {
            sensorDataValid = false;
            Serial.println("DEBUG: Failed to read from DHT sensor!");
            Serial.println("Failed to read from DHT sensor!");
        }
    }
}

void checkAlarm() {
    if (isAlarmRinging) return;
    // Check often enough that we do not require tm_sec == 0.  The old exact
    // second comparison missed alarms whenever another operation delayed loop().
    if (millis() - lastAlarmCheckTime < 200) return;
    lastAlarmCheckTime = millis();

    // getLocalTime() waits up to five seconds when NTP has not completed.  That
    // call was the main source of the apparent ESP32 freeze.  time()/localtime_r()
    // are non-blocking; simply skip the check until the clock is valid.
    time_t now = time(nullptr);
    if (now < 1672531200) return; // 2023-01-01; clock is not synchronised yet

    struct tm timeinfo;
    if (localtime_r(&now, &timeinfo) == nullptr) return;
    time_t currentMinute = now - timeinfo.tm_sec;

    for (uint8_t index = 0; index < MAX_ALARM_SLOTS; ++index) {
        if (!alarmEnabled[index] ||
            timeinfo.tm_hour != alarmHours[index] ||
            timeinfo.tm_min != alarmMinutes[index] ||
            lastAlarmTriggerMinute[index] == currentMinute) {
            continue;
        }

        lastAlarmTriggerMinute[index] = currentMinute;
        activeAlarmSlot = index + 1; // App and guide protocol use slots 1..8.
        isAlarmRinging = true;
        alarmLedOn = false;
        lastAlarmLedUpdate = 0;
        lastAlarmToneTime = 0;
        Serial.printf("DEBUG: ALARM TRIGGERED for slot %u at %02d:%02d\n",
                      activeAlarmSlot, timeinfo.tm_hour, timeinfo.tm_min);
        return;
    }
}

void handleAlarm() {
    if (!isAlarmRinging) return;

    const unsigned long now = millis();
    constexpr unsigned long ALARM_BLINK_INTERVAL = 200;
    constexpr unsigned long ALARM_TONE_INTERVAL = 1000;

    // Update the WS2812 strip at 5 Hz instead of on every loop iteration.
    if (now - lastAlarmLedUpdate >= ALARM_BLINK_INTERVAL) {
        lastAlarmLedUpdate = now;
        alarmLedOn = !alarmLedOn;
        if (alarmLedOn) {
            pixels.fill(pixels.Color(255, 0, 0));
        } else {
            pixels.clear();
        }
        pixels.show();
    }

    // Keep the audible reminder periodic without blocking the main loop.
    if (now - lastAlarmToneTime >= ALARM_TONE_INTERVAL) {
        lastAlarmToneTime = now;
        tone(BUZZER_PIN, 2000, 250);
        tone(BUZZER_PIN_2, 2000, 250);
    }

    const bool confirmPressed = digitalRead(BUTTON_CONFIRM_PIN) == LOW;
    const bool backPressed = digitalRead(BUTTON_BACK_PIN) == LOW;
    if (confirmPressed || backPressed) {
        // A held button is handled once because isAlarmRinging becomes false.
        stopAlarm(confirmPressed);
    }
}

void stopAlarm(bool doseTaken) {
    if (!isAlarmRinging) return;

    isAlarmRinging = false;
    noTone(BUZZER_PIN);
    noTone(BUZZER_PIN_2);
    pixels.clear();
    pixels.show();

    const uint8_t slot = activeAlarmSlot;
    activeAlarmSlot = 0;
    if (doseTaken && slot >= 1 && slot <= MAX_ALARM_SLOTS) {
        Serial.printf("DEBUG: Alarm confirmed. Sending medication taken for slot %u.\n", slot);
        sendMedicationTaken(slot);
    } else {
        Serial.println("DEBUG: Alarm dismissed without confirming dose.");
    }
}
