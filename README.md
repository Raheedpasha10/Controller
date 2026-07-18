# MacGamepad

Turn your Android phone into a high-performance, low-latency Bluetooth HID game controller for macOS.

Unlike other solutions, **MacGamepad** requires no server or companion application to be installed on your Mac. By leveraging the native Android Bluetooth HID Device profile, your phone broadcasts directly to your Mac as an official gamepad, making it immediately compatible with macOS, Steam, Ryujinx, RetroArch, and other emulators.

---

## 🚀 Key Features

* **Native Bluetooth HID Emulation**: Registers directly with macOS as a standard Bluetooth gamepad. Supports emulation of three major profiles:
  * **Sony DualSense** (PS5 Wireless Controller)
  * **Xbox Wireless Controller**
  * **Nintendo Switch Pro Controller**
* **Fully Customizable Layout Editor**: Drag, scale, and reposition any control element (sticks, D-pad, face buttons, shoulder triggers, system buttons) to fit your hands. Customizations are saved **independently** per profile.
* **Low-Latency & Anti-Drift Calibrations**:
  * Employs up to 125Hz high-frequency report loop.
  * Real-time input throttling prevents Bluetooth transmission queue saturation.
  * **Zero-Latency Release Bypass**: Crucial stick/button release events bypass throttling gates to guarantee instantaneous return-to-center reports (zero stick drift).
* **Dual Output Modes**: Easily toggle between **Gamepad Mode** (native game controller output) and **Keyboard Mode** (direct keycode mappings designed for Ryujinx/Astris defaults).
* **Smart Storage Management**: Lightweight caching writes only non-default layout settings to disk. Real-time storage footprint is monitored inside the app's settings view.
* **Haptics & Vibration**: Calibrate haptic feedback strength or receive rumbling events sent back from your Mac.

---

## 🛠️ Getting Started

### Prerequisites
* An Android device running **Android 9 (API 28) or higher** with Bluetooth HID device support.
* A Mac running macOS.

### Installation & Run
1. Clone this repository:
   ```bash
   git clone https://github.com/Raheedpasha10/Controller.git
   ```
2. Open the project in **Android Studio**.
3. Sync Gradle and run the `:app:assembleDebug` task, or deploy directly to your connected Android device.

### How to Connect
1. Launch the **MacGamepad** app on your phone.
2. Tap **Initialize Controller** to start broadcasting the emulated Bluetooth profile.
3. On your Mac, go to **System Settings > Bluetooth**.
4. Locate your phone under *Other Devices* and click **Connect**.
5. Once connected, the app status changes to **Connected** and unlocks the game controller screen.
6. Open your game or emulator (such as Steam or Ryujinx) and bind the inputs.

---

## 📁 Technical Architecture

```
android/app/src/main/java/com/macgamepad/controller/
├── bt/                 # Bluetooth HID Service, descriptors & packet formatting
├── input/              # Canonical input state model and bitmask packing
└── ui/
    ├── components/     # High-fidelity custom canvas-drawn joysticks & buttons
    ├── screens/        # Connection, Dashboard, Profile, Settings & Gamepad views
    └── theme/          # Premium color system and tokens
```

* **`BluetoothGamepadService`**: Handles the low-level Bluetooth L2CAP handshake, registers the custom HID report descriptors with the Android Bluetooth stack, and manages connection hooks.
* **`VirtualStick`**: A custom responsive joystick component that maps multi-touch coordinates to normalized `[-1.0, 1.0]` vectors using console-grade deadzone thresholds and exponential deflection curves.
* **`DraggableLayoutElement`**: A layout utility wrapper that intercepts gesture gestures (dragging and pinching) to dynamically customize UI positions and scales in edit mode.

---

## 📄 License
This project is licensed under the MIT License - see the LICENSE file for details.
