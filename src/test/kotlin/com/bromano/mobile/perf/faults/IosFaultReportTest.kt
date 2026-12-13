package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IosFaultReportTest {
    @TempDir
    lateinit var output: Path

    @Test
    fun `rejects malformed metadata counts and non-page-sized units`() {
        Json.write(output.resolve("capture_metadata.json"), mapOf("schema_version" to 1))
        Json.write(output.resolve("page_fault_stats.json"), mapOf("event_count" to 1, "page_size_bytes" to 16384))
        Csv.write(output.resolve("page_fault_events.csv"), listOf("event_index"), emptyList())
        assertFailsWith<IllegalArgumentException> { IosFaultReport(output).reportRun(output) }
        Json.write(output.resolve("page_fault_stats.json"), mapOf("event_count" to 0, "page_size_bytes" to 123))
        assertFailsWith<IllegalArgumentException> { IosFaultReport(output).reportRun(output) }
        Json.write(output.resolve("page_fault_stats.json"), mapOf("event_count" to 0, "page_size_bytes" to 16384))
        assertEquals("Cache: not prepared; no cold-cache claim.", IosFaultReport(output).reportRun(output)["cache"])
        Json.write(output.resolve("capture_metadata.json"), mapOf("schema_version" to 99))
        assertFailsWith<IllegalArgumentException> { IosFaultReport(output).reportRun(output) }
    }

    @Test
    fun `only a unique target Main Thread label identifies the main TID`() {
        Json.write(output.resolve("capture_metadata.json"), mapOf("schema_version" to 1, "target_pid" to 42))
        val events = mutableListOf<Map<String, Any>>()

        fun event(
            thread: String,
            tid: Int,
            pid: Int = 42,
        ) {
            events +=
                mapOf(
                    "event_index" to events.size,
                    "time_since_first_fault_ms" to events.size,
                    "duration_ns" to 1,
                    "fault_class" to "Minor",
                    "address_hex" to "0xff",
                    "thread" to thread,
                    "tid" to tid,
                    "pid" to pid,
                )
        }

        fun markers(): List<Any?> {
            Csv.write(output.resolve("page_fault_events.csv"), events.first().keys.toList(), events)
            Json.write(output.resolve("page_fault_stats.json"), mapOf("event_count" to events.size, "page_size_bytes" to 16384))
            val rows = IosFaultReport(output).reportRun(output)["events"] as List<*>
            return rows.map { (it as Map<*, *>)["mainThread"] }
        }

        event("Main Thread Worker", 2)
        event("", 7)
        event("Main Thread", 8, pid = 21)
        assertEquals(listOf(null, null, null), markers())
        event("Main Thread (0x7) (Example, pid: 42)", 7)
        assertEquals(listOf(false, true, null, true), markers())
        event("Main Thread", 9)
        assertEquals(List(5) { null }, markers())
    }
}
