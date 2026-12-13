package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IosFaultCollectorTest {
    @Test
    fun `failed replacement preserves the previous capture and private diagnostics separately`(
        @TempDir root: Path,
    ) {
        val collector = IosFaultCollector(root)
        val output = root.resolve("session")
        collector.stageCapture(output, overwrite = false) { Files.writeString(it.resolve("report.html"), "complete") }

        assertFailsWith<IllegalStateException> {
            collector.stageCapture(output, overwrite = true) {
                Files.writeString(it.resolve("xctrace.stdout.log"), "saving trace")
                Files.createDirectory(it.resolve("faults.trace"))
                error("failed export")
            }
        }

        assertEquals("complete", Files.readString(output.resolve("report.html")))
        val partial = root.listDirectoryEntries(".session.partial-*").single()
        assertTrue(Files.isDirectory(partial.resolve("faults.trace")))
        assertEquals("saving trace", Files.readString(partial.resolve("xctrace.stdout.log")))
    }

    @Test
    fun `setup failure leaves no capture directory`(
        @TempDir root: Path,
    ) {
        assertFailsWith<IllegalStateException> {
            IosFaultCollector(root).stageCapture(root.resolve("session"), overwrite = false) {
                error("no target")
            }
        }
        assertTrue(root.listDirectoryEntries().isEmpty())
    }
}
