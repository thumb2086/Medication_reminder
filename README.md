# Medication Reminder App (藥到叮嚀)

A smart medication reminder application integrated with an ESP32-based smart pillbox. It helps users track their medication schedule, monitors environmental conditions, and ensures timely intake through a combination of mobile notifications and hardware alerts.

[![Android CI/CD](https://github.com/thumb2086/Medication_reminder/actions/workflows/android-cicd.yml/badge.svg)](https://github.com/thumb2086/Medication_reminder/actions/workflows/android-cicd.yml)

## Features

*   **Smart Reminders:** customizable medication schedules with frequency and time settings.
*   **Medication Inventory Management & Refill Reminders:** Track medication stock levels and receive timely notifications when supplies run low, ensuring you never run out.
*   **Detailed Medication Reports:** Generate comprehensive medication reports with compliance rates, visualized through interactive charts for weekly, monthly, or quarterly periods.
*   **Hardware Integration:** seamless connection with an ESP32 smart pillbox via Bluetooth Low Energy (BLE).
*   **Hardware-Confirmed Intake:** When the pillbox alarm rings, confirm your dose simply by pressing the physical button on the box. The signal is sent back to the app via BLE, automatically updating your pill inventory and medication log without touching your phone.
*   **Smart Pillbox Guidance:** Remotely guide the pillbox to rotate to the correct compartment by selecting a medication in the app. The corresponding LED will light up, providing clear visual guidance for pill retrieval.
*   **Real-time Monitoring:** displays real-time temperature and humidity data from the pillbox sensors.
*   **Adherence Tracking:** Visualizes medication history with multi-status indicators and calculates a 30-day compliance rate.
    *   **Green Dot:** All doses taken as scheduled.
    *   **Yellow Dot:** Partially taken (missed some doses).
    *   **Red Dot:** No doses taken on a scheduled day.
*   **Font Size Adjustment:** Users can choose between Small, Medium, and Large font sizes in the settings menu to improve readability. The app theme updates instantly to reflect the chosen size.
*   **Character Themes:** Choose between "Kuromi", "Chibi Maruko-chan", "Crayon Shin-chan", and "Doraemon" themes for a personalized experience.
*   **Unified UI:** Consistent button styles across the app for a more cohesive user experience.
*   **Engineering Mode:** toggle hardware engineering mode directly from the app for diagnostics.
*   **Wi-Fi Configuration:** Configure the ESP32's Wi-Fi credentials directly from the app via BLE. The interface is now enhanced with Material Design visuals, input validation, and clear instructions.
*   **Alarm System:** Set up to 8 independent compartment alarms on the ESP32 pillbox for standalone reminders. Android also schedules every dose time independently.
*   **Per-dose state tracking:** Each Android dose has its own alarm/notification identity. The notification supports **Taken** and **Snooze 10 minutes**, while missed-dose checks, inventory updates, and taken records are kept idempotent.
*   **Room-backed persistence:** Medication CRUD, stock, taken history, reports, widgets, and boot-time alarm restoration use Room as the source of truth. Legacy SharedPreferences data is migrated safely on first start.
*   **Reliable BLE transport:** GATT writes are serialized behind one command queue, notifications must be ready before commands are sent, and command/notification setup timeouts trigger cleanup and reconnect handling. BLE OTA streams one 16-byte chunk only after the preceding write callback succeeds.
*   **Interactive Charts:** View temperature and humidity trends with interactive line charts, supporting pan, zoom, and data point inspection.
*   **In-App Updates:** Automatically checks for updates from GitHub Releases.
    *   **Selectable Channels:** Users can choose between **Stable**, **Dev**, or browse **Active Development Branches** directly in the App Settings.
    *   **Cross-Channel Switching:** Freely switch between channels (e.g., from Dev to Stable) to install the latest build of that branch.
    *   **Smart Default Channel:** The app automatically sets the default update channel based on the installed build's type.
        *   **Stable Builds:** Default to `Main` channel.
        *   **Dev Builds:** Default to `Dev` channel.
        *   **Feature Builds:** Default to the specific feature branch channel (e.g., `feat-new-ui`).
    *   **Dynamic Update Checks:** The app intelligently fetches the latest build for the selected channel (e.g., `update_dev.json`, `update_nightly.json`).
    *   **Safety Checks:** Detects if an update belongs to a different channel (Application ID) and warns the user that a separate app instance will be installed instead of an in-place update.
    *   **Stable:** Official releases from the `main` branch.
    *   **Dev:** Cutting-edge builds from the `dev` branch.
    *   **Dynamic Branch Discovery:** The app queries GitHub Releases to find available active branches, allowing you to test specific feature branches easily.
    *   **Dead Channel Warning:** Automatically detects if the currently selected feature branch has been deleted or is no longer maintained, prompting the user to switch channels.
*   **Robust Update Installation:** Smart handling of APK downloads with automatic fallback mechanisms to ensure successful installation on various Android versions (including Android 13+).
*   **Multi-Channel CI/CD:** Supports dynamic "Feature Branch" releases. Every branch gets its own update channel (e.g., `feat-new-ui`), allowing parallel testing without interference.

## ESP32 Firmware

The ESP32 firmware is designed for a modular and maintainable architecture, with all major components separated into individual files in the `esp32/src/` directory. Wi-Fi credentials are provisioned through the app; `OPENWEATHER_API_KEY` and `OTA_PASSWORD` must be supplied as private build flags when those optional services are needed. The current target is an ESP32-C6 board.

### Core Modules
*   **`esp32.ino`**: The Arduino sketch entry point and main event loop.
*   **`ble_handler`**: Manages BLE services, commands, notifications, alarm configuration, and BLE OTA reception.
*   **`display`**: Handles OLED drawing and UI logic.
*   **`hardware`**: Controls the motor, buzzer, sensors, alarm state, and LED strip. Servo control uses the native **ESP32 LEDC** peripheral for ESP32-C6 compatibility.
*   **`input`**: Manages the rotary encoder and physical buttons.
*   **`storage`**: Handles flash storage operations (SPIFFS and Preferences), including the environmental history ring buffer.
*   **`wifi_ota`**: Manages Wi-Fi connectivity, asynchronous NTP setup, bounded weather requests, and Wi-Fi OTA updates.
*   **`config.h`**: Centralized constants, pin definitions, protocol opcodes, and build-flag defaults.
*   **`globals.h`**: Global variable declarations shared by the modules.

### Runtime behavior and alarm responsiveness

The reminder path is deliberately isolated from the slower services in the main loop:

* `checkAlarm()` and `handleAlarm()` run before sensor, history, weather, display, and input work. While `isAlarmRinging` is true, the loop returns immediately after alarm handling.
* Alarm LEDs and tones are updated incrementally; they are not redrawn on every loop iteration.
* NTP uses `configTime()` without waiting for a multi-second `getLocalTime()` timeout. The alarm check skips until the clock is valid.
* Weather requests are rate-limited and have connection/read timeouts. They are not started while a reminder is active.
* History transfer is sent in small batches, and BLE command writes are checked for valid lengths before parsing.

During an active reminder, those slower services are not entered at all. Outside the alarm window, network operations are bounded by timeouts and history work is incremental; changes to the BLE command path should preserve this separation.

### Pinout Configuration (`config.h`)

The firmware is configured with a specific pinout for ESP32-C6 boards. **Warning:** Using pins reserved for the internal flash memory (like GPIO 6-11) or other dedicated functions (like USB on GPIO 12/13) will cause the device to crash. The default configuration uses safe, tested pins.

| Function | Pin | Notes |
| :--- | :---: | :--- |
| I2C SDA | 22 | For OLED Display |
| I2C SCL | 21 | For OLED Display |
| Encoder A | 19 | Rotary Encoder |
| Encoder B | 18 | Rotary Encoder |
| Encoder Push | 20 | Rotary Encoder Button |
| Confirm Button | 23 | |
| Back Button | 2 | Right Side Pin |
| DHT Sensor | 1 | Left Side Pin, DHT11 Temp/Humid |
| Buzzer 1 | 4 | Left Side Pin |
| Buzzer 2 | 5 | Left Side Pin |
| Servo Motor | 0 | ESP32-C6 compatible (LEDC) |
| WS2812 LED Strip| 15 | |

## Bluetooth Low Energy Protocol

The communication between the App and the ESP32 Smart Pillbox relies on a custom binary protocol over BLE UART Service.

**Service UUID:** `4fafc201-1fb5-459e-8fcc-c5c9c331914b`
**TX Characteristic (Write):** `beb5483e-36e1-4688-b7f5-ea07361b26a8`
**RX Characteristic (Notify):** `c8c7c599-809c-43a5-b825-1038aa349e5d`

### Command Reference (App -> ESP32)

| Command Name | OpCode | Parameters | Description |
| :--- | :---: | :--- | :--- |
| **Get Protocol Version** | `0x01` | None | Requests the device protocol version (Returns `0x71`). |
| **Sync Time** | `0x11` | `Year(1B)`, `Month(1B)`, `Day(1B)`, `Hour(1B)`, `Min(1B)`, `Sec(1B)` | Syncs RTC time. Year is relative to 2000 (e.g., 24 for 2024). |
| **Set Wi-Fi** | `0x12` | `LenSSID(1B)`, `SSID(...)`, `LenPass(1B)`, `Password(...)` | Sends Wi-Fi credentials to the device. |
| **Set Engineering Mode** | `0x13` | `Enable(1B)` | `0x01`: Enable, `0x00`: Disable. |
| **Get Eng. Mode Status** | `0x14` | None | Queries if Engineering Mode is active (Returns `0x83`). |
| **Get Status** | `0x20` | None | Requests current medication status (Returns `0x80`). |
| **Get Env Data** | `0x30` | None | Single request for current temperature/humidity (Returns `0x90`). |
| **Get Historic Data** | `0x31` | None | Requests stored environmental history (Returns series of `0x91`, ends with `0x92`). |
| **Subscribe Realtime** | `0x32` | None | Enables automatic pushing of environmental data. |
| **Unsubscribe Realtime** | `0x33` | None | Disables automatic environmental data notifications. |
| **Set Alarm** | `0x41` | `Slot(1B)`, `Hour(1B)`, `Minute(1B)`, `Enable(1B)` | Sets one compartment alarm. `Slot`: 1-8, `Hour`: 0-23, `Minute`: 0-59, `Enable`: 1/0. The complete packet is 5 bytes including the opcode. |
| **Guide Pillbox** | `0x42` | `Slot(1B)` | Rotates the pillbox to the specified slot (1-8). |
| **OTA Start** | `0x50` | `ImageSize(4B, little-endian)` | Starts a BLE firmware update. The complete packet is 5 bytes. |
| **OTA Data** | `0x51` | `FirmwareBytes(1-16B)` | App sends one chunk at a time. The next chunk is sent only after the previous GATT write succeeds. |
| **OTA End** | `0x52` | None | Verifies the declared image size, completes the update, and reboots the ESP32. |

### Response Reference (ESP32 -> App)

| Response Name | OpCode | Data Payload | Description |
| :--- | :---: | :--- | :--- |
| **Protocol Report** | `0x71` | `Version(1B)` | Reports protocol version (e.g., `0x03`). |
| **Status Report** | `0x80` | `SlotMask(1B)` | Bitmask of medication slots status. |
| **Medication Taken** | `0x81` | `SlotID(1B)` | Triggered by the physical pillbox button to report a dose was taken. |
| **Time Sync Ack** | `0x82` | None | Acknowledges time synchronization. |
| **Eng. Mode Report** | `0x83` | `Status(1B)` | `0x01`: Enabled, `0x00`: Disabled. |
| **Wi-Fi Status** | `0x84` | `Status(1B)` | `0x00`: Connecting, `0x01`: Connected, `0x02`: Failed. |
| **Env Data** | `0x90` | `Temp(2B)`, `Hum(2B)` | Real-time sensor data. Values are signed little-endian `Short` values multiplied by 100. |
| **Historic Data** | `0x91` | `Timestamp(4B)`, `Temp(2B)`, `Hum(2B)` | One or more records. Each record is 8 bytes: timestamp is little-endian seconds, temperature/humidity are signed little-endian `Short` values multiplied by 100. |
| **Sync Complete** | `0x92` | None | Indicates end of historic data transmission. |
| **Error Report** | `0xEE` | `ErrorCode(1B)` | `0x02`: Sensor Error, `0x03`: Wrong/unknown command, `0x04`: Storage/update access error, `0x05`: Invalid packet length or value. |

## Bluetooth Protocol Versioning

The app requests the protocol version immediately after notifications are enabled. The current firmware reports **version 3**.

*   **Version 1:** Legacy history response with one 8-byte record in each `0x91` notification.
*   **Version 2:** Batch history response with up to five 8-byte records per `0x91` notification.
*   **Version 3:** Adds the slot-based alarm packet (`0x41`) and the current alarm-compatible firmware behavior.
*   **Current extensions:** Wi-Fi state reporting (`0x84`) and BLE OTA (`0x50`-`0x52`) are documented above and must remain length-compatible with the current firmware.

When changing a packet layout, update both `BluetoothLeManager.kt` and `esp32/src/ble_handler.cpp` together. Slots are always **1 through 8**; slot zero is invalid.

## Getting Started

### Android application

1. **Clone the repository:** `git clone https://github.com/thumb2086/Medication_reminder.git`
2. **Open in Android Studio:** Android Studio Ladybug (2024.2.1) or later is recommended.
3. **Use JDK 17:** The GitHub Actions build uses Temurin JDK 17. The Android module targets API 36 and supports Android 10/API 29 and later.
4. **Build locally:**
   ```bash
   chmod +x gradlew
   ./gradlew assembleDebug
   ```
5. **Run on hardware:** Install on an Android device with BLE support. Android 12+ requires runtime Bluetooth Scan/Connect permission; Android 13+ also requires notification permission. Exact alarms are optional because the app falls back to an inexact idle-compatible alarm.

### ESP32 firmware

Open `esp32/esp32.ino` with Arduino IDE/CLI configured for the target ESP32-C6 board, then install the libraries used by the includes (`U8g2`, `AiEsp32RotaryEncoder`, `DHT`, ESP32 BLE/Wi-Fi/OTA support, and `Adafruit NeoPixel`). Supply secrets privately rather than committing them:

```text
-DOPENWEATHER_API_KEY="your-key" -DOTA_PASSWORD="your-password"
```

Provision Wi-Fi from the Android app over BLE. Do not put Wi-Fi credentials, API keys, or OTA passwords in source control.

## CI/CD & Versioning

This project uses GitHub Actions for continuous integration and automated version management.

*   **Stable Releases:** Triggered by pushing a tag starting with `v` (for example, `v1.2.0`). Creates a permanent release on the `main` channel.
*   **Feature/Dev Releases:** Triggered by pushing to `dev`, `fix-*`, or `feat-*` branches.
    *   Generates a dedicated update channel for that branch (e.g., `update_feat_login.json`).
    *   Builds an APK with a corresponding version name.
    *   Testers installing the APK from a specific branch will only receive updates for that branch.
*   **Unified Naming:** All artifacts (APK) and version names now strictly follow the `X.Y.Z-channel-count` format (e.g., `1.2.1-dev-255`) to eliminate spaces and special characters, ensuring consistent behavior across different environments.
*   **Branch Cleanup:** When a branch is deleted, the corresponding nightly release and tag are automatically removed to keep the release list clean. Manual cleanup is also supported via GitHub Actions workflow dispatch.
*   **Versioning:** The `versionCode` corresponds to the **Git Commit Count** to ensure strict consistency between the Android Build and CI Artifacts. The `versionName` follows the `1.2.1-dev-260` format.
*   **Release Naming:** Nightly releases now use a clearer title format: `<Branch> | <VersionName>` (e.g., `feat-ui | 1.2.0-nightly-205`) to easily identify the source branch and version details.
*   **Dynamic Base Version:** CI/CD automatically detects the latest Git Tag (e.g., `v1.2.1`) as the base version for all subsequent nightly builds, ensuring the version name always reflects the latest stable milestone (e.g., `1.2.1-nightly-xxx`).
*   **Deployment Concurrency:** Implemented concurrency control to prevent conflicting deployments on `gh-pages` by automatically cancelling outdated workflows on the same branch.

## License

[MIT License](LICENSE)

---

## Project Structure

This project consists of two main parts: the Android application (`app/`) and the ESP32 firmware (`esp32/`).

#### Android Application (`app/`)

-   **`app/src/main/AndroidManifest.xml`**: Defines the application's core properties, permissions, and components (activities, services, receivers).
-   **`app/src/main/java/com/example/medicationreminderapp/`**: Contains the Kotlin source code for the Android application, organized into several sub-packages and top-level files:
    -   **`di/`**: Dependency Injection setup (using Hilt).
        -   `AppModule.kt`: Defines modules for providing dependencies across the application.
    -   **`ui/`**: UI-related components, primarily Fragments and ViewModels.
        -   `LogFragment.kt`: Displays application logs.
        -   `MainViewModel.kt`: ViewModel for `MainActivity`, managing UI-related data and logic.
        -   `ReminderFragment.kt`: Fragment for displaying medication reminders.
        -   `ViewPagerAdapter.kt`: Adapter for managing fragments in a ViewPager.
        -   `EnvironmentFragment.kt`: Displays real-time environmental data from the ESP32.
    -   **`adapter/`**: Adapters for RecyclerViews and other list-based UI components.
        -   `MedicationListAdapter.kt`: Adapter for displaying the list of medications.
    -   **`util/`**: Utility classes for various helper functions.
        -   `UpdateManager.kt`: Handles in-app update logic, including fetching and installing updates.
        -   `SingleLiveEvent.kt`: A custom LiveData implementation for one-time events.
    -   **`Medication.kt`**: Data class representing a medication.
    -   **`BaseActivity.kt`**: A base Activity class providing common functionality (e.g., theme application, font size adjustment).
    -   **`BootReceiver.kt`**: BroadcastReceiver that re-schedules alarms after device reboot.
    -   **`MainActivity.kt`**: The main entry point of the application, hosting various fragments and managing overall UI flow.
    -   **`AlarmReceiver.kt`**: BroadcastReceiver for handling scheduled medication alarms.
    -   **`AppRepository.kt`**: The Room-backed data repository, migration boundary, inventory/history source of truth, and widget/report refresh coordinator.
    -   **`data/database/`**: Room database, medication DAO, and taken-record DAO/entities.
    -   **`AlarmScheduler.kt`**: Manages per-dose scheduling and canceling of medication alarms.
    -   **`SnoozeReceiver.kt`**: BroadcastReceiver for handling the ten-minute snooze action without creating a new dose identity.
    -   **`MissedDoseCheckReceiver.kt`**: Checks an unresolved dose window and optionally forwards a missed-dose SMS.
    -   **`HistoryFragment.kt`**: Displays the user's medication intake history.
    -   **`SensorDataPoint.kt`**: Data class for environmental sensor readings (temperature, humidity, timestamp).
    -   **`SettingsFragment.kt`**: Displays and manages application settings (e.g., theme, language, update channel).
    -   **`BluetoothLeManager.kt`**: Manages Bluetooth Low Energy (BLE) communication with the ESP32 smart pillbox.
    -   **`WiFiConfigFragment.kt`**: Fragment for configuring Wi-Fi settings on the ESP32 device.
    -   **`ImagePickerPreference.kt`**: Custom Preference class for selecting images in settings.
    -   **`MedicationListFragment.kt`**: Fragment for displaying and managing the list of medications.
    -   **`MedicationTakenReceiver.kt`**: BroadcastReceiver for notification acknowledgements and shared idempotent dose processing.
    -   **`widget/`**: App widget provider and WorkManager refresh worker, both reading current data from Room.
    -   **`ReminderSettingsFragment.kt`**: Fragment for configuring specific reminder settings.
    -   **`MedicationReminderApplication.kt`**: Custom `Application` class, primarily used for Hilt initialization and global application setup.
-   **`app/src/main/res/`**: Contains all application resources (layouts, drawables, values, etc.).
    -   **`drawable/`**: Drawable resources (icons, images, XML drawables).
    -   **`layout/`**: XML layout files for activities, fragments, and list items.
    -   **`menu/`**: XML files defining application menus.
    -   **`xml/`**: XML files for preferences and other configurations (e.g., `preferences.xml`).
    -   **`values/`**: Default string, color, style, and theme definitions.
    -   **`values-en/`**: English translations for strings.
    -   **`values-night/`**: Resources specific to dark theme mode.
    -   **`mipmap-*/`**: Launcher icons for different densities.

#### ESP32 Firmware (`esp32/`)

-   **`esp32/src/`**: Contains the C++ source code for the ESP32 firmware, organized into modular components.
    -   **`esp32.ino`**: The main entry point of the ESP32 program, coordinating the other modules.
    -   **`ble_handler.cpp/.h`**: Manages Bluetooth Low Energy (BLE) communication.
    -   **`display.cpp/.h`**: Handles OLED display drawing and UI logic.
    -   **`hardware.cpp/.h`**: Controls hardware peripherals (motor, buzzer, sensors).
    -   **`input.cpp/.h`**: Manages user input from the rotary encoder and buttons.
    -   **`storage.cpp/.h`**: Handles persistent storage operations (SPIFFS, Preferences).
    -   **`wifi_ota.cpp/.h`**: Manages Wi-Fi connectivity, NTP synchronization, and Over-The-Air (OTA) updates.
    -   **`config.h`**: Centralized header for hardware pin definitions, constants, and other configurations.
    -   **`globals.h`**: Header for global variable declarations.

## Character Pack Publishing Workflow

This app supports dynamic character pack updates (images, themes) from this repository, allowing new characters to be released without requiring an app update.

1.  **Upload Image Assets**
    Upload the new character image (e.g., `snoopy.png`) to the `app/src/main/res/drawable-nodpi/` directory.

2.  **Modify `characters.json`**
    Edit the `characters.json` file in the root of this repository to add a new JSON object for the new character. Each object must contain the following fields:
    *   `id`: A unique identifier for the character (string, alphanumeric and underscores only).
    *   `name`: The display name of the character in the app.
    *   `imageResName`: The full filename of the image (e.g., `snoopy.png`).
    *   `imageUrl`: The **Raw URL** of the image on GitHub.

    **How to get the Raw URL:**
    a. Click on the uploaded image file in the GitHub repository.
    b. Click the **"Raw"** button.
    c. Copy the full URL from your browser's address bar.

    **Example:**
    ```json
    [
      {
        "id": "kuromi",
        "name": "Kuromi",
        "imageResName": "kuromi.png",
        "imageUrl": "https://raw.githubusercontent.com/thumb2086/Medication_reminder/main/app/src/main/res/drawable-nodpi/kuromi.png"
      },
      {
        "id": "snoopy",
        "name": "Snoopy",
        "imageResName": "snoopy.png",
        "imageUrl": "https://raw.githubusercontent.com/thumb2086/Medication_reminder/main/app/src/main/res/drawable-nodpi/snoopy.png"
      }
    ]
    ```

3.  **Commit & Push**
    Commit and push the modified `characters.json` and the new image assets to the `main` branch.

Once completed, installed apps will automatically check for and download the new character pack on their next launch, making the new character available in the settings.
