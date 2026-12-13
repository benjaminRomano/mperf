package com.bromano.mobile.perf.utils

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class XcTraceTest {
    @Test
    fun `retries a crashed XPath export with a clean file and removes it after reading`() {
        val input = Path.of("input with spaces.trace")
        val xpath = "/trace-toc/run/data/table[@schema='time-profile']"
        lateinit var output: Path
        var attempts = 0

        fun execute(args: List<String>) {
            output = Path.of(args.last())
            assertEquals(XcTrace.command("export", "--input", input.toString(), "--xpath", xpath, "--output", output.toString()), args)
            assertFalse(Files.exists(output))
            if (++attempts == 1) {
                Files.writeString(output, "partial")
                throw CommandFailure(args, CommandResult(139, "", "segmentation fault"))
            }
            Files.writeString(output, "<trace-query-result/>")
        }

        val xml = XcTrace.withExport(input, xpath, ::execute) { Files.readString(it) }
        assertEquals("<trace-query-result/>", xml)
        assertEquals(2, attempts)
        assertFalse(Files.exists(output))
    }

    @Test
    fun `cleans up a failed TOC export without retrying ordinary errors`() {
        lateinit var output: Path
        var attempts = 0

        fun execute(args: List<String>) {
            output = Path.of(args.last())
            assertEquals(listOf("--toc", "--output", output.toString()), args.takeLast(3))
            attempts++
            Files.writeString(output, "partial")
            throw CommandFailure(args, CommandResult(1, "", "invalid trace"))
        }

        assertThrows<CommandFailure> {
            XcTrace.withExport(Path.of("input.trace"), execute = ::execute) { error("unexpected read") }
        }
        assertEquals(1, attempts)
        assertFalse(Files.exists(output))
    }
}
