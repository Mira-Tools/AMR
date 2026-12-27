package org.qaqrevival.amr.privileged

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import eu.darken.porter.sdk.PermissionState
import eu.darken.porter.sdk.UserServiceArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.OperationLog
import org.qaqrevival.amr.core.SettingsRepository
import rikka.shizuku.Shizuku
import rikka.sui.Sui

class AccessUnavailableException(message: String) : Exception(message)

/** One file service, hosted by libsu, Porter or the Shizuku/Sui provider. */
class AccessManager(
    private val context: Context,
    private val settings: SettingsRepository,
    private val log: OperationLog,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<AccessState>(AccessState.Idle)
    val state: StateFlow<AccessState> = _state.asStateFlow()

    private val mutex = Mutex()
    @Volatile private var service: IPrivilegedService? = null
    @Volatile private var mode: AccessMode? = null
    @Volatile private var rootConnection: ServiceConnection? = null
    @Volatile private var porterBinding: PorterBinding? = null
    @Volatile private var shizukuConnection: ServiceConnection? = null
    @Volatile private var permissionWaiter: CompletableDeferred<Boolean>? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == PERMISSION_CODE) permissionWaiter?.complete(result == PackageManager.PERMISSION_GRANTED)
    }
    private val deadListener = Shizuku.OnBinderDeadListener {
        if (mode == AccessMode.SHIZUKU) {
            service = null
            _state.value = AccessState.Unavailable(AccessMode.SHIZUKU, context.getString(R.string.access_service_disconnected, shizukuLabel), shizukuLabel)
        }
    }

    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).setTimeout(20))
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderDeadListener(deadListener)
    }

    val current: IPrivilegedService?
        get() = service?.takeIf { it.asBinder().isBinderAlive && (mode != AccessMode.PORTER || porterBinding?.active == true) }

    // Sui may run as shell or root. UID alone cannot identify the provider.
    private val shizukuLabel: String get() = if (Sui.isSui()) "Sui" else AccessMode.SHIZUKU.label

    fun shizukuStatus(): ShizukuStatus {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val installed = running || runCatching { context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true }.getOrDefault(false)
        val granted = running && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        val version = if (running) runCatching { Shizuku.getVersion() }.getOrDefault(0) else 0
        return ShizukuStatus(installed, running, granted, version, shizukuLabel)
    }

    suspend fun connect(preferred: AccessMode? = null, askPermission: Boolean = true): IPrivilegedService =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val (configured, last) = settings.accessChoice()
                val fixed = preferred ?: configured
                current?.let { if (fixed == null || mode == fixed) return@withLock it }
                val porter = if (fixed == null && last != AccessMode.PORTER) porterStatus(context) else PorterStatus.MISSING
                val candidates = accessOrder(fixed, last, ::shizukuStatus, ::rootLikelyAvailable, porter)
                var failure: AccessUnavailableException? = null
                for (candidate in candidates) {
                    disconnectLocked()
                    val label = if (candidate == AccessMode.SHIZUKU) shizukuLabel else candidate.label
                    _state.value = AccessState.Connecting(candidate, label)
                    val start = android.os.SystemClock.elapsedRealtime()
                    try {
                        val bound = when (candidate) {
                            AccessMode.ROOT -> connectRoot()
                            AccessMode.PORTER -> connectPorter(askPermission)
                            AccessMode.SHIZUKU -> connectShizuku(askPermission, last == candidate)
                        }
                        if (candidate != AccessMode.ROOT && bound.version() != PrivilegedService.SERVICE_VERSION) {
                            runCatching { bound.destroy() }
                            throw AccessUnavailableException(context.getString(R.string.access_service_version_mismatch, label))
                        }
                        val uid = bound.uid()
                        mode = candidate
                        service = bound
                        _state.value = AccessState.Ready(candidate, uid, label)
                        if (last != candidate) try {
                            settings.rememberAccess(candidate)
                        } catch (e: java.io.IOException) {
                            log.error("Saving access preference", e, "Access")
                        }
                        log.info("$label · UID $uid\n${android.os.SystemClock.elapsedRealtime() - start} ms", "Access")
                        return@withLock bound
                    } catch (e: CancellationException) {
                        disconnectLocked()
                        throw e
                    } catch (e: Exception) {
                        val needsPermission = _state.value is AccessState.NeedsPermission
                        val reason = e.message ?: context.getString(R.string.access_cannot_connect)
                        log.warn("$label · $reason\n${android.os.SystemClock.elapsedRealtime() - start} ms", "Access")
                        disconnectLocked()
                        _state.value = if (needsPermission) AccessState.NeedsPermission(candidate, label) else AccessState.Unavailable(candidate, reason, label)
                        failure = AccessUnavailableException(reason)
                        // Do not follow a denied permission request with a different prompt.
                        if (needsPermission) break
                    }
                }
                throw failure ?: AccessUnavailableException(context.getString(R.string.access_cannot_connect))
            }
        }

    suspend fun disconnect() = mutex.withLock { disconnectLocked() }

    private suspend fun disconnectLocked() {
        service = null
        mode = null
        porterBinding?.let { binding ->
            porterBinding = null
            withContext(NonCancellable) { binding.close() }
        }
        rootConnection?.let { runCatching { RootService.unbind(it) } }
        rootConnection = null
        shizukuConnection?.let { connection ->
            runCatching { Shizuku.unbindUserService(userServiceArgs(), connection, true) }
        }
        shizukuConnection = null
        _state.value = AccessState.Idle
    }

    private suspend fun connectRoot(): IPrivilegedService {
        val granted = withContext(Dispatchers.IO) {
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }
        if (!granted) {
            Shell.getCachedShell()?.let { runCatching { it.close() } }
            throw AccessUnavailableException(context.getString(R.string.access_root_denied))
        }
        val deferred = CompletableDeferred<IPrivilegedService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val proxy = binder?.let { IPrivilegedService.Stub.asInterface(it) }
                if (proxy != null) deferred.complete(proxy) else deferred.completeExceptionally(AccessUnavailableException(context.getString(R.string.access_root_no_binder)))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (rootConnection === this && mode == AccessMode.ROOT) {
                    service = null
                    _state.value = AccessState.Unavailable(AccessMode.ROOT, context.getString(R.string.access_root_disconnected))
                }
            }
        }
        rootConnection = connection
        withContext(Dispatchers.Main) {
            RootService.bind(Intent(context, RootServiceHost::class.java), connection)
        }
        return withTimeoutOrNull(CONNECT_TIMEOUT) { deferred.await() }
            ?: throw AccessUnavailableException(context.getString(R.string.access_root_timeout))
    }

    private val fileComponent = ComponentName(context, PrivilegedService::class.java)
    private val fileVersion = BuildConfig.VERSION_CODE * 10 + PrivilegedService.SERVICE_VERSION

    private suspend fun connectPorter(askPermission: Boolean): IPrivilegedService {
        val label = AccessMode.PORTER.label
        val connection = porterConnection(context)
        val permission = withTimeoutOrNull(CONNECT_TIMEOUT) { connection.checkPermission() }
            ?: throw AccessUnavailableException(context.getString(R.string.access_service_timeout, label))
        if (permission is PermissionState.Denied) {
            val result = if (askPermission && !permission.permanentlyDenied) {
                withTimeoutOrNull(PERMISSION_TIMEOUT) { connection.requestPermission() }
            } else permission
            if (result !is PermissionState.Granted) {
                _state.value = AccessState.NeedsPermission(AccessMode.PORTER)
                val reason = when {
                    result is PermissionState.Denied && result.permanentlyDenied -> context.getString(R.string.access_porter_blocked)
                    !askPermission -> context.getString(R.string.access_needs_permission, label)
                    else -> context.getString(R.string.access_denied, label)
                }
                throw AccessUnavailableException(reason)
            }
        }
        val args = UserServiceArgs(fileComponent, processNameSuffix = "porter_files", version = fileVersion, debuggable = BuildConfig.DEBUG)
        val disconnected = context.getString(R.string.access_service_disconnected, label)
        val binding = PorterBinding(scope, connection, args, disconnected) { lost ->
            mutex.withLock {
                if (porterBinding === lost) {
                    service = null
                    _state.value = when (porterPermission()) {
                        PorterStatus.BLOCKED, PorterStatus.NEEDS_PERMISSION -> AccessState.NeedsPermission(AccessMode.PORTER)
                        else -> AccessState.Unavailable(AccessMode.PORTER, disconnected)
                    }
                }
            }
        }
        porterBinding = binding
        val binder = withTimeoutOrNull(CONNECT_TIMEOUT) { binding.awaitBinder() }
            ?: throw AccessUnavailableException(context.getString(R.string.access_service_timeout, label))
        if (!binder.pingBinder() || !binding.active) throw AccessUnavailableException(disconnected)
        return IPrivilegedService.Stub.asInterface(binder)
    }

    private suspend fun connectShizuku(askPermission: Boolean, previouslyConnected: Boolean): IPrivilegedService {
        // On cold launch the ContentProvider can deliver Shizuku's binder just
        // after the first refresh. Listen for it instead of sleeping on every launch.
        if (previouslyConnected && !Shizuku.pingBinder()) {
            val ready = CompletableDeferred<Unit>()
            val listener = Shizuku.OnBinderReceivedListener { ready.complete(Unit) }
            Shizuku.addBinderReceivedListenerSticky(listener)
            try {
                withTimeoutOrNull(800L) { ready.await() }
            } finally {
                Shizuku.removeBinderReceivedListener(listener)
            }
        }
        val status = shizukuStatus()
        if (!status.running) {
            throw AccessUnavailableException(context.getString(if (status.installed) R.string.access_shizuku_not_running else R.string.access_shizuku_not_installed))
        }
        if (Shizuku.isPreV11()) throw AccessUnavailableException(context.getString(R.string.access_shizuku_too_old))
        if (!status.granted) {
            if (!askPermission) {
                _state.value = AccessState.NeedsPermission(AccessMode.SHIZUKU, status.label)
                throw AccessUnavailableException(context.getString(R.string.access_needs_permission, status.label))
            }
            val waiter = CompletableDeferred<Boolean>()
            permissionWaiter = waiter
            val granted = try {
                withContext(Dispatchers.Main) { Shizuku.requestPermission(PERMISSION_CODE) }
                withTimeoutOrNull(PERMISSION_TIMEOUT) { waiter.await() } ?: false
            } finally {
                permissionWaiter = null
            }
            if (!granted) {
                _state.value = AccessState.NeedsPermission(AccessMode.SHIZUKU, status.label)
                throw AccessUnavailableException(context.getString(R.string.access_denied, status.label))
            }
        }
        val deferred = CompletableDeferred<IPrivilegedService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    deferred.complete(IPrivilegedService.Stub.asInterface(binder))
                } else {
                    deferred.completeExceptionally(AccessUnavailableException(context.getString(R.string.access_service_invalid, status.label)))
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (shizukuConnection === this && mode == AccessMode.SHIZUKU) {
                    service = null
                    _state.value = AccessState.Unavailable(AccessMode.SHIZUKU, context.getString(R.string.access_service_disconnected, status.label), status.label)
                }
            }
        }
        shizukuConnection = connection
        withContext(Dispatchers.Main) { Shizuku.bindUserService(userServiceArgs(), connection) }
        return withTimeoutOrNull(CONNECT_TIMEOUT) { deferred.await() }
            ?: throw AccessUnavailableException(context.getString(R.string.access_service_timeout, status.label))
    }

    private fun userServiceArgs() = Shizuku.UserServiceArgs(fileComponent)
        .daemon(false)
        .processNameSuffix("files")
        .debuggable(BuildConfig.DEBUG)
        .version(fileVersion)

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val PERMISSION_CODE = 3810
        private const val CONNECT_TIMEOUT = 20_000L
        private const val PERMISSION_TIMEOUT = 60_000L

        /** Whether this device looks rooted, without prompting. */
        fun rootLikelyAvailable(): Boolean = Shell.isAppGrantedRoot() == true ||
            listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su").any { java.io.File(it).exists() }
    }
}

/** libsu root service host; the binder is the same implementation Shizuku runs. */
class RootServiceHost : RootService() {
    override fun onBind(intent: Intent): IBinder = PrivilegedService(this)
}
