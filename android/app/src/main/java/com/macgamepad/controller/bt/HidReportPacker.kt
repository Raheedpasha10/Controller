package com.macgamepad.controller.bt

import com.macgamepad.controller.input.InputState
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Packs an [InputState] into the 13-byte gamepad input report described in
 * [KeyboardHidDescriptor] (Report ID 3).
 *
 * Report layout (13 bytes, excluding report ID):
 *   Byte 0-1:   Left Stick X   (int16 LE)  -> Gamepad API axes[0]
 *   Byte 2-3:   Left Stick Y   (int16 LE)  -> axes[1]
 *   Byte 4-5:   Right Stick X  (int16 LE)  -> axes[2]
 *   Byte 6-7:   Right Stick Y  (int16 LE)  -> axes[3]
 *   Byte 8:     Left Trigger   (uint8)     -> axes[4]
 *   Byte 9:     Right Trigger  (uint8)     -> axes[5]
 *   Byte 10-12: 17 buttons (bits 0-16, LE) + 7 padding bits -> buttons[0..16]
 *
 * Not thread-safe: call from a single sender thread.
 */
class HidReportPacker {

    private val buffer = ByteBuffer.allocate(KeyboardHidDescriptor.GAMEPAD_REPORT_SIZE)
        .order(ByteOrder.LITTLE_ENDIAN)

    fun pack(state: InputState): ByteArray {
        buffer.clear()

        buffer.putShort(floatToAxis16(state.leftStickX))
        buffer.putShort(floatToAxis16(state.leftStickY))
        buffer.putShort(floatToAxis16(state.rightStickX))
        buffer.putShort(floatToAxis16(state.rightStickY))

        buffer.put(floatToTrigger8(state.leftTrigger))
        buffer.put(floatToTrigger8(state.rightTrigger))

        val buttons = state.standardButtonBitmask()
        buffer.put((buttons and 0xFF).toByte())
        buffer.put(((buttons shr 8) and 0xFF).toByte())
        buffer.put(((buttons shr 16) and 0x01).toByte())

        return buffer.array().copyOf()
    }

    companion object {
        /**
         * Convert a normalized float (-1.0 to 1.0) to a 16-bit signed axis value.
         * Clamps to [-32767, 32767] to match the descriptor's logical range.
         * NaN (should never happen) is treated as centered.
         */
        fun floatToAxis16(value: Float): Short {
            if (value.isNaN()) return 0
            val clamped = value.coerceIn(-1f, 1f)
            return (clamped * 32767f).toInt().toShort()
        }

        /** Convert a normalized float (0.0 to 1.0) to an 8-bit unsigned trigger value. */
        fun floatToTrigger8(value: Float): Byte {
            if (value.isNaN()) return 0
            val clamped = value.coerceIn(0f, 1f)
            return (clamped * 255f).toInt().toByte()
        }
    }
}
