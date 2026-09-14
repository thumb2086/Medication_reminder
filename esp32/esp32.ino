#include <Arduino.h>
#include <Wire.h>
#include <WiFi.h>
#include <HTTPClient.h>
#include <U8g2lib.h>
#include <AiEsp32RotaryEncoder.h>
#include <DHT.h>
#include <time.h>
#include <sys/time.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <Preferences.h>
#include "SPIFFS.h"
#include <ESPmDNS.h>
#include <ArduinoOTA.h>
#include <Update.h> // <--- 新增
#include <Adafruit_NeoPixel.h>

#include "src/config.h"
#include "src/globals.h"
#include "src/ble_handler.h"
#include "src/display.h"
#include "src/hardware.h"
#include "src/input.h"
#include "src/storage.h"
#include "src/wifi_ota.h"

// ==================== 全域物件與變數實例化 ====================

// ---- 硬體物件 ----
U8G2_SH1106_128X64_NONAME_F_HW_I2C u8g2(U8G2_R0, /* reset=*/ U8X8_PIN_NONE);
AiEsp32RotaryEncoder rotaryEncoder(ENCODER_A_PIN, ENCODER_B_PIN, ENCODER_PSH_PIN, -1, 4);
DHT dht(DHT_PIN, DHT_TYPE);
Adafruit_NeoPixel pixels(NUM_LEDS, WS2812_PIN, NEO_GRB + NEO_KHZ800);

// ---- Wi-Fi & NTP & OTA 設定 ----
// Do not ship Wi-Fi credentials or a third-party API key in firmware.
// Configure Wi-Fi through the app and provide an API key through a private
// build configuration if weather data is required.
const char* default_ssid = "";
const char* default_password = "";
String openWeatherMapApiKey = OPENWEATHER_API_KEY;
String city = "Taipei";
String countryCode = "TW";
const float TEMP_CALIBRATION_OFFSET = 2.4;
const char* NTP_SERVER = "time.google.com";
const long GMT_OFFSET = 8 * 3600;
const int DAYLIGHT_OFFSET = 0;

// ---- BLE ----
BLECharacteristic *pDataEventCharacteristic = NULL;

// ---- 儲存 ----
Preferences preferences;
File historyFile;

// ---- 狀態與數據 ----
WiFiState wifiState = WIFI_IDLE;
unsigned long wifiConnectionStartTime = 0;
UIMode currentUIMode = UI_MODE_MAIN_SCREENS;
SystemMenuItem selectedMenuItem = MENU_ITEM_WIFI;
int menuViewOffset = 0;
const int MAX_MENU_ITEMS_ON_SCREEN = 4;
EncoderMode currentEncoderMode = MODE_NAVIGATION;
int NUM_SCREENS = 4;
ScreenState currentPageIndex = SCREEN_TIME;
WeatherData weatherData;
DataPoint historyWindowBuffer[HISTORY_WINDOW_SIZE];
int historyIndex = 0;
int historyCount = 0;
int historyViewOffset = 0;
bool bleDeviceConnected = false;
bool isEngineeringMode = false;
bool isOtaMode = false; // Wi-Fi OTA
bool isBleOtaInProgress = false; // <--- 新增
unsigned long otaStartTime = 0; // <--- 新增
size_t otaTotalSize = 0; // <--- 新增
size_t otaBytesReceived = 0; // <--- 新增
bool isSendingHistoricData = false;
int historicDataIndexToSend = 0;
unsigned long historicDataStartTime = 0;
unsigned long lastDisplayUpdate = 0;
const unsigned long displayInterval = 100;
unsigned long lastHistoryRecord = 0;
const unsigned long historyRecordInterval = 30000;
unsigned long lastEncoderPushTime = 0;
unsigned long lastConfirmPressTime = 0;
unsigned long confirmPressStartTime = 0;
bool confirmButtonPressed = false;
unsigned long syncIconStartTime = 0;
const unsigned long SYNC_ICON_DURATION = 3000;
unsigned long lastNTPResync = 0;
const unsigned long NTP_RESYNC_INTERVAL = 12 * 3600000;
unsigned long lastWeatherUpdate = 0;
const unsigned long WEATHER_INTERVAL = 600000;
unsigned long lastBackPressTime = 0;
bool isRealtimeEnabled = false;
unsigned long lastRealtimeSend = 0;
const unsigned long REALTIME_INTERVAL = 2000;
float cachedTemp = 0.0;
float cachedHum = 0.0;
bool sensorDataValid = false;
unsigned long lastSensorReadTime = 0;
const unsigned long SENSOR_READ_INTERVAL = 2500;
uint8_t alarmHours[MAX_ALARM_SLOTS] = {0};
uint8_t alarmMinutes[MAX_ALARM_SLOTS] = {0};
bool alarmEnabled[MAX_ALARM_SLOTS] = {false};
bool isAlarmRinging = false;
uint8_t activeAlarmSlot = 0;
time_t lastAlarmTriggerMinute[MAX_ALARM_SLOTS] = {0};
unsigned long lastAlarmCheckTime = 0;
unsigned long lastAlarmLedUpdate = 0;
unsigned long lastAlarmToneTime = 0;
bool alarmLedOn = false;
volatile bool servoRequestPending = false;
volatile int pendingServoAngle = 0;


void returnToMainScreen() {
    Serial.println("DEBUG: returnToMainScreen");
    currentUIMode = UI_MODE_MAIN_SCREENS;
    currentEncoderMode = MODE_NAVIGATION;
    currentPageIndex = SCREEN_TIME;
    updateScreens();
}

void setup() {
    Serial.begin(115200);
    delay(3000); 
    Serial.printf("\n--- SmartMedBox Firmware %s ---\n", FIRMWARE_VERSION);
    // Keep BLE time sync and NTP time in the same local timezone (UTC+8).
    // POSIX TZ uses the opposite sign for the UTC offset.
    setenv("TZ", "GMT-8", 1);
    tzset();
    Serial.println("DEBUG: Starting setup().");
    pinMode(ENCODER_PSH_PIN, INPUT_PULLUP);
    pinMode(BUTTON_CONFIRM_PIN, INPUT_PULLUP);
    pinMode(BUTTON_BACK_PIN, INPUT_PULLUP);
    Wire.begin(I2C_SDA_PIN, I2C_SCL_PIN);
    u8g2.begin();
    u8g2.enableUTF8Print();
    Serial.println("DEBUG: Initializing DHT sensor.");
    dht.begin();
    runPOST();
    if (!SPIFFS.begin(true)) {
        Serial.println("SPIFFS mount failed");
    }
    Serial.println("DEBUG: SPIFFS mounted.");
    initializeHistoryFile();
    loadHistoryMetadata();
    loadPersistentStates();
    rotaryEncoder.begin();
    rotaryEncoder.setup([] { rotaryEncoder.readEncoder_ISR(); }, [] {});
    Serial.println("DEBUG: Rotary encoder initialized.");
    u8g2.clearBuffer();
    u8g2.setFont(u8g2_font_ncenB10_tr);
    u8g2.drawStr((128 - u8g2.getStrWidth("SmartMedBox"))/2, 30, "SmartMedBox");
    u8g2.setFont(u8g2_font_ncenB08_tr);
    u8g2.drawStr((128 - u8g2.getStrWidth(FIRMWARE_VERSION))/2, 45, FIRMWARE_VERSION);
    u8g2.sendBuffer();
    delay(2000);
    setupBLE();
    WiFi.persistent(false);
    WiFi.mode(WIFI_STA);
    startWiFiConnection();
    updateSensorReadings();
    currentPageIndex = SCREEN_TIME;
    updateScreens();
    rotaryEncoder.setEncoderValue(currentPageIndex);
    Serial.println("--- Setup Complete ---\n");
}

void loop() {
    if (isBleOtaInProgress) { // 如果正在進行 BLE OTA，則不執行其他操作
        // BLE 的指令處理是中斷驅動的，所以這裡不需要做任何事
        // 可以加上超時邏輯
        if (millis() - otaStartTime > 60000) { // 60 秒超時
            Serial.println("ERROR: BLE OTA timed out!");
            Update.abort();
            isBleOtaInProgress = false;
            otaBytesReceived = 0;
        }
        delay(1); // Let the BLE/Wi-Fi FreeRTOS tasks run while OTA is active.
        return;
    }

    if (isOtaMode) {
        ArduinoOTA.handle();
        if (digitalRead(BUTTON_BACK_PIN) == LOW && (millis() - lastBackPressTime > 500)) {
            lastBackPressTime = millis();
            playConfirmSound();
            Serial.println("DEBUG: Exiting OTA mode and rebooting.");
            u8g2.clearBuffer();
            u8g2.setFont(u8g2_font_ncenB10_tr);
            u8g2.drawStr((128-u8g2.getStrWidth("Rebooting..."))/2, 38, "Rebooting...");
            u8g2.sendBuffer();
            delay(1000);
            ESP.restart();
        }
        return;
    }

    serviceServo();

    // Alarm handling is deliberately incremental.  Calling pixels.show() on every
    // loop iteration keeps 64 WS2812 LEDs busy for roughly 2 ms each time and can
    // starve BLE/Wi-Fi.  handleAlarm() updates the strip only on a state change.
    checkAlarm();
    handleAlarm();
    if (isAlarmRinging) {
        // Do not perform DHT, SPIFFS, HTTP/NTP, display, or history work while
        // the reminder is active.  Returning immediately keeps the alarm path
        // independent from all potentially blocking services.
        return;
    }

    handleWiFiConnection();
    handleHistoricDataTransfer();
    handleRealtimeData();
    updateSensorReadings();
    handleEncoder();
    handleEncoderPush();

    if (!isAlarmRinging) {
        handleButtons();
        handleBackButton();
    }

    if (wifiState == WIFI_CONNECTED && millis() - lastNTPResync >= NTP_RESYNC_INTERVAL) {
        Serial.println("DEBUG: NTP resync interval reached, forcing sync.");
        syncTimeNTPForce();
    }
    if (millis() - lastHistoryRecord > historyRecordInterval) {
        lastHistoryRecord = millis();
        if (sensorDataValid) {
            addDataToHistory(cachedTemp, cachedHum, WiFi.RSSI());
        }
    }
    // Network requests are bounded in fetchWeatherData(), but do not start one
    // while an alarm is active.  The reminder path must remain responsive.
    if (!isAlarmRinging && wifiState == WIFI_CONNECTED && millis() - lastWeatherUpdate >= WEATHER_INTERVAL) {
        Serial.println("DEBUG: Weather update interval reached, fetching new data.");
        lastWeatherUpdate = millis();
        fetchWeatherData();
    }
    if (millis() - lastDisplayUpdate >= displayInterval) {
        updateDisplay();
    }
}
