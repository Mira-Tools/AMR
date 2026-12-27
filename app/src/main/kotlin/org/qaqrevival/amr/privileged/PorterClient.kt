package org.qaqrevival.amr.privileged

import android.content.Context
import android.os.IBinder
import eu.darken.porter.sdk.PermissionState
import eu.darken.porter.sdk.Porter
import eu.darken.porter.sdk.PorterAvailability
import eu.darken.porter.sdk.PorterConnection
import eu.darken.porter.sdk.UserServiceArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun porterPermission(): PorterStatus? = when (val state = Porter.connection.value?.permission?.value) {
    null -> null
    PermissionState.Granted -> PorterStatus.GRANTED
    is PermissionState.Denied -> if (state.permanentlyDenied) PorterStatus.BLOCKED else PorterStatus.NEEDS_PERMISSION
}

internal suspend fun porterStatus(context: Context): PorterStatus {
    porterPermission()?.let { return it }
    return when (val status = Porter.availability(context)) {
        PorterAvailability.NotInstalled -> PorterStatus.MISSING
        is PorterAvailability.InstalledUnrecognized -> PorterStatus.UNRECOGNIZED
        is PorterAvailability.InstalledNotConnected -> PorterStatus.STOPPED
        is PorterAvailability.Incompatible ->
            if (status.incompatibility.serverTooOld) PorterStatus.UPDATE_PORTER else PorterStatus.UPDATE_AMR
        is PorterAvailability.Connected -> porterPermission() ?: PorterStatus.STOPPED
    }
}

internal suspend fun porterConnection(context: Context): PorterConnection {
    Porter.connection.value?.let { return it }
    val status = porterStatus(context)
    // A provider may still be attaching on cold start.
    if (status == PorterStatus.STOPPED) {
        withTimeoutOrNull(800L) { Porter.connection.filterNotNull().first() }?.let { return it }
    }
    return Porter.connection.value ?: throw AccessUnavailableException(context.getString(status.hint))
}

/** Keep collecting after the first binder. A replacement needs fresh version and UID checks. */
internal suspend fun collectPorterService(
    binders: Flow<IBinder>,
    permission: Flow<PermissionState>,
    firstBinder: CompletableDeferred<IBinder>,
) = coroutineScope {
    val service = launch { binders.takeWhile { firstBinder.complete(it) }.collect() }
    val revocation = launch {
        permission.first { it !is PermissionState.Granted }
        service.cancel()
    }
    service.join()
    revocation.cancel()
}

/** The application owns the collection. Returning from connect() must not drop the binding. */
internal class PorterBinding(
    scope: CoroutineScope,
    private val connection: PorterConnection,
    private val args: UserServiceArgs,
    disconnected: String,
    onLost: suspend (PorterBinding) -> Unit,
) {
    private val firstBinder = CompletableDeferred<IBinder>()
    private val job = scope.launch(Dispatchers.IO) {
        try {
            collectPorterService(connection.userService(args), connection.permission, firstBinder)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            firstBinder.completeExceptionally(e)
        }
        firstBinder.completeExceptionally(AccessUnavailableException(disconnected))
        onLost(this@PorterBinding)
    }

    val active: Boolean get() = job.isActive && Porter.connection.value === connection &&
        connection.permission.value is PermissionState.Granted

    suspend fun awaitBinder(): IBinder = firstBinder.await()

    suspend fun close() {
        job.cancelAndJoin()
        // Cancelling the flow alone detaches the client but leaves the file process running.
        if (Porter.connection.value === connection) {
            withTimeoutOrNull(2_000L) { runCatching { connection.stopUserService(args) } }
        }
    }
}
