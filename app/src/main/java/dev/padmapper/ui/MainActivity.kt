package dev.padmapper.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.padmapper.BuildConfig
import dev.padmapper.input.ControllerManager
import dev.padmapper.input.Ds4HidSource
import dev.padmapper.input.Ds4SensorSource
import dev.padmapper.input.GamepadAccessibilityService
import dev.padmapper.input.UsbPermissionReceiver
import dev.padmapper.inject.InjectorClient
import dev.padmapper.mapping.DisplayScaler
import dev.padmapper.mapping.ProfileStore
import dev.padmapper.service.MapperForegroundService
import dev.padmapper.util.DiagLog

class MainActivity : Activity() {

    companion object {
        private const val REQ_IMPORT = 10
        private const val REQ_EXPORT = 11
        private const val REQ_PERMS = 12
    }

    private lateinit var store: ProfileStore
    private lateinit var shizukuText: TextView
    private lateinit var controllerText: TextView
    private lateinit var profileText: TextView
    private lateinit var mapperText: TextView
    private lateinit var profileSpinner: Spinner
    private lateinit var modeSpinner: Spinner
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val usbReceiver = UsbPermissionReceiver { runOnUiThread { refresh() } }

    private val refreshListener: () -> Unit = { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagLog.init(this)
        store = ProfileStore(this)
        store.installDefaults()
        InjectorClient.init()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply { addView(root) })

        root.header("1. Shizuku injection")
        shizukuText = root.label()
        root.row(
            plainButton("Connect / grant") { InjectorClient.requestPermission() },
            plainButton("Touch test") { startActivity(Intent(this, TouchTestActivity::class.java)) },
        )

        root.header("2. Controller")
        controllerText = root.label()
        modeSpinner = Spinner(this).also {
            it.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                listOf("Auto (sensor gyro first, then USB HID)", "Bluetooth/Android input (accessibility + sensor gyro)", "USB HID (raw reports, USB-C OTG only)"),
            )
            it.setSelection(prefs.getInt("mode", 0))
            it.onItemSelectedListener = SimpleSelect { pos -> prefs.edit().putInt("mode", pos).apply() }
            root.addView(it)
        }
        root.row(
            plainButton("Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            plainButton("Grant USB access") { requestUsb() },
        )
        root.button("Allow 'Nearby devices' (for the connected-device service type)") {
            requestPermissions(runtimePermissions(), REQ_PERMS)
        }

        root.header("3. Profile")
        profileSpinner = Spinner(this).also { root.addView(it) }
        profileText = root.label()
        root.row(
            plainButton("Import…") { importProfile() },
            plainButton("Export…") { exportProfile() },
            plainButton("Reset defaults") {
                store.installDefaults(overwrite = true)
                Toast.makeText(this, "Bundled profiles restored", Toast.LENGTH_SHORT).show()
                loadProfiles()
            },
        )

        root.header("4. Mapper")
        mapperText = root.label()
        root.row(
            plainButton("Start") { startMapper() },
            plainButton("Stop") { MapperForegroundService.stop(this) },
        )

        root.header("5. Keep it alive (One UI)")
        root.label(
            "Samsung can stop background apps during long sessions. Allow 'Unrestricted' battery use and " +
                "add PadMapper to Settings > Battery > Background usage limits > Never sleeping apps. " +
                "Also keep Shizuku itself in Never sleeping apps.",
        )
        root.button("Request battery-optimization exemption") { requestBatteryExemption() }

        root.header("Diagnostics")
        root.button("Open diagnostics log") { startActivity(Intent(this, DiagnosticsActivity::class.java)) }
        root.label("v${BuildConfig.VERSION_NAME} · offline · no network permissions")

        loadProfiles()
        usbReceiver.register(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_PERMS)
        }
    }

    override fun onResume() {
        super.onResume()
        InjectorClient.addListener(refreshListener)
        MapperForegroundService.addListener(refreshListener)
        InjectorClient.refresh()
        refresh()
    }

    override fun onPause() {
        InjectorClient.removeListener(refreshListener)
        MapperForegroundService.removeListener(refreshListener)
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbReceiver) }
        super.onDestroy()
    }

    private fun refresh() {
        shizukuText.text = when (InjectorClient.status) {
            InjectorClient.Status.SHIZUKU_NOT_RUNNING -> "Shizuku is not running. Start it in the Shizuku app (wireless debugging), then tap Connect."
            InjectorClient.Status.NO_PERMISSION -> "Shizuku running; permission not granted yet. Tap Connect / grant."
            InjectorClient.Status.BINDING -> "Starting injector service…"
            InjectorClient.Status.READY -> "Ready. Injection path: ${InjectorClient.injectionPath}"
            InjectorClient.Status.FAILED -> "Injector failed: ${InjectorClient.injectionPath}. See Diagnostics."
        }

        val sb = StringBuilder()
        val ds4 = Ds4SensorSource.findDs4InputDevice()
        val anyPad = ds4 ?: Ds4SensorSource.findAnyGamepad()
        sb.append("Input device: ").append(anyPad?.name ?: "none").append('\n')
        if (anyPad != null) {
            sb.append("Gyro via InputDevice.getSensorManager(): ")
                .append(if (Ds4SensorSource.gyroSensorOf(anyPad) != null) "yes" else "no (kernel does not expose it)").append('\n')
        }
        val usb = getSystemService(UsbManager::class.java)
        val usbDs4 = usb?.let { Ds4HidSource.findDs4(it) }
        sb.append("DualShock 4 on USB: ").append(
            when {
                usbDs4 == null -> "no"
                usb.hasPermission(usbDs4) -> "yes, access granted"
                else -> "yes, tap Grant USB access"
            },
        ).append('\n')
        sb.append("Accessibility service: ").append(if (GamepadAccessibilityService.isConnected) "on" else "off (needed for Bluetooth mode)")
        controllerText.text = sb.toString()

        mapperText.text = if (MapperForegroundService.running) "Running - ${MapperForegroundService.statusText}" else MapperForegroundService.statusText
        updateProfileInfo()
    }

    private fun loadProfiles() {
        val names = store.list()
        profileSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val sel = names.indexOf(prefs.getString("profile", "pubg.json")).coerceAtLeast(0)
        if (names.isNotEmpty()) profileSpinner.setSelection(sel)
        profileSpinner.onItemSelectedListener = SimpleSelect { pos ->
            prefs.edit().putString("profile", names.getOrNull(pos)).apply()
            updateProfileInfo()
        }
        updateProfileInfo()
    }

    private fun selectedProfile(): String? = profileSpinner.selectedItem as? String

    private fun updateProfileInfo() {
        val name = selectedProfile() ?: run { profileText.text = "No profiles"; return }
        profileText.text = try {
            val cfg = store.load(name)
            val size = android.graphics.Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(size)
            val scale = DisplayScaler.scale(cfg, size.x, size.y)
            (listOf("${cfg.name} (${cfg.game}) · reference ${cfg.referenceWidth}x${cfg.referenceHeight}") +
                scale.messages + cfg.validate()).joinToString("\n")
        } catch (t: Throwable) {
            "Cannot load $name: ${t.message}"
        }
    }

    private fun startMapper() {
        val p = selectedProfile() ?: return
        val mode = ControllerManager.Mode.entries[modeSpinner.selectedItemPosition.coerceIn(0, 2)]
        MapperForegroundService.start(this, p, mode)
        Toast.makeText(this, "Starting - now open the game", Toast.LENGTH_SHORT).show()
    }

    private fun runtimePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        }

    private fun requestUsb() {
        val usb = getSystemService(UsbManager::class.java)
        val dev = usb?.let { Ds4HidSource.findDs4(it) }
        when {
            dev == null -> Toast.makeText(this, "No DualShock 4 on USB", Toast.LENGTH_SHORT).show()
            usb.hasPermission(dev) -> Toast.makeText(this, "Already granted", Toast.LENGTH_SHORT).show()
            else -> Ds4HidSource.requestPermission(this, dev)
        }
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already exempt", Toast.LENGTH_SHORT).show()
            return
        }
        @Suppress("BatteryLife")
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    private fun importProfile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        startActivityForResult(i, REQ_IMPORT)
    }

    private fun exportProfile() {
        val name = selectedProfile() ?: return
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        startActivityForResult(i, REQ_EXPORT)
    }

    @Deprecated("Activity result API kept simple on purpose (no AndroidX)")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_IMPORT -> store.import(uri)
                .onSuccess {
                    prefs.edit().putString("profile", it).apply()
                    loadProfiles()
                    Toast.makeText(this, "Imported $it", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    DiagLog.e("Profile import failed", it)
                    Toast.makeText(this, "Import failed: ${it.message}", Toast.LENGTH_LONG).show()
                }
            REQ_EXPORT -> store.export(selectedProfile() ?: return, uri)
                .onSuccess { Toast.makeText(this, "Exported", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this, "Export failed: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private class SimpleSelect(val onSelect: (Int) -> Unit) : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelect(position)
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }
}
