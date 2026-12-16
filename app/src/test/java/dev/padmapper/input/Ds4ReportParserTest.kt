package dev.padmapper.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ds4ReportParserTest {

    private fun usbReport(): ByteArray {
        val r = ByteArray(64)
        r[0] = 0x01
        r[1] = 0x00.toByte()   // LX full left
        r[2] = 0xFF.toByte()   // LY full down
        r[3] = 0x80.toByte()   // RX centre
        r[4] = 0x80.toByte()   // RY centre
        r[5] = (0x20 or 0x02).toByte() // CROSS + hat 2 (right)
        r[6] = (0x01 or 0x08).toByte() // L1 + R2
        r[7] = 0x01            // PS
        r[8] = 0x00            // L2 analog
        r[9] = 0xFF.toByte()   // R2 analog
        r[10] = 0x34; r[11] = 0x12 // timestamp 0x1234
        // gyro pitch = 16, yaw = -32, roll = 0 (little endian int16)
        r[13] = 16; r[14] = 0
        r[15] = (-32 and 0xFF).toByte(); r[16] = 0xFF.toByte()
        return r
    }

    @Test
    fun parsesUsbReport() {
        val out = Ds4ReportParser.Report()
        assertTrue(Ds4ReportParser.parse(usbReport(), 64, out))
        assertEquals(-1f, out.lx, 0.01f)
        assertEquals(1f, out.ly, 0.01f)
        assertEquals(0f, out.rx, 0.01f)
        assertEquals(1f, out.r2, 0.001f)
        val expected = Button.CROSS.mask or Button.DPAD_RIGHT.mask or Button.L1.mask or Button.R2.mask or Button.PS.mask
        assertEquals(expected, out.buttons)
        assertEquals(0x1234, out.timestamp)
        assertEquals(16, out.gyroRaw[0])
        assertEquals(-32, out.gyroRaw[1])
        assertTrue(out.hasMotion)
    }

    @Test
    fun parsesBluetoothFullReportWithOffset() {
        val usb = usbReport()
        val bt = ByteArray(78)
        bt[0] = 0x11
        System.arraycopy(usb, 1, bt, 3, 32)
        val out = Ds4ReportParser.Report()
        assertTrue(Ds4ReportParser.parse(bt, 78, out))
        assertEquals(-32, out.gyroRaw[1])
        assertEquals(Button.CROSS.mask, out.buttons and Button.CROSS.mask)
    }

    @Test
    fun rejectsUnknownReports() {
        assertFalse(Ds4ReportParser.parse(ByteArray(64).also { it[0] = 0x05 }, 64, Ds4ReportParser.Report()))
    }

    @Test
    fun defaultCalibrationIsAboutSixteenUnitsPerDegree() {
        val dps = Ds4ReportParser.GyroCalibration.DEFAULT.toDps(0, 16)
        assertEquals(1f, dps, 0.01f)
    }

    @Test
    fun usbCalibrationFollowsKernelFormula() {
        val b = ByteArray(37)
        b[0] = 0x02
        fun put(i: Int, v: Int) { b[i] = (v and 0xFF).toByte(); b[i + 1] = ((v shr 8) and 0xFF).toByte() }
        put(1, 0); put(3, 0); put(5, 0)                 // biases
        put(7, 8000); put(9, -8000)                     // pitch +/-
        put(11, 8000); put(13, -8000)                   // yaw +/-
        put(15, 8000); put(17, -8000)                   // roll +/-
        put(19, 540); put(21, 540)                      // speed +/- (deg/s)
        val cal = Ds4ReportParser.parseUsbCalibration(b, 37)
        assertTrue(cal.fromDevice)
        // dps = raw * (2*540*1024) / 16000 / 1024 = raw * 0.0675
        assertEquals(540f, cal.toDps(1, 8000), 0.5f)
    }

    @Test
    fun timestampWraps() {
        // 0xFF00 -> 0x0000 wraps to a delta of 256 units of 16/3 us
        assertEquals(1365, Ds4ReportParser.timestampDeltaUs(0xFF00, 0x0000))
    }
}
