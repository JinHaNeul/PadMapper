package dev.padmapper.inject

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import dev.padmapper.BuildConfig
import dev.padmapper.util.DiagLog
import rikka.shizuku.Shizuku

/**
 * App-side handle to the Shizuku [InjectorUserService]. Thread-safe; [inject] is called from the
 * mapper frame thread.
 */
object InjectorClient {

    enum class Status { SHIZUKU_NOT_RUNNING, NO_PERMISSION, BINDING, READY, FAILED }

    private const val PERMISSION_REQUEST_CODE = 4711

    @Volatile var service: IInjectorService? = null
        private set
    @Volatile var status: Status = Status.SHIZUKU_NOT_RUNNING
        private set
    @Volatile var injectionPath: String = "-"
        private set

    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile private var errorStreak = 0

    private fun notifyListeners() {
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { runCatching { it() } }
    }

    fun addListener(l: () -> Unit) = synchronized(listeners) { listeners += l }
    fun removeListener(l: () -> Unit) = synchronized(listeners) { listeners -= l }

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, InjectorUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("injector")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                setStatus(Status.FAILED)
                DiagLog.e("Shizuku UserService connected with a dead binder")
                return
            }
            val svc = IInjectorService.Stub.asInterface(binder)
            service = svc
            val path = runCatching { svc.probe() }.getOrElse { "error: ${it.javaClass.simpleName}" }
            injectionPath = path
            if (path.startsWith("error")) {
                DiagLog.e("Injection path probe failed: $path")
                setStatus(Status.FAILED)
            } else {
                DiagLog.i("Injection ready via $path (Shizuku uid ${runCatching { Shizuku.getUid() }.getOrDefault(-1)})")
                setStatus(Status.READY)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            DiagLog.w("Shizuku UserService disconnected")
            setStatus(Status.FAILED)
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { refresh() }
    private val binderDead = Shizuku.OnBinderDeadListener {
        service = null
        DiagLog.w("Shizuku binder died (Shizuku stopped?)")
        setStatus(Status.SHIZUKU_NOT_RUNNING)
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == PERMISSION_REQUEST_CODE) {
            if (result == PackageManager.PERMISSION_GRANTED) {
                DiagLog.i("Shizuku permission granted")
                bind()
            } else {
                DiagLog.w("Shizuku permission denied")
                setStatus(Status.NO_PERMISSION)
            }
        }
    }

    private var initialized = false

    fun init() {
        synchronized(this) {
            if (initialized) return
            initialized = true
        }
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
    }

    private fun setStatus(s: Status) {
        status = s
        notifyListeners()
    }

    fun shizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = shizukuRunning() && !Shizuku.isPreV11() &&
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** Re-evaluate Shizuku state and bind if possible. */
    fun refresh() {
        when {
            !shizukuRunning() -> setStatus(Status.SHIZUKU_NOT_RUNNING)
            Shizuku.isPreV11() -> {
                DiagLog.e("Shizuku is too old (pre-v11); update the Shizuku app")
                setStatus(Status.FAILED)
            }
            !hasPermission() -> setStatus(Status.NO_PERMISSION)
            service == null -> bind()
            else -> notifyListeners()
        }
    }

    fun requestPermission() {
        if (!shizukuRunning()) {
            setStatus(Status.SHIZUKU_NOT_RUNNING)
            return
        }
        if (hasPermission()) bind() else Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
    }

    private fun bind() {
        if (service != null) return
        setStatus(Status.BINDING)
        try {
            Shizuku.bindUserService(args, connection)
        } catch (t: Throwable) {
            DiagLog.e("bindUserService failed", t)
            setStatus(Status.FAILED)
        }
    }

    fun unbind() {
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        service = null
        setStatus(if (shizukuRunning()) Status.NO_PERMISSION else Status.SHIZUKU_NOT_RUNNING)
        refresh()
    }

    /** Send a batch. Returns false if not connected or the service reported an error. */
    fun inject(batch: TouchBatch): Boolean {
        if (batch.isEmpty) return true
        val svc = service ?: return false
        return try {
            val r = svc.injectBatch(
                batch.actions.copyOf(batch.eventCount),
                batch.pointerCounts.copyOf(batch.eventCount),
                batch.pointerIds.copyOf(batch.pointerTotal),
                batch.coords.copyOf(batch.pointerTotal * 2),
                batch.downTimes.copyOf(batch.eventCount),
            )
            if (r < 0) {
                // Avoid flooding the log at 120 Hz: report the first error and then every 500th.
                if (errorStreak++ % 500 == 0) {
                    DiagLog.e("injectBatch error $r: ${runCatching { svc.lastError() }.getOrDefault("?")}")
                }
                false
            } else {
                errorStreak = 0
                true
            }
        } catch (t: Throwable) {
            if (errorStreak++ % 500 == 0) DiagLog.e("injectBatch binder call failed", t)
            if (t is android.os.DeadObjectException) {
                service = null
                setStatus(Status.FAILED)
            }
            false
        }
    }
}
