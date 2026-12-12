package com.bromano.mobile.perf.profilers

import com.github.ajalt.clikt.core.PrintMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class BenchmarkInstrumentationTest {
    @Test
    fun `waits for Activity Manager registration but never retries a permission error`(
        @TempDir directory: Path,
    ) {
        for (reason in listOf("Unknown process", "Permission denied")) {
            val script =
                """
                pidof() { [ -e running ] && echo 42 || echo 10; }
                am() {
                    echo "${'$'}3" >> attempts
                    [ -e failed ] && return 0
                    touch failed
                    echo "$reason" >&2
                    return 1
                }
                ${withHeapDump("sh -c 'touch running && sleep 0.6'", "app", "capture.hprof")}
                """.trimIndent()
            val work = Files.createDirectory(directory.resolve(reason))
            val process = ProcessBuilder("sh", "-c", script).directory(work.toFile()).start()
            assertEquals(0, process.waitFor())
            val errors = process.errorStream.bufferedReader().use { it.readText() }
            assertContains(errors, reason)
            val retry = reason == "Unknown process"
            assertEquals(retry, "MPERF_HEAP_OK" in errors)
            assertEquals(if (retry) listOf("42", "42") else listOf("42"), Files.readAllLines(work.resolve("attempts")))
        }
    }

    @Test
    fun `accepts a completed test and rejects skipped failed and missing tests even with result code minus one`() {
        val success = "INSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_CODE: -1"
        validateBenchmarkInstrumentationOutput(success)
        for (failure in listOf("FAILURES!!!", "INSTRUMENTATION_STATUS_CODE: -2", "INSTRUMENTATION_STATUS_CODE: -3")) {
            val error = assertThrows<PrintMessage> { validateBenchmarkInstrumentationOutput("$failure\n$success") }
            assertEquals(1, error.statusCode)
        }
        assertThrows<PrintMessage> { validateBenchmarkInstrumentationOutput("INSTRUMENTATION_CODE: -1") }
        assertThrows<PrintMessage> { validateBenchmarkInstrumentationOutput("INSTRUMENTATION_STATUS_CODE: 0") }
        assertThrows<PrintMessage> { validateBenchmarkInstrumentationOutput(success, exitCode = 1) }
    }

    @Test
    fun `rejects partial or unrelated heap data`(
        @TempDir directory: Path,
    ) {
        val heap = directory.resolve("app.hprof")
        val header = "JAVA PROFILE 1.0.3\u0000".encodeToByteArray()
        val end = byteArrayOf(0x2c) + ByteArray(8)
        Files.write(heap, header + ByteArray(64))
        assertThrows<IllegalStateException> { validateHeapDump(heap) }
        Files.write(heap, ByteArray(64) + end)
        assertThrows<IllegalStateException> { validateHeapDump(heap) }
        Files.write(heap, header + ByteArray(64) + end)
        validateHeapDump(heap)
    }

    @Test
    fun `unwraps one AndroidX protobuf while leaving raw traces alone`(
        @TempDir directory: Path,
    ) {
        val path = directory.resolve("output.perfetto-trace")
        val bytes = byteArrayOf(10, 2, 8, 1)
        ZipOutputStream(Files.newOutputStream(path)).use {
            it.putNextEntry(ZipEntry("Trace_output.pb"))
            it.write(bytes)
        }
        repeat(2) {
            unpackPerfettoTrace(path)
            assertContentEquals(bytes, Files.readAllBytes(path))
        }
    }
}
