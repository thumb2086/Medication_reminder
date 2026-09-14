#pragma once

void runPOST();
void runServo(int angle);
void guideToSlot(int slot);
void serviceServo();
void playTickSound();
void playConfirmSound();
void updateSensorReadings();
void checkAlarm();
void handleAlarm();
void stopAlarm(bool doseTaken);
