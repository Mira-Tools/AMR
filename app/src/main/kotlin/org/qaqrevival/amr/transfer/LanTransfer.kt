package org.qaqrevival.amr.transfer

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.qaqrevival.amr.BuildConfig
import org.qaqrevival.amr.core.AppGraph
import org.qaqrevival.amr.library.ModPacks
import org.qaqrevival.amr.library.PresetExchange
import org.qaqrevival.amr.library.PresetFormatException
import org.qaqrevival.amr.work.AppVisibility
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicInteger

/** The transfer page's server on this phone: open while the page is and the app is in front. */
class LanTransfer(
    private val context: Context, private val graph: AppGraph, private val scope: CoroutineScope,
    private val importing: () -> Boolean, private val import: (List<File>, List<String>) -> Unit,
) {
    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()
    private var server: TransferServer? = null
    private var watcher: Job? = null
    private val folder get() = File(context.cacheDir, "transfer")
    private val names = AtomicInteger()

    val permitted: Boolean get() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun open() {
        if (!permitted) {
            _state.value = TransferState(TransferPhase.NEEDS_PERMISSION)
            return
        }
        if (server != null) return
        val key = TransferServer.randomKey()
        val opened = TransferServer(source, key, ::counted, ::offered)
        server = opened
        watcher = scope.launch(Dispatchers.IO) {
            // What an earlier page left; files of an import that runs are younger.
            folder.listFiles().orEmpty().filter { it.lastModified() < System.currentTimeMillis() - 3_600_000 }.forEach { it.delete() }
            while (true) {
                try {
                    // Out of sight it finishes what it is doing and takes nothing new.
                    if (AppVisibility.visible) opened.start() else opened.pause()
                    val addresses = addresses()
                    if (opened.port > 0) announce(opened.port)
                    _state.update {
                        it.copy(phase = if (addresses.isEmpty()) TransferPhase.NO_NETWORK else TransferPhase.OPEN, addresses = addresses,
                            port = opened.port.takeIf { p -> p > 0 } ?: it.port, key = key, sent = opened.sent, active = opened.active, error = "")
                    }
                } catch (e: java.io.IOException) {
                    _state.update { it.copy(phase = TransferPhase.FAILED, error = e.message.orEmpty()) }
                }
                delay(1500)
            }
        }
    }

    @Synchronized
    fun close() {
        watcher?.cancel()
        watcher = null
        server?.stop()
        server = null
        withdraw()
        _state.value = TransferState()
    }

    private fun counted() {
        val now = server ?: return
        _state.update { it.copy(sent = now.sent, active = now.active) }
    }

    /** The interfaces of mobile networks, by the names this phone gives them. */
    private fun mobile(): Set<String> = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        manager.allNetworks.filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
            .mapNotNullTo(HashSet()) { manager.getLinkProperties(it)?.interfaceName }
    }.getOrDefault(emptySet())

    private fun networks(): List<NetworkInterface> = mobile().let { mobile ->
        runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList()).filter {
            runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) &&
                it.name !in mobile && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni")
        }
    }

    private fun offered(address: InetAddress): Boolean = address.isLoopbackAddress || networks().any { net -> net.inetAddresses.asSequence().any { it == address } }

    /** A phone's own network first: one it is connected to, one it makes, then a cable. */
    private fun addresses(): List<String> = networks()
        .sortedBy { net -> order.indexOfFirst { net.name.startsWith(it) }.let { if (it < 0) order.size else it } }
        .flatMap { net -> net.inetAddresses.toList().filter { it is Inet4Address && it.isSiteLocalAddress }.mapNotNull { it.hostAddress } }.distinct()

    // ---- announcing ------------------------------------------------------------------------------

    private var announced: NsdManager.RegistrationListener? = null

    /** Lets a manager on the computer find this phone, so only the key is left to type. */
    @Synchronized
    private fun announce(port: Int) {
        if (announced != null || server == null) return
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo?, code: Int) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo?, code: Int) = Unit
            override fun onServiceRegistered(info: NsdServiceInfo?) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo?) = Unit
        }
        runCatching {
            context.getSystemService(NsdManager::class.java).registerService(NsdServiceInfo().apply {
                serviceName = "AMR ${Build.MODEL}"
                serviceType = "_amr-transfer._tcp"
                this.port = port
                setAttribute("v", TransferServer.PROTOCOL.toString())
            }, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onSuccess { announced = listener }
    }

    @Synchronized
    private fun withdraw() {
        announced?.let { runCatching { context.getSystemService(NsdManager::class.java).unregisterService(it) } }
        announced = null
    }

    // ---- the library -----------------------------------------------------------------------------

    private val packs = ModPacks(graph.library, "AMR ${BuildConfig.VERSION_NAME}")

    private val source = object : TransferSource {
        override fun hello() = graph.games.status.value.let { game ->
            HelloReply(TransferServer.PROTOCOL, "AMR ${BuildConfig.VERSION_NAME}", Build.MODEL.orEmpty(), graph.library.mods.value.size,
                game.server?.packageName.orEmpty(), game.versionId.orEmpty())
        }

        override fun mods() = graph.library.mods.value.map(RemoteMod::of)
        override fun file(id: String) = graph.library.get(id)?.let { graph.library.fileOf(it.info) }?.takeIf { it.isFile }
        override fun preview(id: String, index: Int) = graph.library.get(id)?.info?.let { info ->
            info.previews.getOrNull(index)?.let { graph.library.previewOf(id, it) }?.takeIf { it.isFile }
        }

        override suspend fun pack(ids: List<String>, out: OutputStream) {
            val wanted = ids.toSet()
            packs.write(out, graph.library.mods.value.map { it.info }.filter { wanted.isEmpty() || it.id in wanted })
        }

        override fun presets() = PresetExchange.file(graph.book.presets.value.value.presets, "AMR ${BuildConfig.VERSION_NAME}", java.time.Instant.now().toString())
        override suspend fun addPresets(text: String): Int = try {
            graph.book.addPresets(PresetExchange.read(text)).size
        } catch (_: PresetFormatException) {
            0
        }

        override fun page(): ByteArray = context.assets.open("transfer/index.html").use { it.readBytes() }

        override fun receive(name: String, size: Long): TransferSource.Upload? {
            // An import needs the file, what it unpacks to and what it stores beside each other.
            if (context.cacheDir.usableSpace < size * 2 + (256L shl 20)) return null
            val number = names.incrementAndGet()
            val label = name.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' && it !in ":*?\"<>|" }.trim().take(120).ifEmpty { "MOD $number" }
            folder.mkdirs()
            return object : TransferSource.Upload {
                override val id = number.toString()
                override val file = File(folder, "$number.part")
                private var shown = 0L

                init {
                    _state.update { it.copy(received = it.received + ReceivedFile(id, label, size)) }
                }

                override fun progress(done: Long) {
                    if (done < size && done - shown < (1 shl 20)) return
                    shown = done
                    _state.update { state -> state.copy(received = state.received.map { if (it.id == id) it.copy(done = done) else it }) }
                }

                override fun finish(complete: Boolean) {
                    if (complete) arrived(file, label) else {
                        file.delete()
                        _state.update { state -> state.copy(received = state.received.filter { it.id != id }) }
                    }
                }
            }
        }
    }

    private val waiting = ArrayList<Pair<File, String>>()
    private var offering: Job? = null

    /** Files sent one after the other are one import. */
    @Synchronized
    private fun arrived(file: File, label: String) {
        waiting += file to label
        offering?.cancel()
        offering = scope.launch(Dispatchers.IO) {
            delay(1200)
            // One question at a time: not while something is being imported or named.
            while (graph.operations.busy || server?.active?.let { it > 0 } == true) delay(500)
            val files = synchronized(this@LanTransfer) { waiting.toList().also { waiting.clear() } }
            if (files.isEmpty()) return@launch
            import(files.map { it.first }, files.map { it.second })
            // The import reads them where they are, and again after a password was asked for. Between two steps it
            // looks idle for a moment.
            var idle = 0
            while (idle < 3) {
                delay(1000)
                idle = if (importing()) 0 else idle + 1
            }
            files.forEach { it.first.delete() }
        }
    }

    private companion object {
        val order = listOf("wlan", "swlan", "ap", "eth", "rndis", "usb", "ncm")
    }
}
