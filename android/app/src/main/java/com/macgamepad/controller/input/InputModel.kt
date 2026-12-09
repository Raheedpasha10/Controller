package com.macgamepad.controller.input

/**
 * Universal input state — the canonical representation of all controller inputs.
 *
 * Every controller profile (PS5, Xbox, Switch, generic) maps its touch events
 * into this same model. The BT HID service reads from this to build HID reports.
 *
 * All values are normalized:
 * - Sticks: Float -1.0 to 1.0 (0.0 = centered)
 * - Triggers: Float 0.0 to 1.0 (0.0 = released, 1.0 = fully pressed)
 * - Buttons: Boolean
 * - D-pad: Enum direction
 */
data class InputState(
    // Left analog stick
    val leftStickX: Float = 0f,
    val leftStickY: Float = 0f,

    // Right analog stick
    val rightStickX: Float = 0f,
    val rightStickY: Float = 0f,

    // D-pad
    val dpadUp: Boolean = false,
    val dpadDown: Boolean = false,
    val dpadLeft: Boolean = false,
    val dpadRight: Boolean = false,

    // Face buttons
    val buttonA: Boolean = false,
    val buttonB: Boolean = false,
    val buttonX: Boolean = false,
    val buttonY: Boolean = false,

    // Shoulder buttons
    val buttonL1: Boolean = false,
    val buttonR1: Boolean = false,

    // Triggers (analog)
    val leftTrigger: Float = 0f,
    val rightTrigger: Float = 0f,

    // Stick clicks
    val buttonL3: Boolean = false,
    val buttonR3: Boolean = false,

    // System buttons
    val buttonStart: Boolean = false,
    val buttonSelect: Boolean = false,
    val buttonHome: Boolean = false,
    val buttonCapture: Boolean = false,
) {
    /**
     * Packs the buttons into a bitmask whose bit order matches the W3C
     * "standard gamepad" button indices. Chrome on macOS exposes HID button N
     * as `gamepad.buttons[N - 1]`, so with this order browser games (and SDL's
     * Emscripten default mapping) see A/B/X/Y, bumpers, triggers, Back/Start,
     * stick clicks, D-pad and Home at the indices they expect.
     *
     * Bit 0 A, 1 B, 2 X, 3 Y, 4 L1, 5 R1, 6 L2, 7 R2, 8 Select/Back, 9 Start,
     * 10 L3, 11 R3, 12 D-Up, 13 D-Down, 14 D-Left, 15 D-Right, 16 Home.
     * Capture has no standard index and is not reported.
     */
    fun standardButtonBitmask(): Int {
        var mask = 0
        if (buttonA) mask = mask or (1 shl 0)
        if (buttonB) mask = mask or (1 shl 1)
        if (buttonX) mask = mask or (1 shl 2)
        if (buttonY) mask = mask or (1 shl 3)
        if (buttonL1) mask = mask or (1 shl 4)
        if (buttonR1) mask = mask or (1 shl 5)
        if (leftTrigger > TRIGGER_PRESS_THRESHOLD) mask = mask or (1 shl 6)
        if (rightTrigger > TRIGGER_PRESS_THRESHOLD) mask = mask or (1 shl 7)
        if (buttonSelect) mask = mask or (1 shl 8)
        if (buttonStart) mask = mask or (1 shl 9)
        if (buttonL3) mask = mask or (1 shl 10)
        if (buttonR3) mask = mask or (1 shl 11)
        if (dpadUp) mask = mask or (1 shl 12)
        if (dpadDown) mask = mask or (1 shl 13)
        if (dpadLeft) mask = mask or (1 shl 14)
        if (dpadRight) mask = mask or (1 shl 15)
        if (buttonHome) mask = mask or (1 shl 16)
        return mask
    }

    companion object {
        /** Analog trigger value above which the digital trigger button reads as pressed. */
        const val TRIGGER_PRESS_THRESHOLD = 0.1f
    }
}
