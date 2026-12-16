package dev.padmapper.input

/**
 * Pure parser for DualShock 4 HID input reports. Layout follows the Linux kernel driver
 * drivers/hid/hid-playstation.c (struct dualshock4_input_report_common / _usb / _bt and
 * dualshock4_get_calibration_data()), so it is unit-testable on the JVM.
 *
 * Report layouts (offsets of the 32-byte "common" block):
 *   USB  report 0x01, 64 bytes: common starts at byte 1
 *   BT   report 0x11, 78 bytes: common starts at byte 3 (2 reserved bytes after the id)
 * common: x, y, rx, ry, buttons[3], z(L2), rz(R2), timestamp(le16, 5.33 us units),
 *         temperature, gyro[3] (le16: pitch, yaw, roll), accel[3] (le16), ...
 */
object Ds4ReportParser {
    const val SONY_VID = 0x054C
    val DS4_PIDS = setOf(0x05C4, 0x09CC, 0x0BA0) // v1, v2, USB wireless adapter

    const val USB_REPORT_ID = 0x01
    const val USB_REPORT_SIZE = 64
    const val BT_REPORT_ID = 0x11
    const val BT_REPORT_SIZE = 78

    const val FEATURE_CALIBRATION_USB = 0x02
    const val FEATURE_CALIBRATION_USB_SIZE = 37

    /** Gyro sensitivity in "units per deg/s" after calibration (kernel DS4_GYRO_RES_PER_DEG_S). */
    private const val GYRO_RES_PER_DEG_S = 1024
    /** Uncalibrated fallback: kernel DS4_GYRO_RANGE / S16_MAX -> about 16 raw units per deg/s. */
    private const val FALLBACK_NUMER = 2048 * GYRO_RES_PER_DEG_S
    private const val FALLBACK_DENOM = 32767

    /** Per-axis gyro calibration: dps = raw * numer / denom / 1024 (kernel uses bias = 0). */
    class GyroCalibration(val numer: IntArray, val denom: IntArray, val fromDevice: Boolean) {
        fun toDps(axis: Int, raw: Int): Float =
            raw.toFloat() * numer[axis].toFloat() / denom[axis].toFloat() / GYRO_RES_PER_DEG_S

        companion object {
            val DEFAULT = GyroCalibration(
                IntArray(3) { FALLBACK_NUMER }, IntArray(3) { FALLBACK_DENOM }, fromDevice = false,
            )
        }
    }

    /** Parsed report. Gyro raw values are kept so the caller can apply calibration. */
    class Report {
        var buttons = 0
        var lx = 0f; var ly = 0f; var rx = 0f; var ry = 0f
        var l2 = 0f; var r2 = 0f
        var timestamp = 0 // raw u16, 5.33 us units
        val gyroRaw = IntArray(3) // pitch, yaw, roll
        val accelRaw = IntArray(3)
        var hasMotion = false
    }

    /**
     * Parse [data] (first byte = report id, as read from the HID interrupt endpoint).
     * Returns false if the buffer is not a DS4 input report we understand.
     */
    fun parse(data: ByteArray, length: Int, out: Report): Boolean {
        if (length < 1) return false
        val base = when {
            data[0].toInt() == USB_REPORT_ID && length >= USB_REPORT_SIZE -> 1
            data[0].toInt() == BT_REPORT_ID && length >= BT_REPORT_SIZE -> 3
            // Bluetooth minimal report 0x01 (10 bytes): sticks/buttons/triggers only.
            data[0].toInt() == USB_REPORT_ID && length >= 10 -> {
                parseCommonButtons(data, 1, out)
                out.hasMotion = false
                return true
            }
            else -> return false
        }
        parseCommonButtons(data, base, out)
        out.timestamp = u16(data, base + 9)
        for (i in 0 until 3) {
            out.gyroRaw[i] = s16(data, base + 12 + i * 2)
            out.accelRaw[i] = s16(data, base + 18 + i * 2)
        }
        out.hasMotion = true
        return true
    }

    private fun parseCommonButtons(d: ByteArray, b: Int, out: Report) {
        out.lx = axis(d[b])
        out.ly = axis(d[b + 1])
        out.rx = axis(d[b + 2])
        out.ry = axis(d[b + 3])
        val b0 = d[b + 4].toInt() and 0xFF
        val b1 = d[b + 5].toInt() and 0xFF
        val b2 = d[b + 6].toInt() and 0xFF
        out.l2 = (d[b + 7].toInt() and 0xFF) / 255f
        out.r2 = (d[b + 8].toInt() and 0xFF) / 255f

        var m = 0
        when (b0 and 0x0F) { // hat: 0 = N, clockwise, 8 = released
            0 -> m = m or Button.DPAD_UP.mask
            1 -> m = m or Button.DPAD_UP.mask or Button.DPAD_RIGHT.mask
            2 -> m = m or Button.DPAD_RIGHT.mask
            3 -> m = m or Button.DPAD_DOWN.mask or Button.DPAD_RIGHT.mask
            4 -> m = m or Button.DPAD_DOWN.mask
            5 -> m = m or Button.DPAD_DOWN.mask or Button.DPAD_LEFT.mask
            6 -> m = m or Button.DPAD_LEFT.mask
            7 -> m = m or Button.DPAD_UP.mask or Button.DPAD_LEFT.mask
        }
        if ((b0 and 0x10) != 0) m = m or Button.SQUARE.mask
        if ((b0 and 0x20) != 0) m = m or Button.CROSS.mask
        if ((b0 and 0x40) != 0) m = m or Button.CIRCLE.mask
        if ((b0 and 0x80) != 0) m = m or Button.TRIANGLE.mask
        if ((b1 and 0x01) != 0) m = m or Button.L1.mask
        if ((b1 and 0x02) != 0) m = m or Button.R1.mask
        if ((b1 and 0x04) != 0) m = m or Button.L2.mask
        if ((b1 and 0x08) != 0) m = m or Button.R2.mask
        if ((b1 and 0x10) != 0) m = m or Button.SHARE.mask
        if ((b1 and 0x20) != 0) m = m or Button.OPTIONS.mask
        if ((b1 and 0x40) != 0) m = m or Button.L3.mask
        if ((b1 and 0x80) != 0) m = m or Button.R3.mask
        if ((b2 and 0x01) != 0) m = m or Button.PS.mask
        if ((b2 and 0x02) != 0) m = m or Button.TOUCHPAD.mask
        out.buttons = m
    }

    /**
     * Parse USB feature report 0x02 (37 bytes incl. report id) into gyro calibration.
     * Returns [GyroCalibration.DEFAULT] for missing/invalid data (clones often return zeros).
     */
    fun parseUsbCalibration(buf: ByteArray?, length: Int): GyroCalibration {
        if (buf == null || length < 23 || (buf[0].toInt() and 0xFF) != FEATURE_CALIBRATION_USB) {
            return GyroCalibration.DEFAULT
        }
        val pitchBias = s16(buf, 1); val yawBias = s16(buf, 3); val rollBias = s16(buf, 5)
        // USB layout: plus/minus pairs per axis (BT uses plus,plus,plus,minus,minus,minus).
        val pitchPlus = s16(buf, 7); val pitchMinus = s16(buf, 9)
        val yawPlus = s16(buf, 11); val yawMinus = s16(buf, 13)
        val rollPlus = s16(buf, 15); val rollMinus = s16(buf, 17)
        val speed2x = s16(buf, 19) + s16(buf, 21)
        val numerValue = speed2x * GYRO_RES_PER_DEG_S
        val denom = intArrayOf(
            kotlin.math.abs(pitchPlus - pitchBias) + kotlin.math.abs(pitchMinus - pitchBias),
            kotlin.math.abs(yawPlus - yawBias) + kotlin.math.abs(yawMinus - yawBias),
            kotlin.math.abs(rollPlus - rollBias) + kotlin.math.abs(rollMinus - rollBias),
        )
        val numer = IntArray(3) { numerValue }
        var fromDevice = true
        for (i in 0 until 3) {
            if (denom[i] == 0 || numer[i] <= 0) {
                numer[i] = FALLBACK_NUMER
                denom[i] = FALLBACK_DENOM
                fromDevice = false
            }
        }
        return GyroCalibration(numer, denom, fromDevice)
    }

    /** Microseconds between two raw u16 timestamps (5.33 us units), handling wrap-around. */
    fun timestampDeltaUs(prev: Int, now: Int): Int {
        val delta = (now - prev) and 0xFFFF
        return (delta * 16 + 1) / 3
    }

    private fun axis(b: Byte): Float = (((b.toInt() and 0xFF) - 128f) / 127.5f).coerceIn(-1f, 1f)

    private fun u16(d: ByteArray, i: Int): Int = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)

    private fun s16(d: ByteArray, i: Int): Int = u16(d, i).toShort().toInt()
}
