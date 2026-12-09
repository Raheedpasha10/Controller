package com.macgamepad.controller.bt

import com.macgamepad.controller.input.InputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks that the HID descriptor, the report sizes used when sending, and the
 * packed gamepad bytes all agree. A mismatch here makes macOS drop or misread
 * every report, so it is worth guarding.
 */
class HidDescriptorTest {

    private data class Field(val reportId: Int, val usagePage: Int, val usages: List<Int>,
                             val usageMin: Int?, val bitOffset: Int, val size: Int, val count: Int,
                             val constant: Boolean)

    /** Minimal HID descriptor parser: enough for input fields of this descriptor. */
    private fun parse(desc: ByteArray): Pair<Map<Int, Int>, List<Field>> {
        val bits = mutableMapOf<Int, Int>()
        val fields = mutableListOf<Field>()
        var i = 0
        var usagePage = 0; var reportId = 0; var size = 0; var count = 0
        val usages = mutableListOf<Int>(); var usageMin: Int? = null
        while (i < desc.size) {
            val prefix = desc[i].toInt() and 0xFF
            val len = when (prefix and 0x03) { 3 -> 4; else -> prefix and 0x03 }
            var data = 0
            for (b in 0 until len) data = data or ((desc[i + 1 + b].toInt() and 0xFF) shl (8 * b))
            when (prefix and 0xFC) {
                0x04 -> usagePage = data
                0x84 -> reportId = data
                0x74 -> size = data
                0x94 -> count = data
                0x08 -> usages.add(data)
                0x18 -> usageMin = data
                0x80 -> { // INPUT
                    val off = bits[reportId] ?: 0
                    fields.add(Field(reportId, usagePage, usages.toList(), usageMin, off, size, count, data and 1 == 1))
                    bits[reportId] = off + size * count
                    usages.clear(); usageMin = null
                }
                0xA0 -> { usages.clear(); usageMin = null } // COLLECTION consumes usage
            }
            i += 1 + len
        }
        return bits to fields
    }

    @Test
    fun inputReportSizesMatchDescriptor() {
        val (bits, _) = parse(KeyboardHidDescriptor.descriptor)
        assertEquals(KeyboardHidDescriptor.KEYBOARD_REPORT_SIZE * 8, bits[1])
        assertEquals(KeyboardHidDescriptor.MOUSE_REPORT_SIZE * 8, bits[2])
        assertEquals(KeyboardHidDescriptor.GAMEPAD_REPORT_SIZE * 8, bits[3])
    }

    @Test
    fun gamepadUsagesGiveStandardBrowserIndices() {
        val (_, fields) = parse(KeyboardHidDescriptor.descriptor)
        val pad = fields.filter { it.reportId == 3 && !it.constant }
        // Sticks: X, Y, Z, Rx -> Gamepad API axes 0..3, at bytes 0..7
        val sticks = pad[0]
        assertEquals(listOf(0x30, 0x31, 0x32, 0x33), sticks.usages)
        assertEquals(0, sticks.bitOffset); assertEquals(16, sticks.size); assertEquals(4, sticks.count)
        // Triggers: Ry, Rz -> axes 4, 5 at bytes 8, 9
        val triggers = pad[1]
        assertEquals(listOf(0x34, 0x35), triggers.usages)
        assertEquals(64, triggers.bitOffset)
        // Buttons 1..17 -> buttons[0..16] starting at byte 10
        val buttons = pad[2]
        assertEquals(0x09, buttons.usagePage); assertEquals(1, buttons.usageMin)
        assertEquals(17, buttons.count); assertEquals(80, buttons.bitOffset)
        // No hat switch: the D-pad lives on standard buttons 12..15
        assertTrue(pad.none { 0x39 in it.usages })
    }

    @Test
    fun packerLayoutMatchesDescriptor() {
        val packed = HidReportPacker().pack(
            InputState(leftStickX = 1f, leftStickY = -1f, rightStickX = 0.5f, rightStickY = 0f,
                leftTrigger = 1f, rightTrigger = 0f, buttonA = true, dpadRight = true, buttonHome = true)
        )
        assertEquals(KeyboardHidDescriptor.GAMEPAD_REPORT_SIZE, packed.size)
        fun s16(o: Int) = ((packed[o].toInt() and 0xFF) or (packed[o + 1].toInt() shl 8)).toShort().toInt()
        assertEquals(32767, s16(0)); assertEquals(-32767, s16(2)); assertEquals(16383, s16(4)); assertEquals(0, s16(6))
        assertEquals(255, packed[8].toInt() and 0xFF); assertEquals(0, packed[9].toInt())
        val buttons = (packed[10].toInt() and 0xFF) or ((packed[11].toInt() and 0xFF) shl 8) or
            ((packed[12].toInt() and 0xFF) shl 16)
        // A (0), L2 via analog trigger (6), D-Right (15), Home (16)
        assertEquals((1 shl 0) or (1 shl 6) or (1 shl 15) or (1 shl 16), buttons)
    }

    @Test
    fun buttonBitsFollowW3cStandardOrder() {
        val order = listOf<(InputState) -> InputState>(
            { it.copy(buttonA = true) }, { it.copy(buttonB = true) }, { it.copy(buttonX = true) },
            { it.copy(buttonY = true) }, { it.copy(buttonL1 = true) }, { it.copy(buttonR1 = true) },
            { it.copy(leftTrigger = 1f) }, { it.copy(rightTrigger = 1f) }, { it.copy(buttonSelect = true) },
            { it.copy(buttonStart = true) }, { it.copy(buttonL3 = true) }, { it.copy(buttonR3 = true) },
            { it.copy(dpadUp = true) }, { it.copy(dpadDown = true) }, { it.copy(dpadLeft = true) },
            { it.copy(dpadRight = true) }, { it.copy(buttonHome = true) }
        )
        order.forEachIndexed { index, press ->
            assertEquals("standard button $index", 1 shl index, press(InputState()).standardButtonBitmask())
        }
        assertEquals(0, InputState().standardButtonBitmask())
    }

    @Test
    fun nanAndOutOfRangeValuesAreClamped() {
        assertEquals(0.toShort(), HidReportPacker.floatToAxis16(Float.NaN))
        assertEquals(32767.toShort(), HidReportPacker.floatToAxis16(5f))
        assertEquals((-32767).toShort(), HidReportPacker.floatToAxis16(-5f))
        assertEquals(0.toByte(), HidReportPacker.floatToTrigger8(-1f))
    }
}
