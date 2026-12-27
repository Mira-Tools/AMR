package org.qaqrevival.amr.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.AmrApplication
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.MainActivity
import org.qaqrevival.amr.R
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.work.AppVisibility
import org.qaqrevival.amr.work.Notifications
import java.io.File
import java.io.IOException

/** Only invoked by an explicit update tap, under OperationRunner's file operation lock. */
class SelfUpdate(private val app: Context, private val updates: AppUpdates) {
    private class Pending(val id: Int) {
        val results = Channel<Intent>(Channel.BUFFERED)
    }

    @Volatile private var pending: Pending? = null

    fun receive(intent: Intent): Boolean {
        val session = pending ?: return false
        if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session.id) return false
        return session.results.trySend(intent).isSuccess
    }

    suspend fun install(release: AppRelease, progress: Progress) {
        val apk = File(app.cacheDir, "amr-update.apk")
        var failure = R.string.update_download_failed
        try {
            require(release.canInstallOver(BuildConfig.VERSION_NAME))
            val downloading = app.getString(R.string.update_download)
            progress.update(downloading, 0, 0)
            updates.download(release, apk) { done, total ->
                progress.update(downloading, done / 1024, total / 1024)
            }
            failure = R.string.update_invalid
            progress.update(app.getString(R.string.update_verify), 0, 0)
            verify(apk, release.version)
            failure = R.string.update_blocked
            commit(apk, release.version, progress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(app.getString(if (e is IllegalArgumentException) R.string.update_invalid else failure), e)
        } finally {
            apk.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verify(apk: File, version: String) {
        val pm = app.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags))
        val installed = pm.getPackageInfo(app.packageName, flags)
        require(candidate.packageName == app.packageName && candidate.versionName == version)
        require(candidate.longVersionCode > installed.longVersionCode)
        val signers = requireNotNull(installed.signingInfo).apkContentsSigners.toSet()
        require(signers.isNotEmpty() && candidate.signingInfo?.apkContentsSigners?.toSet() == signers)
    }

    private suspend fun commit(apk: File, version: String, progress: Progress) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val session = Pending(installer.createSession(params))
        pending = session
        try {
            installer.openSession(session.id).use { target ->
                target.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    target.fsync(output)
                }
                // Successful replacement terminates our process before finally can run.
                apk.delete()
                val callback = PendingIntent.getBroadcast(
                    app, session.id, Intent(app, UpdateResultReceiver::class.java).putExtra(EXTRA_VERSION, version),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                if (!AppVisibility.visible) {
                    progress.update(app.getString(R.string.update_foreground), 0, 0)
                    check(withTimeoutOrNull(300_000L) { AppVisibility.awaitForeground() } != null)
                }
                progress.update(app.getString(R.string.update_install), 0, 0)
                target.commit(callback.intentSender)
            }
            while (true) {
                val result = withTimeoutOrNull(300_000L) { session.results.receive() }
                    ?: throw IOException("Installer did not respond")
                when (result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_SUCCESS -> return
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = IntentCompat.getParcelableExtra(result, Intent.EXTRA_INTENT, Intent::class.java)
                            ?: throw IOException("Missing system confirmation")
                        progress.update(app.getString(R.string.update_confirm), 0, 0)
                        withContext(Dispatchers.Main) {
                            check(withTimeoutOrNull(300_000L) { AppVisibility.awaitForeground() } != null)
                            app.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    PackageInstaller.STATUS_FAILURE_ABORTED -> {
                        withContext(Dispatchers.Main) { Toast.makeText(app, R.string.update_cancelled, Toast.LENGTH_SHORT).show() }
                        return
                    }
                    else -> throw IOException(result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                }
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(session.id) }.onFailure(e::addSuppressed)
            throw e
        } finally {
            pending = null
            session.results.close()
        }
    }
}

private const val EXTRA_VERSION = "org.qaqrevival.amr.UPDATE_VERSION"

/** The final status normally arrives in the new process. External APK installs have no callback. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val graph = AmrApplication.graph
        val delivered = graph.selfUpdate.receive(intent)
        if (status == PackageInstaller.STATUS_SUCCESS && intent.getStringExtra(EXTRA_VERSION) == BuildConfig.VERSION_NAME) {
            if (AppVisibility.visible) return
            try {
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: RuntimeException) {
                graph.log.warn("Cannot reopen AMR: ${e.message}")
            }
            // Some systems silently block a background activity launch after replacing the app.
            val result = goAsync()
            graph.scope.launch {
                try {
                    delay(1500)
                    if (!AppVisibility.visible) Notifications.result(
                        context, context.getString(R.string.update_success, BuildConfig.VERSION_NAME),
                        context.getString(R.string.updates_title),
                    )
                } finally { result.finish() }
            }
        } else if (!delivered && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            Notifications.result(context, context.getString(R.string.update_failed), context.getString(R.string.update_blocked))
        }
    }
}
