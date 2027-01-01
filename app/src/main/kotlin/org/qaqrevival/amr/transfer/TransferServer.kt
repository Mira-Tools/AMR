package org.qaqrevival.amr.transfer

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.qaqrevival.amr.core.AppJson
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** What the server gives out and takes in. Ids are looked up, never put into a path. */
interface TransferSource {
    fun hello(): HelloReply
    fun mods(): List<RemoteMod>
    /** The bundle of a version of the library, or null for an id it does not have. */
    fun file(id: String): File?
    fun preview(id: String, index: Int): File?
    suspend fun pack(ids: List<String>, out: OutputStream)
    fun presets(): String
    /** Returns how many were added; none for a text that has no presets. */
    suspend fun addPresets(text: String): Int
    /** A place for a file of [size] bytes the sender calls [name]; null when there is no room for it. */
    fun receive(name: String, size: Long): Upload?
    /** The page a browser gets. */
    fun page(): ByteArray

    interface Upload {
        val id: String
        val file: File
        fun progress(done: Long)
        /** [complete] is false when the sender stopped or the content is not what it said. */
        fun finish(complete: Boolean)
    }
}

/**
 * The exchange with a computer over the local network, described in `docs/lan-transfer.md`: plain
 * HTTP, one request to a connection, open only while its page is. Every request but the one for
 * the empty page carries the key shown on the phone, in a header.
 */
class TransferServer(
    private val source: TransferSource, val key: String, private val changed: () -> Unit = {},
    /** Whether an address of this phone is one of the local network's. Mobile networks hand out private addresses too. */
    private val offered: (InetAddress) -> Boolean = { true },
) {
    private var socket: ServerSocket? = null
    private val workers = Executors.newFixedThreadPool(WORKERS) { task -> Thread(task, "amr-transfer").apply { isDaemon = true } }
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val refused = ConcurrentHashMap<InetAddress, AtomicInteger>()
    private val wrong = AtomicInteger()
    private val tickets = ConcurrentHashMap<String, List<String>>()
    private val requests = AtomicInteger()
    private val bytes = AtomicLong()

    val port: Int get() = socket?.localPort ?: 0
    val active: Int get() = requests.get()
    val sent: Long get() = bytes.get()

    /** Listens on [preferred] when it is free, else on any port. */
    @Synchronized
    fun start(preferred: Int = PORT) {
        if (socket != null) return
        val server = try {
            ServerSocket(preferred, 32)
        } catch (_: IOException) {
            ServerSocket(0, 32)
        }
        socket = server
        Thread({ accept(server) }, "amr-transfer-accept").apply { isDaemon = true }.start()
    }

    /** Takes no more requests; [start] listens again with the same key. */
    @Synchronized
    fun pause() {
        socket?.close()
        socket = null
    }

    fun stop() {
        pause()
        for (connection in open) runCatching { connection.close() }
        tickets.clear()
        workers.shutdown()
    }

    private fun accept(server: ServerSocket) {
        while (true) {
            val connection = try {
                server.accept()
            } catch (_: SocketException) {
                return
            } catch (_: IOException) {
                continue
            }
            if (!isLocal(connection.inetAddress) || !offered(connection.localAddress) || open.size >= CONNECTIONS) {
                runCatching { connection.close() }
                continue
            }
            open += connection
            try {
                workers.execute { serve(connection) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                open -= connection
                runCatching { connection.close() }
            }
        }
    }

    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: InputStream, val length: Long?)

    private class Refusal(val code: Int, val text: String) : Exception(text)

    private fun serve(connection: Socket) {
        // Browsers keep spare connections open without asking anything. Those are not work under way.
        var asked = false
        try {
            connection.use {
                it.soTimeout = TIMEOUT
                it.tcpNoDelay = true
                val input = BufferedInputStream(it.getInputStream(), 64 * 1024)
                val out = BufferedOutputStream(it.getOutputStream(), 64 * 1024)
                val reply = Reply(out)
                try {
                    val request = read(input)
                    asked = true
                    requests.incrementAndGet()
                    changed()
                    if (request.headers["expect"].equals("100-continue", true) && authorized(request, it.inetAddress)) {
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                        out.flush()
                    }
                    route(request, it.inetAddress, reply)
                } catch (e: Refusal) {
                    if (!reply.started) reply.text(e.code, e.text)
                } catch (_: Exception) {
                    if (reply.started) {
                        // An archive has no stated length. Only a broken connection tells the other side that this is not all of it.
                        it.setSoLinger(true, 0)
                        return
                    }
                    reply.text(500, "Failed")
                }
                out.flush()
                // Closing with unread input would take the answer back from the sender.
                it.shutdownOutput()
                it.soTimeout = 1000
                runCatching { val rest = ByteArray(8192); var left = 16; while (left-- > 0 && input.read(rest) >= 0) Unit }
            }
        } catch (_: IOException) {
            // The other side is gone.
        } finally {
            open -= connection
            if (asked) {
                requests.decrementAndGet()
                changed()
            }
        }
    }

    private fun read(input: InputStream): Request {
        var left = MAX_HEAD
        fun line(): String {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw IOException("Closed")
                if (--left < 0) throw Refusal(431, "Too long")
                if (c == '\n'.code) return out.toString().removeSuffix("\r")
                out.append(c.toChar())
            }
        }
        val first = line().split(' ')
        if (first.size != 3 || !first[2].startsWith("HTTP/1.")) throw Refusal(400, "Not HTTP")
        val headers = HashMap<String, String>()
        while (true) {
            val text = line()
            if (text.isEmpty()) break
            val at = text.indexOf(':')
            if (at <= 0) throw Refusal(400, "Bad header")
            headers[text.substring(0, at).trim().lowercase()] = text.substring(at + 1).trim()
        }
        val query = first[1].substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) }
        val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw Refusal(400, "Bad length") }
        return Request(first[0], first[1].substringBefore('?'), query, headers, input, length)
    }

    private fun decode(text: String) = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (_: IllegalArgumentException) {
        throw Refusal(400, "Bad address")
    }

    /** Compared in the same time whatever is wrong with it; a few wrong keys end a sender's tries. */
    private fun authorized(request: Request, from: InetAddress): Boolean {
        if ((refused[from]?.get() ?: 0) >= TRIES || wrong.get() >= ALL_TRIES) throw Refusal(429, "Too many wrong keys")
        val given = request.headers[HEADER].orEmpty().uppercase().filter { it.isLetterOrDigit() }
        if (MessageDigest.isEqual(given.toByteArray(), key.toByteArray())) return true
        if (given.isNotEmpty()) {
            refused.getOrPut(from) { AtomicInteger() }.incrementAndGet()
            wrong.incrementAndGet()
        }
        return false
    }

    private fun route(request: Request, from: InetAddress, reply: Reply) {
        val get = request.method == "GET" || request.method == "HEAD"
        reply.head = request.method == "HEAD"
        if (get && request.path == "/") return reply.bytes(200, "text/html; charset=utf-8", source.page(), page = true)
        if (get && request.path.startsWith("/d/")) {
            // A link for one download, asked for with the key; a browser cannot send a header with it.
            val ids = tickets.remove(request.path.removePrefix("/d/")) ?: throw Refusal(404, "Used or unknown")
            return pack(ids, reply)
        }
        if (!authorized(request, from)) throw Refusal(401, "Key needed")
        val path = request.path.removePrefix("/v1/").takeIf { it != request.path }?.split('/') ?: throw Refusal(404, "Unknown")
        when {
            get && path == listOf("hello") -> json(reply, HelloReply.serializer(), source.hello())
            get && path == listOf("mods") -> json(reply, LibraryReply.serializer(), LibraryReply(source.mods()))
            get && path.size == 3 && path[0] == "mods" && path[2] == "file" -> file(request, reply, source.file(path[1]) ?: throw Refusal(404, "Unknown"))
            get && path.size == 3 && path[0] == "mods" && path[2] == "pack" -> {
                source.file(path[1]) ?: throw Refusal(404, "Unknown")
                pack(listOf(path[1]), reply)
            }
            get && path.size == 4 && path[0] == "mods" && path[2] == "previews" ->
                file(request, reply, path[3].toIntOrNull()?.let { source.preview(path[1], it) } ?: throw Refusal(404, "Unknown"))
            get && path == listOf("presets") -> reply.bytes(200, "application/json; charset=utf-8", source.presets().toByteArray())
            request.method == "POST" && path == listOf("presets") -> {
                val added = runBlocking { source.addPresets(text(request, MAX_TEXT)) }
                if (added == 0) throw Refusal(400, "No presets")
                reply.bytes(201, JSON, """{"added":$added}""".toByteArray())
            }
            request.method == "POST" && path == listOf("tickets") -> {
                val ids = runCatching { AppJson.decodeFromString(TicketRequest.serializer(), text(request, MAX_TEXT)).ids }.getOrNull() ?: throw Refusal(400, "Bad request")
                if (tickets.size > 100) tickets.clear()
                val ticket = randomKey(24)
                tickets[ticket] = ids
                json(reply, TicketReply.serializer(), TicketReply("/d/$ticket"), 201)
            }
            request.method == "POST" && path == listOf("uploads") -> upload(request, reply)
            else -> throw Refusal(if (path.firstOrNull() in KNOWN) 405 else 404, "Unknown")
        }
    }

    private fun <T> json(reply: Reply, serializer: KSerializer<T>, value: T, code: Int = 200) =
        reply.bytes(code, JSON, AppJson.encodeToString(serializer, value).toByteArray())

    private fun text(request: Request, limit: Int): String {
        val length = request.length ?: throw Refusal(411, "Length needed")
        if (length > limit) throw Refusal(413, "Too large")
        val body = request.body.readNBytes(length.toInt())
        if (body.size < length) throw IOException("Closed")
        return body.toString(Charsets.UTF_8)
    }

    private fun pack(ids: List<String>, reply: Reply) {
        // Its length is not known before it is written; the end of the connection is its end.
        reply.start(200, mapOf("Content-Type" to "application/zip", "Content-Disposition" to "attachment; filename=\"AMR-mods.zip\""))
        if (!reply.head) runBlocking { source.pack(ids, reply.counted) }
    }

    private fun file(request: Request, reply: Reply, file: File) {
        val size = file.length()
        val asked = request.headers["range"]?.let { range.matchEntire(it.trim()) }
        var from = 0L
        var to = size - 1
        if (asked != null) {
            val (a, b) = asked.destructured
            if (a.isEmpty() && b.isEmpty()) throw Refusal(400, "Bad range")
            if (a.isEmpty()) from = (size - (b.toLongOrNull() ?: 0)).coerceAtLeast(0) else {
                from = a.toLongOrNull() ?: size
                if (b.isNotEmpty()) to = minOf(to, b.toLongOrNull() ?: to)
            }
            if (from >= size || from > to) return reply.start(416, mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
        }
        val length = to - from + 1
        reply.start(if (asked != null) 206 else 200, buildMap {
            put("Content-Type", "application/octet-stream")
            put("Content-Length", length.toString())
            put("Accept-Ranges", "bytes")
            if (asked != null) put("Content-Range", "bytes $from-$to/$size")
        })
        if (reply.head) return
        java.io.RandomAccessFile(file, "r").use { input ->
            input.seek(from)
            val buffer = ByteArray(256 * 1024)
            var left = length
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) throw IOException("Changed")
                reply.counted.write(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun upload(request: Request, reply: Reply) {
        val size = request.length ?: throw Refusal(411, "Length needed")
        if (size == 0L) throw Refusal(400, "Empty")
        if (size > MAX_UPLOAD) throw Refusal(413, "Too large")
        val target = source.receive(request.query["name"].orEmpty(), size) ?: throw Refusal(507, "No room")
        var complete = false
        try {
            val expected = request.headers["x-content-sha1"]?.lowercase()
            val digest = expected?.let { MessageDigest.getInstance("SHA-1") }
            target.file.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var done = 0L
                while (done < size) {
                    val n = request.body.read(buffer, 0, minOf(size - done, buffer.size.toLong()).toInt())
                    if (n < 0) throw IOException("Closed")
                    out.write(buffer, 0, n)
                    digest?.update(buffer, 0, n)
                    done += n
                    target.progress(done)
                }
            }
            if (digest != null && org.qaqrevival.amr.core.Hashes.hex(digest.digest()) != expected) throw Refusal(422, "Damaged")
            complete = true
        } finally {
            target.finish(complete)
        }
        json(reply, Received.serializer(), Received(target.id, size), 201)
    }

    private inner class Reply(private val out: OutputStream) {
        var head = false
        var started = false
            private set

        val counted = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                bytes.addAndGet(len.toLong())
            }
            override fun flush() = out.flush()
        }

        fun start(code: Int, headers: Map<String, String>) {
            started = true
            val text = StringBuilder("HTTP/1.1 $code ${reasons[code] ?: "Status"}\r\n")
            for ((name, value) in headers + mapOf("Connection" to "close", "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")) {
                text.append(name).append(": ").append(value).append("\r\n")
            }
            out.write(text.append("\r\n").toString().toByteArray())
        }

        fun bytes(code: Int, type: String, body: ByteArray, page: Boolean = false) {
            val headers = mapOf("Content-Type" to type, "Content-Length" to body.size.toString())
            start(code, if (page) headers + ("Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src blob:; frame-ancestors 'none'") else headers)
            if (!head) counted.write(body)
        }

        fun text(code: Int, text: String) = bytes(code, JSON, """{"error":"$text"}""".toByteArray())
    }

    companion object {
        const val PORT = 38311
        const val PROTOCOL = 1
        const val HEADER = "x-amr-key"
        const val MAX_UPLOAD = 16L * 1024 * 1024 * 1024
        private const val JSON = "application/json; charset=utf-8"
        private const val MAX_HEAD = 32 * 1024
        private const val MAX_TEXT = 4 * 1024 * 1024
        private const val TIMEOUT = 30_000
        private const val WORKERS = 6
        private const val CONNECTIONS = 32
        private const val TRIES = 10
        private const val ALL_TRIES = 100
        private val KNOWN = setOf("hello", "mods", "presets", "tickets", "uploads")
        private val range = Regex("""bytes=(\d*)-(\d*)""")
        private val reasons = mapOf(200 to "OK", 201 to "Created", 206 to "Partial Content", 400 to "Bad Request", 401 to "Unauthorized",
            404 to "Not Found", 405 to "Method Not Allowed", 411 to "Length Required", 413 to "Content Too Large", 416 to "Range Not Satisfiable",
            422 to "Unprocessable Content", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large", 500 to "Internal Server Error", 507 to "Insufficient Storage")

        /** Letters and digits that are not mistaken for one another when they are typed. */
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        fun randomKey(length: Int = 8): String {
            val random = SecureRandom()
            return String(CharArray(length) { LETTERS[random.nextInt(LETTERS.length)] })
        }

        /** Of the same network, by address: nothing that came over the internet or a mobile network. */
        fun isLocal(address: InetAddress): Boolean = address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            address is java.net.Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc
    }
}
