package dev.padmapper.input

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Process
import android.os.SystemClock
import dev.padmapper.util.DiagLog

/**
 * DualShock 4 over USB-C OTG, read as raw HID reports through [UsbManager] (no root needed).
 *
 * This is the "raw HID" fallback. It only works over USB: a normal app has no access to raw
 * Bluetooth HID reports (/dev/hidraw* is root-only, BluetoothHidHost is a system-only API).
 *
 * Claiming the HID interface detaches the kernel driver, so while this source runs the game no
 * longer sees the controller (which prevents double input), and buttons, sticks and gyro all
 * arrive here whether or not our app has focus. No accessibility service is needed in this mode.
 */
class Ds4HidSource(private val context: Context) : ControllerSource {

    companion object {
        const val ACTION_USB_PERMISSION = "dev.padmapper.USB_PERMISSION"

        fun findDs4(usb: UsbManager): UsbDevice? = usb.deviceList.values.firstOrNull {
            it.vendorId == Ds4ReportParser.SONY_VID && it.productId in Ds4ReportParser.DS4_PIDS
        }

        /** Ask for USB access (shows the system dialog). Result arrives as [ACTION_USB_PERMISSION]. */
        fun requestPermission(context: Context, device: UsbDevice) {
            val usb = context.getSystemService(UsbManager::class.java)
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            // UsbManager fills in extras, so the PendingIntent must be mutable; it is explicit
            // (package set) as Android 14+ requires for mutable PendingIntents.
            val pi = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(device, pi)
        }
    }

    override val id = "ds4-usb-hid"
    override var description = "DualShock 4 (USB HID)"
        private set
    override val providesGyro get() = running

    @Volatile private var running = false
    private var thread: Thread? = null
    private var connection: UsbDeviceConnection? = null
    private var hidInterface: UsbInterface? = null

    override fun start(state: ControllerStateHolder, gyro: GyroSink): Boolean {
        val usb = context.getSystemService(UsbManager::class.java)
        if (usb == null) {
            DiagLog.w("USB HID: no UsbManager (USB host not supported?)")
            return false
        }
        val device = findDs4(usb)
        if (device == null) {
            DiagLog.i("USB HID: no DualShock 4 attached over USB")
            return false
        }
        if (!usb.hasPermission(device)) {
            DiagLog.w("USB HID: no permission for the DualShock 4 yet; tap 'Grant USB access' in the app")
            requestPermission(context, device)
            return false
        }

        val intf = (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
        if (intf == null) {
            DiagLog.e("USB HID: DualShock 4 has no HID interface")
            return false
        }
        val inEp: UsbEndpoint? = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
        if (inEp == null) {
            DiagLog.e("USB HID: no interrupt IN endpoint")
            return false
        }
        val conn = usb.openDevice(device)
        if (conn == null) {
            DiagLog.e("USB HID: openDevice failed")
            return false
        }
        if (!conn.claimInterface(intf, true)) {
            DiagLog.e("USB HID: claimInterface failed")
            conn.close()
            return false
        }
        connection = conn
        hidInterface = intf

        val calibration = readCalibration(conn, intf)
        DiagLog.i(
            "USB HID: DualShock 4 %04x:%04x opened, gyro calibration %s".format(
                device.vendorId, device.productId, if (calibration.fromDevice) "from device" else "default (~16 units per deg/s)",
            ),
        )
        description = "DualShock 4 (USB HID, %04x)".format(device.productId)
        running = true
        state.update { it.connected = true; it.hasGyro = true }

        thread = Thread({ readLoop(conn, inEp, calibration, state, gyro) }, "ds4-usb-reader").also {
            it.isDaemon = true
            it.start()
        }
        return true
    }

    private fun readCalibration(conn: UsbDeviceConnection, intf: UsbInterface): Ds4ReportParser.GyroCalibration {
        val buf = ByteArray(Ds4ReportParser.FEATURE_CALIBRATION_USB_SIZE)
        // HID GET_REPORT: bmRequestType 0xA1 (class, interface, IN), bRequest 0x01,
        // wValue = (report type Feature = 3) << 8 | report id.
        val n = conn.controlTransfer(
            0xA1, 0x01, (3 shl 8) or Ds4ReportParser.FEATURE_CALIBRATION_USB, intf.id, buf, buf.size, 500,
        )
        return Ds4ReportParser.parseUsbCalibration(buf, n)
    }

    private fun readLoop(
        conn: UsbDeviceConnection,
        ep: UsbEndpoint,
        cal: Ds4ReportParser.GyroCalibration,
        state: ControllerStateHolder,
        gyro: GyroSink,
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val buf = ByteArray(maxOf(ep.maxPacketSize, Ds4ReportParser.USB_REPORT_SIZE))
        val report = Ds4ReportParser.Report()
        var prevTs = -1
        var prevWall = 0L
        var consecutiveErrors = 0
        while (running) {
            val n = conn.bulkTransfer(ep, buf, buf.size, 100)
            if (n < 0) {
                if (++consecutiveErrors == 50) {
                    DiagLog.w("USB HID: no reports for ~5 s (unplugged?)")
                }
                if (consecutiveErrors > 50 && Ds4HidSource.findDs4(context.getSystemService(UsbManager::class.java)) == null) {
                    DiagLog.w("USB HID: DualShock 4 detached")
                    state.update { it.connected = false; it.clearInputs() }
                    running = false
                    break
                }
                continue
            }
            consecutiveErrors = 0
            if (!Ds4ReportParser.parse(buf, n, report)) continue

            val wall = SystemClock.elapsedRealtimeNanos()
            var dt = 0f
            if (report.hasMotion) {
                if (prevTs >= 0) {
                    dt = Ds4ReportParser.timestampDeltaUs(prevTs, report.timestamp) / 1_000_000f
                    // Guard against clones with broken timestamps: fall back to wall clock.
                    if (dt <= 0f || dt > 0.05f) dt = ((wall - prevWall) / 1e9f).coerceIn(0f, 0.05f)
                }
                prevTs = report.timestamp
                prevWall = wall
            }
            val pitch = cal.toDps(0, report.gyroRaw[0])
            val yaw = cal.toDps(1, report.gyroRaw[1])
            val roll = cal.toDps(2, report.gyroRaw[2])
            state.update {
                it.buttons = report.buttons
                it.lx = report.lx; it.ly = report.ly; it.rx = report.rx; it.ry = report.ry
                it.l2 = report.l2; it.r2 = report.r2
                if (report.hasMotion) {
                    it.gyroPitch = pitch; it.gyroYaw = yaw; it.gyroRoll = roll
                }
            }
            if (report.hasMotion && dt > 0f) gyro.onGyro(pitch, yaw, roll, dt)
        }
    }

    override fun stop() {
        running = false
        thread?.join(300)
        thread = null
        val conn = connection
        val intf = hidInterface
        if (conn != null) {
            if (intf != null) runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
        }
        connection = null
        hidInterface = null
    }
}

/** Registers for the USB permission result; used by the UI and the service. */
class UsbPermissionReceiver(private val onResult: (granted: Boolean) -> Unit) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Ds4HidSource.ACTION_USB_PERMISSION) return
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        DiagLog.i("USB permission ${if (granted) "granted" else "denied"}")
        onResult(granted)
    }

    fun register(context: Context) {
        val filter = IntentFilter(Ds4HidSource.ACTION_USB_PERMISSION)
        // RECEIVER_NOT_EXPORTED: only our own (explicit, package-scoped) PendingIntent can reach it.
        // The flag is enforced from Android 13 and ignored on 12, where the action is app-private anyway.
        context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED)
    }
}
