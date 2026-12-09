# MacGamepad

Turn any Android device into a low-latency, hardware-level Bluetooth HID controller for macOS. No host-side configuration or client software required.

[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.0-blue.svg?style=flat-square&logo=kotlin)](https://kotlinlang.org)
[![Android API](https://img.shields.io/badge/Android%20API-28%2B-green.svg?style=flat-square&logo=android)](https://developer.android.com)
[![Platform](https://img.shields.io/badge/Platform-macOS-black.svg?style=flat-square&logo=apple)](https://apple.com)
[![License](https://img.shields.io/badge/License-MIT-purple.svg?style=flat-square)](LICENSE)

Unlike virtual gamepads that rely on Wi-Fi communication and desktop helper daemons, MacGamepad operates at the native hardware level. By leveraging the Android Bluetooth HID (Human Interface Device) profile, your phone broadcasts directly to your Mac as an official game controller, making it instantly compatible with macOS, Steam, Ryujinx, RetroArch, and native games.

---

## Core Features

* **Hardware-Level Emulation**: Registers directly with macOS as a standard Bluetooth controller. Supports three console profiles:
  * **Sony DualSense** (PS5 Wireless Controller) — Symmetric analogs, virtual touchpad interface.
  * **Xbox Wireless Controller** — Staggered analogs, standard face cluster.
  * **Nintendo Switch Pro Controller** — High-precision staggered analog layout with Switch-accurate mappings.
* **Interactive Layout Customizer**: Drag, scale, and reposition any control element (sticks, D-pads, shoulder triggers, and system buttons) directly on the screen. Coordinate states are stored independently per controller profile.
* **Low-Latency Input Calibration**:
  * Runs a highly responsive 125Hz report loop.
  * **Anti-Drift Release Bypass**: Real-time throttling prevents Bluetooth queue saturation, while critical "release" events (returning sticks to zero or releasing buttons) instantly bypass throttling gates.
* **Keyboard HID Mode**: Directly maps on-screen controls to Ryujinx and Astris default keyboard configurations.
* **Haptics**: Calibrate custom haptic feedback strength or receive vibration commands sent from the Mac host.

---

## Controller Profiles

| Emulated Profile | Layout Geometry | Buttons | Input Calibrations | Native Mapped Target |
| :--- | :--- | :---: | :---: | :--- |
| **Sony DualSense** | Symmetric | 16 | Touchpad (Click + Mouse Track) | PS Remote Play, Steam |
| **Xbox Wireless** | Staggered | 15 | Xbox Logo Guide Button | Native macOS Games |
| **Nintendo Switch** | Staggered | 15 | Dynamic layout translation | Ryujinx, Astris |

---

## Connection Flow

```mermaid
sequenceDiagram
    participant Phone as Android Device (MacGamepad)
    participant macOS as macOS Bluetooth Stack
    participant Game as Ryujinx / Steam / Native Games

    Note over Phone: Initialize HID Emulation
    Phone->>macOS: SDP Broadcast (HID Gamepad Subclass)
    Note over macOS: Mac detects "DualSense / Pro Controller"
    macOS->>Phone: L2CAP Connection Handshake (Control & Interrupt Channels)
    Phone->>macOS: Send High-Frequency HID Reports (125Hz)
    macOS->>Game: Route through macOS Game Controller Framework
```

---

## Technical Details

### SDP Descriptor Registration
MacGamepad registers one HID report descriptor with the Android Bluetooth stack: a keyboard (Report ID 1), a mouse (Report ID 2) and a gamepad (Report ID 3).

The gamepad report is laid out for the browser Gamepad API. Chrome on macOS gives a generic Bluetooth gamepad no vendor-specific mapping and builds the Gamepad object directly from HID usages (`axes[usage - 0x30]`, `buttons[button - 1]`), so the usages are chosen to land on the W3C "standard gamepad" indices:

| Bytes | Field | Gamepad API |
| :--- | :--- | :--- |
| 0-7 | Left X, Left Y, Right X, Right Y (int16, usages X, Y, Z, Rx) | `axes[0..3]` |
| 8-9 | L2, R2 analog (uint8, usages Ry, Rz) | `axes[4..5]` |
| 10-12 | 17 buttons in standard order, then 7 padding bits | `buttons[0..16]` |

```kotlin
// InputModel.kt: bit N is reported as HID button N+1, i.e. gamepad.buttons[N]
fun standardButtonBitmask(): Int {
    var mask = 0
    if (buttonA) mask = mask or (1 shl 0)
    // ... B, X, Y, L1, R1, L2, R2, Select, Start, L3, R3,
    // D-pad Up/Down/Left/Right (12-15), Home (16)
    return mask
}
```

The D-pad is reported as buttons 12-15 rather than a hat switch, because that is where browser games and SDL's Emscripten mapping look for it.

### Low-Latency Sender
All reports are sent from one dedicated thread. Touch input only stores the newest state and wakes that thread, so:
* the latest state is always delivered, including releases (sticks returning to center, buttons let go), so nothing stays "stuck";
* reports are spaced at least 8 ms apart (125 Hz max) so the Bluetooth queue never saturates;
* while idle, a keep-alive report is sent every 200 ms.

Joystick inputs undergo deadzone filtering and exponential response-curve scaling for precise aiming.

---

## Setup & Installation

### 1. Build and Install
```bash
git clone https://github.com/Raheedpasha10/Controller.git
cd Controller/android
./gradlew assembleDebug
```
Install the generated `app-debug.apk` directly on an Android 9+ device.

### 2. Pairing
1. Open the app and select your emulated profile.
2. Tap **Initialize**.
3. On your Mac, go to **System Settings > Bluetooth**, locate your phone under *Other Devices*, and pair.

### 3. Configuration
* Navigate to your emulator or game input settings (such as Ryujinx or Steam).
* The emulator will automatically detect your phone as a hardware gamepad (e.g. `DualSense Wireless Controller`).
* Bind the buttons accordingly.

---

## Troubleshooting

### Connection drop or timeout
Ensure your phone is not paired to other active hosts. Unpair the phone from your Mac's Bluetooth history and pair it again from scratch. Toggling the phone's Bluetooth on and off resolves transient HID service binding errors.

### Joystick deflection issues
Go to **Settings** in the app. Use the **Stick Sensitivity** slider to adjust amplification (50% to 200%), or increase the **Dead Zone** setting (5% to 35%) to filter out accidental drift or thumb jitter.

### Face buttons swapped (A/B)
Ryujinx and other Switch emulators expect the physical button layouts of a Switch controller. Ensure you are using the **Nintendo Switch Pro** profile. The A/B and X/Y layout mapping translation will route index outputs to default emulator layouts.

---

## License
This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.
