#include "globals.h"
#include <Update.h> // <--- 新增
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <sys/time.h>

// Pre-declare functions from other modules that are used here
void updateScreens();
void guideToSlot(int slot);

class MyServerCallbacks: public BLEServerCallbacks {
    void onConnect(BLEServer* pServer) {
        bleDeviceConnected = true;
        Serial.println("DEBUG: BLE Client Connected");
    }
    void onDisconnect(BLEServer* pServer) {
        bleDeviceConnected = false;
        isRealtimeEnabled = false;
        if (isBleOtaInProgress) {
            // Do not leave a half-written image open after a disconnect.
            Update.abort();
            isBleOtaInProgress = false;
            otaBytesReceived = 0;
        }
        Serial.println("DEBUG: BLE Client Disconnected");
        BLEDevice::startAdvertising();
    }
};

class CommandCallbacks: public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *pCharacteristic) {
        std::string value = pCharacteristic->getValue();
        if (value.length() > 0) {
            // Serial.printf("DEBUG: BLE command received, length: %d\n", value.length()); // Can be verbose
            handleCommand((uint8_t*)value.c_str(), value.length());
        }
    }
};

void setupBLE() {
    Serial.println("DEBUG: setupBLE");
    BLEDevice::init("SmartMedBox");
    BLEServer *pServer = BLEDevice::createServer();
    pServer->setCallbacks(new MyServerCallbacks());
    BLEService *pService = pServer->createService(SERVICE_UUID);
    BLECharacteristic* pCommand = pService->createCharacteristic(COMMAND_CHANNEL_UUID, BLECharacteristic::PROPERTY_WRITE);
    pCommand->setCallbacks(new CommandCallbacks());
    pDataEventCharacteristic = pService->createCharacteristic(DATA_EVENT_CHANNEL_UUID, BLECharacteristic::PROPERTY_NOTIFY);
    pDataEventCharacteristic->addDescriptor(new BLE2902());
    pService->start();
    BLEDevice::getAdvertising()->addServiceUUID(SERVICE_UUID);
    BLEDevice::getAdvertising()->setScanResponse(true);
    BLEDevice::startAdvertising();
    Serial.println("DEBUG: BLE Server started and advertising.");
}

void handleCommand(uint8_t* data, size_t length) {
    if (length == 0) return;
    uint8_t command = data[0];
    
    // For OTA data, avoid printing every packet to prevent log spam
    if (command != CMD_OTA_DATA) {
        Serial.printf("BLE RX: CMD=0x%02X, Len=%d\n", command, length);
    }

    switch (command) {
        case CMD_PROTOCOL_VERSION:
            if (length == 1) {
                Serial.println("DEBUG: CMD_PROTOCOL_VERSION received.");
                uint8_t packet[2] = {CMD_REPORT_PROTO_VER, 3};
                pDataEventCharacteristic->setValue(packet, 2);
                pDataEventCharacteristic->notify();
            }
            break;
        case CMD_TIME_SYNC:
            if (length == 7) {
                Serial.println("DEBUG: CMD_TIME_SYNC received.");
                tm timeinfo{};
                timeinfo.tm_year = data[1] + 100;
                timeinfo.tm_mon  = data[2] - 1;
                timeinfo.tm_mday = data[3];
                timeinfo.tm_hour = data[4];
                timeinfo.tm_min  = data[5];
                timeinfo.tm_sec  = data[6];
                timeinfo.tm_isdst = -1;
                // The packet contains local time from Android.  Ensure mktime
                // uses the same UTC+8 zone even when Wi-Fi/NTP is unavailable.
                setenv("TZ", "GMT-8", 1);
                tzset();
                time_t t = mktime(&timeinfo);
                if (t != static_cast<time_t>(-1)) {
                    timeval tv = {t, 0};
                    settimeofday(&tv, nullptr);
                    for (uint8_t i = 0; i < MAX_ALARM_SLOTS; ++i) {
                        lastAlarmTriggerMinute[i] = 0;
                    }
                    syncIconStartTime = millis();
                    sendTimeSyncAck();
                } else {
                    sendErrorReport(0x05); // Invalid time payload
                }
            }
            break;
        case CMD_WIFI_CREDENTIALS:
            if (length < 3) {
                sendErrorReport(0x05);
                break;
            }
            {
                const size_t ssidLen = data[1];
                // Check the SSID length before using it as an index.  BLE is an
                // untrusted input and the old code could read past the packet.
                if (ssidLen > length - 3) {
                    sendErrorReport(0x05);
                    break;
                }
                const size_t passLengthIndex = 2 + ssidLen;
                const size_t passLen = data[passLengthIndex];
                if (passLen > length - passLengthIndex - 1 ||
                    length != passLengthIndex + 1 + passLen) {
                    sendErrorReport(0x05);
                    break;
                }

                String newSSID = String((char*)&data[2], ssidLen);
                String newPASS = String((char*)&data[passLengthIndex + 1], passLen);
                Serial.printf("DEBUG: CMD_WIFI_CREDENTIALS received. SSID: %s\n", newSSID.c_str());
                preferences.begin("wifi", false);
                preferences.putString("ssid", newSSID);
                preferences.putString("pass", newPASS);
                preferences.end();
                startWiFiConnection();
                sendWifiStatusReport(WIFI_STATUS_CONNECTING);
            }
            break;
        case CMD_SET_ENGINEERING_MODE:
            if (length == 2) {
                isEngineeringMode = (data[1] == 0x01);
                Serial.printf("DEBUG: CMD_SET_ENGINEERING_MODE received. Mode: %s\n", isEngineeringMode ? "ON" : "OFF");
                preferences.begin("medbox-meta", false);
                preferences.putBool("engMode", isEngineeringMode);
                preferences.end();
                updateScreens();
                sendTimeSyncAck();
            }
            break;
        case CMD_REQUEST_ENG_MODE_STATUS:
            if (length == 1) {
                Serial.println("DEBUG: CMD_REQUEST_ENG_MODE_STATUS received.");
                uint8_t status = isEngineeringMode ? 0x01 : 0x00;
                uint8_t packet[2] = {CMD_REPORT_ENG_MODE_STATUS, status};
                pDataEventCharacteristic->setValue(packet, 2);
                pDataEventCharacteristic->notify();
            }
            break;
        case CMD_SET_ALARM:
            // Packet layout is: 0x41, slot(1..8), hour, minute, enable.
            // The previous firmware parsed data[1] as the hour, so the Android
            // packet [opcode, slot, hour, minute, enable] was always corrupted.
            if (length != 5) {
                sendErrorReport(0x05);
                break;
            }
            {
                const uint8_t slot = data[1];
                const uint8_t newHour = data[2];
                const uint8_t newMinute = data[3];
                const bool newEnabled = data[4] != 0;
                if (slot < 1 || slot > MAX_ALARM_SLOTS ||
                    newHour >= 24 || newMinute >= 60) {
                    sendErrorReport(0x05);
                    break;
                }

                const uint8_t index = slot - 1;
                alarmHours[index] = newHour;
                alarmMinutes[index] = newMinute;
                alarmEnabled[index] = newEnabled;
                lastAlarmTriggerMinute[index] = 0;

                char hourKey[9];
                char minuteKey[9];
                char enabledKey[9];
                snprintf(hourKey, sizeof(hourKey), "alarmH%u", slot);
                snprintf(minuteKey, sizeof(minuteKey), "alarmM%u", slot);
                snprintf(enabledKey, sizeof(enabledKey), "alarmE%u", slot);
                preferences.begin("medbox-meta", false);
                preferences.putUChar(hourKey, newHour);
                preferences.putUChar(minuteKey, newMinute);
                preferences.putBool(enabledKey, newEnabled);
                preferences.end();
                Serial.printf("DEBUG: Alarm slot %u set to %02u:%02u, Enabled: %d\n",
                              slot, newHour, newMinute, newEnabled);
                sendTimeSyncAck();
            }
            break;
        case CMD_GUIDE_PILLBOX:
            if (length == 2) {
                uint8_t slot = data[1];
                Serial.printf("DEBUG: CMD_GUIDE_PILLBOX received for slot %d\n", slot);
                guideToSlot(slot);
            }
            break;            
        case CMD_REQUEST_STATUS:
            Serial.println("DEBUG: CMD_REQUEST_STATUS received.");
            sendBoxStatus();
            break;
        case CMD_REQUEST_ENV:
            Serial.println("DEBUG: CMD_REQUEST_ENV received.");
            sendSensorDataReport();
            break;
        case CMD_REQUEST_HISTORIC:
            Serial.println("DEBUG: CMD_REQUEST_HISTORIC received.");
            if (!isSendingHistoricData) {
                isSendingHistoricData = true;
                historicDataIndexToSend = 0;
                historicDataStartTime = millis();
                Serial.println("Starting historic data transfer (batch mode)...");
            }
            break;
        case CMD_ENABLE_REALTIME:
            Serial.println("DEBUG: CMD_ENABLE_REALTIME received.");
            isRealtimeEnabled = true;
            sendTimeSyncAck();
            break;
        case CMD_DISABLE_REALTIME:
            Serial.println("DEBUG: CMD_DISABLE_REALTIME received.");
            isRealtimeEnabled = false;
            sendTimeSyncAck();
            break;

        // =======================================
        // ===== 新增的 BLE OTA 處理邏輯 Start =====
        // =======================================
        case CMD_OTA_START: {
            if (length != 5) {
                Serial.println("ERROR: CMD_OTA_START packet has invalid length!");
                sendErrorReport(0x05); // Length error
                break;
            }
            if (isBleOtaInProgress) {
                Update.abort();
                isBleOtaInProgress = false;
            }

            // Firmware size is an unsigned 32-bit little-endian value.
            otaTotalSize = static_cast<size_t>(data[1]) |
                           (static_cast<size_t>(data[2]) << 8) |
                           (static_cast<size_t>(data[3]) << 16) |
                           (static_cast<size_t>(data[4]) << 24);
            otaBytesReceived = 0;
            if (otaTotalSize == 0) {
                Serial.println("ERROR: OTA image size is zero.");
                sendErrorReport(0x05);
                break;
            }

            Serial.printf("DEBUG: CMD_OTA_START received. Total size: %u bytes\n", otaTotalSize);
            if (!Update.begin(otaTotalSize)) {
                Serial.println("ERROR: Not enough space to begin OTA");
                Update.printError(Serial);
                sendErrorReport(0x04); // Access error / insufficient space
                break;
            }

            u8g2.clearBuffer();
            u8g2.setFont(u8g2_font_ncenB10_tr);
            u8g2.drawStr((128 - u8g2.getStrWidth("BLE OTA"))/2, 20, "BLE OTA");
            u8g2.setFont(u8g2_font_ncenB08_tr);
            u8g2.drawStr((128 - u8g2.getStrWidth("Receiving..."))/2, 40, "Receiving...");
            u8g2.sendBuffer();
            isBleOtaInProgress = true;
            otaStartTime = millis();
            Serial.println("DEBUG: OTA Update process started.");
            break;
        }

        case CMD_OTA_DATA: {
            if (!isBleOtaInProgress || length <= 1) {
                Serial.println("ERROR: Invalid OTA data sequence.");
                sendErrorReport(0x03); // Unknown command / wrong sequence
                break;
            }

            const size_t chunkSize = length - 1;
            if (chunkSize > otaTotalSize - otaBytesReceived) {
                Serial.println("ERROR: OTA data exceeds declared image size.");
                Update.abort();
                isBleOtaInProgress = false;
                sendErrorReport(0x05);
                break;
            }

            const size_t bytesWritten = Update.write(&data[1], chunkSize);
            if (bytesWritten != chunkSize) {
                Serial.println("ERROR: OTA data write failed!");
                Update.printError(Serial);
                Update.abort();
                isBleOtaInProgress = false;
                sendErrorReport(0x04); // Access error
                break;
            }

            otaBytesReceived += bytesWritten;
            const int progress = min(100, static_cast<int>((otaBytesReceived * 100) / otaTotalSize));
            u8g2.drawBox(0, 50, 128, 10);
            u8g2.setDrawColor(0);
            char progressStr[8];
            snprintf(progressStr, sizeof(progressStr), "%d%%", progress);
            u8g2.drawStr((128 - u8g2.getStrWidth(progressStr))/2, 60, progressStr);
            u8g2.setDrawColor(1);
            u8g2.drawBox(2, 52, (124 * progress) / 100, 6);
            u8g2.sendBuffer();
            break;
        }

        case CMD_OTA_END: {
            if (!isBleOtaInProgress) {
                Serial.println("ERROR: CMD_OTA_END received without START.");
                sendErrorReport(0x03); // Unknown command / wrong sequence
                break;
            }

            Serial.printf("DEBUG: CMD_OTA_END received. Total bytes received: %u\n", otaBytesReceived);
            if (otaBytesReceived != otaTotalSize || !Update.end(true)) {
                Serial.println("ERROR: OTA Update failed or image was truncated!");
                Update.printError(Serial);
                Update.abort();
                isBleOtaInProgress = false;
                u8g2.clearBuffer();
                u8g2.setFont(u8g2_font_ncenB08_tr);
                u8g2.drawStr((128 - u8g2.getStrWidth("Update Failed!"))/2, 38, "Update Failed!");
                u8g2.sendBuffer();
                sendErrorReport(0x04);
                break;
            }

            isBleOtaInProgress = false;
            Serial.printf("SUCCESS: OTA Update successful in %lu ms. Rebooting...\n", millis() - otaStartTime);
            u8g2.clearBuffer();
            u8g2.setFont(u8g2_font_ncenB08_tr);
            u8g2.drawStr((128 - u8g2.getStrWidth("Update OK!"))/2, 20, "Update OK!");
            u8g2.drawStr((128 - u8g2.getStrWidth("Rebooting..."))/2, 40, "Rebooting...");
            u8g2.sendBuffer();
            ESP.restart();
            break;
        }
        // =======================================
        // ===== 新增的 BLE OTA 處理邏輯 End =======
        // =======================================

        default:
            Serial.printf("Error: Unknown Command 0x%02X\n", command);
            sendErrorReport(0x03);
            break;
    }
}

void sendBoxStatus() {
    if (!bleDeviceConnected) return;
    // Serial.println("DEBUG: Sending box status.");
    uint8_t packet[2] = {CMD_REPORT_STATUS, 0b00001111};
    pDataEventCharacteristic->setValue(packet, 2);
    pDataEventCharacteristic->notify();
}

void sendMedicationTaken(uint8_t slot) {
    if (!bleDeviceConnected || slot < 1 || slot > MAX_ALARM_SLOTS) return;
    Serial.printf("DEBUG: Sending medication taken for slot %d.\n", slot);
    uint8_t packet[2] = {CMD_REPORT_TAKEN, slot};
    pDataEventCharacteristic->setValue(packet, 2);
    pDataEventCharacteristic->notify();
}

void sendSensorDataReport() {
    if (!bleDeviceConnected) return;
    if (!sensorDataValid) {
        Serial.println("DEBUG: Sensor data not valid, sending error report.");
        sendErrorReport(0x02);
        return;
    }
    // Serial.println("DEBUG: Sending sensor data report.");
    int16_t t_val = (int16_t)(cachedTemp * 100);
    int16_t h_val = (int16_t)(cachedHum * 100);
    uint8_t packet[5];
    packet[0] = CMD_REPORT_ENV;
    memcpy(&packet[1], &t_val, 2);
    memcpy(&packet[3], &h_val, 2);
    pDataEventCharacteristic->setValue(packet, 5);
    pDataEventCharacteristic->notify();
}

void sendRealtimeSensorData() {
    if (!bleDeviceConnected || !isRealtimeEnabled) return;
    if (!sensorDataValid) return;
    int16_t t_val = (int16_t)(cachedTemp * 100);
    int16_t h_val = (int16_t)(cachedHum * 100);
    uint8_t packet[5];
    packet[0] = CMD_REPORT_ENV;
    memcpy(&packet[1], &t_val, 2);
    memcpy(&packet[3], &h_val, 2);
    pDataEventCharacteristic->setValue(packet, 5);
    pDataEventCharacteristic->notify();
}

void sendHistoricDataEnd() {
    if (!bleDeviceConnected) return;
    Serial.println("DEBUG: Sending end of historic data transfer.");
    uint8_t packet[1] = {CMD_REPORT_HISTORIC_END};
    pDataEventCharacteristic->setValue(packet, 1);
    pDataEventCharacteristic->notify();
}

void handleHistoricDataTransfer() {
    if (!isSendingHistoricData) return;
    if (historicDataIndexToSend == 0) {
        historyFile = SPIFFS.open("/history.dat", "r");
        if (!historyFile) {
            Serial.println("DEBUG: Failed to open history file for transfer.");
            sendErrorReport(0x04);
            isSendingHistoricData = false;
            return;
        }
    }
    if (!bleDeviceConnected) {
        historyFile.close();
        isSendingHistoricData = false;
        Serial.println("BLE disconnected during transfer. Aborting.");
        return;
    }
    const int MAX_POINTS_PER_PACKET = 2; // Reduced for MTU size safety
    uint8_t batchPacket[1 + MAX_POINTS_PER_PACKET * 8];
    uint8_t pointsInBatch = 0;
    int packetWriteIndex = 1;
    while (pointsInBatch < MAX_POINTS_PER_PACKET && historicDataIndexToSend < historyCount) {
        DataPoint dp;
        int startIdx = (historyIndex - historyCount + MAX_HISTORY) % MAX_HISTORY;
        int currentReadIdx = (startIdx + historicDataIndexToSend) % MAX_HISTORY;
        historyFile.seek(currentReadIdx * sizeof(DataPoint));
        historyFile.read((uint8_t*)&dp, sizeof(DataPoint));
        time_t timestamp = time(nullptr) - (historyCount - 1 - historicDataIndexToSend) * (historyRecordInterval / 1000);
        
        memcpy(&batchPacket[packetWriteIndex], &timestamp, 4);
        packetWriteIndex += 4;
        
        int16_t t_val = (int16_t)(dp.temp * 100);
        int16_t h_val = (int16_t)(dp.hum * 100);
        
        memcpy(&batchPacket[packetWriteIndex], &t_val, 2);
        packetWriteIndex += 2;
        memcpy(&batchPacket[packetWriteIndex], &h_val, 2);
        packetWriteIndex += 2;
        
        pointsInBatch++;
        historicDataIndexToSend++;
    }
    if (pointsInBatch > 0) {
        batchPacket[0] = CMD_REPORT_HISTORIC_POINT;
        pDataEventCharacteristic->setValue(batchPacket, 1 + pointsInBatch * 8);
        pDataEventCharacteristic->notify();
    }
    if (historicDataIndexToSend >= historyCount) {
        historyFile.close();
        sendHistoricDataEnd();
        isSendingHistoricData = false;
        unsigned long duration = millis() - historicDataStartTime;
        Serial.printf("Historic data transfer finished in %lu ms.\n", duration);
    }
}


void sendWifiStatusReport(uint8_t status) {
    if (!bleDeviceConnected || pDataEventCharacteristic == nullptr) return;
    uint8_t packet[2] = {CMD_REPORT_WIFI_STATUS, status};
    pDataEventCharacteristic->setValue(packet, 2);
    pDataEventCharacteristic->notify();
}

void sendTimeSyncAck() {
    if (!bleDeviceConnected) return;
    // Serial.println("DEBUG: Sending Time Sync ACK.");
    uint8_t packet[1] = {CMD_TIME_SYNC_ACK};
    pDataEventCharacteristic->setValue(packet, 1);
    pDataEventCharacteristic->notify();
}

void sendErrorReport(uint8_t errorCode) {
    if (!bleDeviceConnected) return;
    Serial.printf("DEBUG: Sending error report with code 0x%02X.\n", errorCode);
    uint8_t packet[2] = {CMD_ERROR, errorCode};
    pDataEventCharacteristic->setValue(packet, 2);
    pDataEventCharacteristic->notify();
}

void handleRealtimeData() {
    if (isRealtimeEnabled && bleDeviceConnected && (millis() - lastRealtimeSend > REALTIME_INTERVAL)) {
        lastRealtimeSend = millis();
        sendRealtimeSensorData();
    }
}
