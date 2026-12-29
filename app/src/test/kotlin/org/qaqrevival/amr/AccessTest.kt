package org.qaqrevival.amr

import android.os.Binder
import android.os.IBinder
import eu.darken.porter.sdk.PermissionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.qaqrevival.amr.privileged.AccessMode
import org.qaqrevival.amr.privileged.AccessMode.*
import org.qaqrevival.amr.privileged.PorterStatus
import org.qaqrevival.amr.privileged.IPrivilegedService
import org.qaqrevival.amr.privileged.RemoteFs
import org.qaqrevival.amr.privileged.ShizukuStatus
import org.qaqrevival.amr.privileged.accessOrder
import org.qaqrevival.amr.privileged.collectPorterService

class AccessTest {
    @Test fun largeStatusChecksKeepOrderAndMissingFilesAcrossBinderCalls() {
        val batches = mutableListOf<Int>()
        val service = object : IPrivilegedService.Default() {
            override fun stat(path: String) = "f\t77\t1000\t2000\t1:2:3:4"
            override fun statMany(paths: Array<String>): Array<String> {
                batches += paths.size
                return paths.map { path ->
                    val index = path.substringAfterLast('/').toInt()
                    if (index == 128) "" else "f\t$index\t1000\t2000"
                }.toTypedArray()
            }
        }
        val paths = List(2048) { "/storage/0/Documents/game/$it" }
        val fs = RemoteFs(service)
        assertEquals("1:2:3:4", fs.stat("hot_update_list.json")!!.identity)
        val result = fs.statMany(paths)
        assertEquals(List(16) { 128 }, batches)
        assertEquals(paths.size, result.size)
        assertNull(result[128])
        assertEquals(129L, result[129]?.size)
        assertEquals(paths.last(), result.last()?.path)
        assertEquals(2000, result.last()?.owner)
    }

    private val never = { error("unneeded probe") }
    private val shizuku = ShizukuStatus(installed = true, running = true, granted = true, version = 13)
    private val absent = ShizukuStatus(false, false, false, 0)

    @Test fun successfulModeIsLazyAndManualChoiceNeverFallsThrough() {
        for (mode in AccessMode.entries) {
            assertEquals(mode, accessOrder(null, mode, never, never, PorterStatus.GRANTED).first())
            assertEquals(listOf(mode), accessOrder(mode, ROOT, never, never, PorterStatus.GRANTED).toList())
        }
        assertEquals(PORTER, accessOrder(null, null, never, never, PorterStatus.GRANTED).first())
        assertEquals(SHIZUKU, accessOrder(null, null, { shizuku }, never, PorterStatus.NEEDS_PERMISSION).first())
        assertEquals(listOf(SHIZUKU, ROOT), accessOrder(null, SHIZUKU, never, { true }, PorterStatus.MISSING).toList())
        assertEquals(listOf(ROOT, SHIZUKU), accessOrder(null, ROOT, { shizuku }, never, PorterStatus.MISSING).toList())
    }

    @Test fun autoFallsBackOncePerProviderAndKeepsTheOnlyInstalledManagersError() {
        val sui = shizuku.copy(label = "Sui")
        assertEquals(listOf(PORTER, SHIZUKU, ROOT), accessOrder(null, PORTER, { sui }, { true }, PorterStatus.GRANTED).toList())
        assertEquals(listOf(SHIZUKU, PORTER), accessOrder(null, SHIZUKU, never, { false }, PorterStatus.GRANTED).toList())
        assertEquals(listOf(ROOT, PORTER), accessOrder(null, ROOT, { absent }, never, PorterStatus.NEEDS_PERMISSION).toList())
        assertEquals(listOf(SHIZUKU), accessOrder(null, null, { sui }, { false }, PorterStatus.BLOCKED).toList())
        assertEquals(listOf(PORTER), accessOrder(null, null, { absent }, { false }, PorterStatus.STOPPED).toList())
        assertEquals(listOf(PORTER), accessOrder(null, PORTER, { absent }, { false }, PorterStatus.MISSING).toList())
    }

    @Test fun porterStaysBoundUntilRevocation() = runBlocking {
        withTimeout(3_000) {
            val permission = MutableStateFlow<PermissionState>(PermissionState.Granted)
            val binder = Binder()
            val first = CompletableDeferred<IBinder>()
            val released = CompletableDeferred<Unit>()
            val binders = flow {
                try {
                    emit(binder)
                    awaitCancellation()
                } finally {
                    released.complete(Unit)
                }
            }
            val job = launch { collectPorterService(binders, permission, first) }
            assertSame(binder, first.await())
            assertFalse(released.isCompleted)
            permission.value = PermissionState.Denied(permanentlyDenied = false)
            job.join()
            assertTrue(released.isCompleted)
        }
    }

    @Test fun porterDoesNotSilentlyAdoptAReplacementBinder() = runBlocking {
        withTimeout(3_000) {
            val binder = Binder()
            val first = CompletableDeferred<IBinder>()
            val binders = flow {
                emit(binder)
                emit(Binder())
                fail("continued using a replacement without checking its identity")
            }
            collectPorterService(binders, MutableStateFlow(PermissionState.Granted), first)
            assertSame(binder, first.await())
        }
    }
}
