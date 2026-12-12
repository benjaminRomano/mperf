package com.bromano.mobile.perf.profilers

import com.github.ajalt.clikt.core.PrintMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class BenchmarkInstrumentationTest {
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
