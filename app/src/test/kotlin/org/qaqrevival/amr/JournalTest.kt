package org.qaqrevival.amr

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.core.LogFilter
import org.qaqrevival.amr.core.OperationLog
import java.io.StringWriter

class JournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun identifiesTheLastRecordedBuildBeforePackageReplacement() {
        var time = 100L
        val log = OperationLog(temp.newFile()) { time++ }
        log.info("apply\nAMR 1.2.1 (99, 508c42d) · Java heap limit=123 bytes")
        log.info("done · apply\nAMR 1.2.2 (104, b648637)\nJava heap sampledPeak=123 bytes")
        log.info("apply\nAMR 1.2.3 (106, a2fbd54) · Java heap limit=123 bytes")
        assertEquals("1.2.2", log.lastBuildBefore(102))
        assertNull(log.lastBuildBefore(100))
    }

    @Test fun heapSampleAndBuildAreExportedEvenWhenAnOperationFails() = kotlinx.coroutines.runBlocking {
        val log = OperationLog(temp.newFile())
        val error = runCatching { log.measure("apply") { error("fixture") } }.exceptionOrNull()
        assertEquals("fixture", error?.message)
        val output = StringWriter()
        log.export(LogFilter(), output)
        assertTrue(output.toString().contains("AMR ${BuildConfig.VERSION_NAME}"))
        assertTrue(output.toString().contains("Java heap limit="))
        assertTrue(output.toString().contains("sampledPeak="))
    }

    @Test fun retainsAndSearchesOlderEntriesAcrossRestartAndExpiresOnlyByAge() {
        val file = temp.newFile()
        var now = 1_800_000_000_000L
        file.writeText("""{"time":$now,"level":"I","message":"old layout"}""" + "\n")
        val log = OperationLog(file) { now }
        log.setRetention(0)
        repeat(2300) { log.info("干员 $it\n" + "模型".repeat(46), "Import") }
        log.error("fail\n" + "日志".repeat(14560), IllegalStateException("test exception"), "Apply")
        assertTrue(file.length() > 512 * 1024)
        val reload = OperationLog(file) { now }
        assertEquals(2302, reload.read(LogFilter(), 3000).size)
        assertEquals("AMR", reload.read(LogFilter(query = "old layout"), 1).single().tag)
        assertTrue(reload.read(LogFilter("E"), 10).single().message.contains("IllegalStateException"))
        assertEquals(2300, reload.read(LogFilter(query = "import"), 3000).size)
        val output = StringWriter()
        reload.export(LogFilter(query = "干员 2299"), output)
        assertTrue(output.toString().contains("干员 2299"))
        assertFalse(output.toString().contains("old layout"))
        now += 10 * 86400000L
        reload.setRetention(0)
        reload.warn("missing")
        reload.setRetention(30)
        assertEquals(2303, reload.read(LogFilter(), 3000).size)
        reload.setRetention(7)
        assertEquals("missing", reload.read(LogFilter(), 3000).single().message)
        reload.clear()
        assertTrue(reload.read(LogFilter(), 10).isEmpty())
    }
}
