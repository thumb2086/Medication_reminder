#pragma once

#include <Arduino.h>
#include <U8g2lib.h>

// ==================== 韌體版本 ====================
#define FIRMWARE_VERSION "v22.3"

// ==================== 硬體與儲存常數 ====================
#define MAX_HISTORY 4800
#define HISTORY_WINDOW_SIZE 60
#define MAX_ALARM_SLOTS 8
#define NUM_MENU_ITEMS 5

// Secrets must be supplied as private build flags, for example
// -DOPENWEATHER_API_KEY=\"...\" -DOTA_PASSWORD=\"...\".
#ifndef OPENWEATHER_API_KEY
#define OPENWEATHER_API_KEY ""
#endif
#ifndef OTA_PASSWORD
#define OTA_PASSWORD ""
#endif

// ==================== 腳位定義 ====================
#define I2C_SDA_PIN 22
#define I2C_SCL_PIN 21
#define ENCODER_A_PIN GPIO_NUM_19
#define ENCODER_B_PIN GPIO_NUM_18
#define ENCODER_PSH_PIN GPIO_NUM_20
#define BUTTON_CONFIRM_PIN 23
#define BUTTON_BACK_PIN 2
#define DHT_PIN 1
#define DHT_TYPE DHT11
#define BUZZER_PIN 4
#define BUZZER_PIN_2 5
#define SERVO_PIN 0             // Set to GPIO 0 based on user's successful test
#define WS2812_PIN 15
#define NUM_LEDS 64

// ==================== Wi-Fi & NTP (宣告) ====================
extern const char* default_ssid;
extern const char* default_password;
extern String openWeatherMapApiKey;
extern String city;
extern String countryCode;
extern const float TEMP_CALIBRATION_OFFSET;
extern const char* NTP_SERVER;
extern const long GMT_OFFSET;
extern const int DAYLIGHT_OFFSET;

// ==================== BLE UUID ====================
#define SERVICE_UUID           "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define COMMAND_CHANNEL_UUID   "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define DATA_EVENT_CHANNEL_UUID "c8c7c599-809c-43a5-b825-1038aa349e5d"

// ==================== BLE 指令碼 ====================
#define CMD_PROTOCOL_VERSION        0x01 // 請求協議版本
#define CMD_TIME_SYNC               0x11 // 時間同步
#define CMD_WIFI_CREDENTIALS        0x12 // 設定Wi-Fi帳密
#define CMD_SET_ENGINEERING_MODE    0x13 // 進入工程模式
#define CMD_REQUEST_ENG_MODE_STATUS 0x14 // 請求工程模式狀態
#define CMD_REQUEST_STATUS          0x20 // 請求裝置狀態
#define CMD_REQUEST_ENV             0x30 // 請求環境數據
#define CMD_REQUEST_HISTORIC        0x31 // 請求歷史紀錄
#define CMD_ENABLE_REALTIME         0x32 // 啟用即時數據
#define CMD_DISABLE_REALTIME        0x33 // 禁用即時數據
#define CMD_SET_ALARM               0x41 // 設定鬧鐘
#define CMD_GUIDE_PILLBOX           0x42 // 引導藥盒轉動

// --- BLE OTA Commands ---
#define CMD_OTA_START               0x50 // 開始 OTA (附帶 4 字節總大小)
#define CMD_OTA_DATA                0x51 // OTA 數據傳輸
#define CMD_OTA_END                 0x52 // 結束 OTA

#define CMD_REPORT_PROTO_VER        0x71 // 回報協議版本
#define CMD_REPORT_STATUS           0x80 // 回報裝置狀態
#define CMD_REPORT_TAKEN            0x81 // 回報藥物已取
#define CMD_TIME_SYNC_ACK           0x82 // 時間同步確認
#define CMD_REPORT_ENG_MODE_STATUS  0x83 // 回報工程模式狀態
#define CMD_REPORT_WIFI_STATUS      0x84 // 回報 Wi-Fi 連線狀態
#define CMD_REPORT_ENV              0x90 // 回報環境數據

#define WIFI_STATUS_CONNECTING      0x00
#define WIFI_STATUS_CONNECTED       0x01
#define WIFI_STATUS_FAILED          0x02
#define CMD_REPORT_HISTORIC_POINT   0x91 // 回報單筆歷史紀錄
#define CMD_REPORT_HISTORIC_END     0x92 // 歷史紀錄回報結束
#define CMD_ERROR                   0xEE // 錯誤回報

// ==================== 圖示 (XBM) ====================
static const unsigned char icon_ble_bits[] U8X8_PROGMEM = {0x18, 0x24, 0x42, 0x5A, 0x5A, 0x42, 0x24, 0x18};
static const unsigned char icon_sync_bits[] U8X8_PROGMEM = {0x00, 0x3C, 0x46, 0x91, 0x11, 0x26, 0x3C, 0x00};
static const unsigned char icon_wifi_bits[] U8X8_PROGMEM = {0x00, 0x18, 0x24, 0x42, 0x81, 0x42, 0x24, 0x18};
static const unsigned char icon_wifi_fail_bits[] U8X8_PROGMEM = {0x00, 0x18, 0x18, 0x18, 0x00, 0x18, 0x18, 0x00};
static const unsigned char icon_gear_bits[] U8X8_PROGMEM = {0x24, 0x18, 0x7E, 0x25, 0x52, 0x7E, 0x18, 0x24};
static const unsigned char icon_wifi_connecting_bits[] U8X8_PROGMEM = {0x00,0x00,0x0E,0x11,0x11,0x0E,0x00,0x00};
