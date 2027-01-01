package org.qaqrevival.amr.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** Loading another preview during import or merge can double the peak heap.
 * Hold this per bundle, never across a batch or a review prompt. */
internal val bundleWorkLock = Mutex()

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = false
}

object Hashes {
    fun md5(bytes: ByteArray): String = hex(MessageDigest.getInstance("MD5").digest(bytes))
    fun sha1(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-1").digest(bytes))
    fun sha256(text: String): String = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    fun digest(algorithm: String, input: InputStream): String {
        val md = MessageDigest.getInstance(algorithm)
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            md.update(buffer, 0, n)
        }
        return hex(md.digest())
    }

    fun file(algorithm: String, file: File): String = file.inputStream().use { digest(algorithm, it) }

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4]).append(HEX[v and 15])
        }
    }

    private const val HEX = "0123456789abcdef"
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var index = 0
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return String.format(Locale.ROOT, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[index])
}

/** Writes [file] through a sibling temp file so readers never see half a file. */
fun File.writeAtomically(bytes: ByteArray) = writeAtomically { it.write(bytes) }

internal fun File.writeAtomically(write: (java.io.OutputStream) -> Unit) = writeAtomically(sync = false, write)

/** @param sync has it on the disk when this returns, for what is about to be the only copy. */
internal fun File.writeAtomically(sync: Boolean, write: (java.io.OutputStream) -> Unit) {
    parentFile?.mkdirs()
    val temp = File(parentFile, ".$name.tmp")
    temp.outputStream().use { out ->
        write(out)
        if (sync) runCatching { out.fd.sync() }
    }
    if (!temp.renameTo(this)) {
        delete()
        if (!temp.renameTo(this)) throw java.io.IOException("Cannot write $path")
    }
}

private val File.previous get() = File(parentFile, "$name.bak")

/** For records nothing else can restore: on the disk before it counts, with the one before kept beside it. */
internal fun File.writeDurably(write: (java.io.OutputStream) -> Unit) {
    parentFile?.mkdirs()
    val temp = File(parentFile, ".$name.tmp")
    java.io.FileOutputStream(temp).use { out ->
        write(out)
        out.flush()
        // Not every file system knows this. The rename below still keeps the file whole.
        runCatching { out.fd.sync() }
    }
    if (isFile) {
        previous.delete()
        renameTo(previous)
    }
    if (!temp.renameTo(this)) throw java.io.IOException("Cannot write $path")
}

/** Reads what [writeDurably] wrote; the copy before it when the file is damaged or gone, null without either. */
internal fun <T : Any> File.readDurably(read: (InputStream) -> T): T? =
    listOf(this, previous).firstNotNullOfOrNull { file -> if (!file.isFile) null else runCatching { file.inputStream().use(read) }.getOrNull() }

fun File.writeTextAtomically(text: String) = writeAtomically(text.toByteArray(Charsets.UTF_8))

fun newId(): String {
    val bytes = ByteArray(6)
    java.security.SecureRandom().nextBytes(bytes)
    return Hashes.hex(bytes)
}
