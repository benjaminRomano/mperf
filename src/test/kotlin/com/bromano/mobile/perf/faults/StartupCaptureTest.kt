package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartupCaptureTest {
    @TempDir
    lateinit var dir: Path

    @Test fun `count pages once and keep only observed reads on the app image`() {
        fun hit(
            time: Int,
            op: String,
            page: Int = 0,
        ) = mapOf(
            "source" to "file",
            "page" to page,
            "time" to time,
            "detail" to mapOf("VM operation" to op, "VM operation duration (µs)" to 250.0),
            "mainThread" to true,
            "major" to (op == "File Backed Page In"),
            "pageCode" to listOf("_launch"),
        )

        val capture =
            startupCapture(
                dir,
                mapOf(
                    "provenance" to mapOf("bundle_id" to "app", "settle_seconds" to 1),
                    "pageSize" to 16384,
                    "sources" to mapOf("file" to mapOf("label" to "app.dylib", "app" to true)),
                    "events" to listOf(hit(10, "File Backed Page In"), hit(1, "Page Cache Hit"), hit(2, "Zero Fill", 1)),
                ),
            )
        capture.save(dir)
        assertEquals(capture, StartupCapture.read(dir.resolve("capture.json")))
        assertEquals(1.0, capture.pages.single().firstMs)
        assertEquals(1, capture.pages.single().reads)
        assertEquals(1.0, capture.metrics["appCacheHits"])
        assertEquals(1.0, capture.metrics["mainPageIns"])
        assertEquals(0.25, capture.metrics["mainVmMs"])
        val missing = capture.pages.single().copy(mainReadMs = null)
        val other = capture.copy(id = "another", pages = listOf(missing))
        assertNull(
            analyzeStartup(listOf(capture, other))
                .baseline.pages
                .single()
                .mainVmMs,
        )
        val idle = other.copy(pages = listOf(missing.copy(mainReads = 0)))
        assertEquals(
            0.25,
            analyzeStartup(listOf(capture, idle))
                .baseline.pages
                .single()
                .mainVmMs,
        )
        assertNull(capture.metrics["startupMs"])
        assertNull(capture.metrics["mainIoWaitMs"])
        assertFailsWith<IllegalArgumentException> { capture.copy(version = 9) }
    }

    @Test fun `prioritize a later main thread read without attributing device wait time to a page`() {
        val hits =
            listOf(false, true).mapIndexed { page, main ->
                mapOf("source" to "file", "page" to page, "time" to page, "fileBacked" to true, "major" to true, "mainThread" to main)
            }
        val capture =
            startupCapture(
                dir,
                mapOf(
                    "provenance" to mapOf("package" to "app"),
                    "pageSize" to 4096,
                    "sources" to mapOf("file" to mapOf("label" to "base.apk", "app" to true)),
                    "events" to hits,
                ),
            )
        val group = analyzeStartup(listOf(capture)).baseline
        assertEquals(listOf(1L, 0L), group.pages.map { it.page })
        assertEquals(1.0, capture.metrics["mainPageIns"])
        assertEquals(2.0, capture.metrics["appPageIns"])
        assertNull(group.pages.first().mainVmMs)
        assertNull(capture.metrics["mainIoWaitMs"])
    }

    @Test fun `assign CPU methods by first sample and keep later workers out of exports`() {
        val frames =
            listOf(1, 5, 10).map {
                mapOf("name" to "app.Run.method$it", "firstMs" to it, "count" to 4)
            }

        fun capture(meta: Map<String, Any>) =
            startupCapture(
                dir,
                mapOf(
                    "pageSize" to 4096,
                    "sources" to emptyMap<String, Any>(),
                    "provenance" to meta + mapOf("cpu_samples" to frames),
                ),
            )
        val android =
            capture(
                mapOf(
                    "package" to "app",
                    "startup" to
                        mapOf(
                            "ts" to 1000,
                            "activity_start_ts" to 5001000,
                            "first_frame_ts_end" to 10001000,
                            "end_marker" to "reportFullyDrawn",
                        ),
                    "post_launch_workers" to listOf(mapOf("name" to "app.late", "firstMs" to 40, "count" to 5)),
                ),
            )
        val group = analyzeStartup(listOf(android)).baseline
        assertEquals(
            listOf("Application initialization", "First frame", "First frame to fully drawn", "Worker after startup window"),
            group.methods.map { it.phase },
        )
        assertTrue(group.rules.isEmpty())
        val ios =
            capture(
                mapOf(
                    "bundle_id" to "app",
                    "phases" to listOf(mapOf("name" to "UIKit", "startMs" to 5, "endMs" to 10)),
                ),
            )
        assertEquals(listOf(null, "UIKit", null), ios.samples.map { it.phase })
    }

    @Test fun `separate the first frame clock from system reads and main thread I O wait`() {
        val capture =
            startupCapture(
                dir,
                mapOf(
                    "provenance" to mapOf("package" to "app", "pid" to 4, "startup" to mapOf("duration_ns" to 123000000)),
                    "pageSize" to 4096,
                    "sources" to emptyMap<String, String>(),
                    "io" to
                        mapOf(
                            "block" to
                                listOf("block_rq_issue", "block_io_start").map {
                                    mapOf("event" to it, "rwbs" to "RA", "bytes" to "2048")
                                },
                            "blocking" to
                                listOf("4", "5").map {
                                    mapOf("tid" to it, "io_wait" to "1", "startup_overlap_ns" to "3500000")
                                },
                        ),
                ),
            )
        assertEquals(123.0, capture.metrics["startupMs"])
        assertEquals(2048.0, capture.metrics["systemReadBytes"])
        assertEquals(3.5, capture.metrics["mainIoWaitMs"])
    }
}
