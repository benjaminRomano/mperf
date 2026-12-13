package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.tools.NativeTraceProcessor
import com.bromano.mobile.perf.utils.Processes
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AndroidCpuSamplesTest {
    private val startup = AndroidFaultProcessor.Startup(3, 100, 200, "cold", 200, "first_frame")

    @Test fun `cold fault sampling is scoped and batched`() {
        val config = AndroidCpuSamples.config("com.example.app", 4096)
        assertTrue("target_cmdline: \"com.example.app\"" in config)
        assertTrue("frequency: 100" in config)
        assertTrue("ring_buffer_read_period_ms: 1000" in config)
        assertTrue("ring_buffer_pages: 2048" in config)
        assertTrue("remote_descriptor_timeout_ms: 1000" in config)
        assertTrue("ring_buffer_pages: 512" in AndroidCpuSamples.config("com.example.app", 16384))
    }

    @Test fun `unavailable stacks and device loss warn without inventing target samples`() {
        val metadata = mutableMapOf<String, Any?>("warnings" to listOf("existing"))
        repeat(2) { AndroidCpuSamples.export(metadata, 42, startup, lost = 11, skipped = 17) { emptyList() } }
        assertEquals(11L, metadata["cpu_lost_records"])
        assertEquals(17L, metadata["cpu_skipped_samples"])
        assertEquals(emptyList<Any>(), metadata["cpu_samples"])
        val warnings = metadata["warnings"] as List<*>
        assertEquals(4, warnings.size)
        assertTrue(warnings.any { "device-wide" in it.toString() })
        assertTrue(warnings.any { "No named CPU stacks" in it.toString() })
    }

    @Test fun `a successful replay clears only previous CPU diagnostics`(
        @TempDir directory: Path,
    ) {
        val original = listOf("Perfetto ftrace warning", "CPU topology warning")
        val metadata = mutableMapOf<String, Any?>("warnings" to original)
        AndroidCpuSamples.export(metadata, 42, startup, lost = 11, skipped = 17) { error("read failed") }
        assertEquals(6, (metadata["warnings"] as List<*>).size)

        val path = directory.resolve("capture_metadata.json")
        Json.write(path, metadata)
        val replay = Json.readMap(path)
        AndroidCpuSamples.export(replay, 42, startup, lost = 0) {
            listOf(mapOf("symbol" to "app.load", "hits" to "1", "first_ns" to "150", "after_end" to "0"))
        }
        assertEquals(original, replay["warnings"])
        assertEquals(1, (replay["cpu_samples"] as List<*>).size)
    }

    private fun nativeSamples(
        directory: Path,
        tables: String,
    ): Map<String, Any?> {
        assumeTrue(java.lang.Boolean.getBoolean("mperf.integration.enabled"), "Uses the pinned native Perfetto binary")
        val trace = Files.createFile(directory.resolve("empty.trace"))
        val processor = NativeTraceProcessor().materialize()
        val metadata = mutableMapOf<String, Any?>()
        AndroidCpuSamples.export(metadata, 42, startup, 0) { sql ->
            val query =
                """
                WITH RECURSIVE android_startup_processes(startup_id, upid) AS (VALUES (3,10), (3,20), (2,30)),
                process(upid, pid) AS (VALUES (10,42), (20,99), (30,42)),
                thread(utid, upid, is_main_thread) AS (VALUES (1,10,1), (2,20,1), (3,30,1), (4,10,0)),
                $tables,
                stack_profile_mapping(id, name) AS (VALUES (1,'/lib/a.so'), (2,'/base.odex')),
                ${sql.substringAfter("WITH RECURSIVE ")}
                """.trimIndent()
            val csv = directory.resolve("query.csv")
            Files.writeString(csv, Processes.run(listOf(processor.toString(), "-Q", query, trace.toString())).stdout.trimStart())
            Csv.read(csv)
        }
        return metadata
    }

    @Test fun `only samples from the startup process and time window count once per symbol`(
        @TempDir directory: Path,
    ) {
        val metadata =
            nativeSamples(
                directory,
                """
                perf_sample(id, utid, ts, callsite_id) AS (
                  VALUES (1,1,99,1), (2,1,100,1), (3,1,199,3), (4,1,200,1), (5,2,101,1), (6,3,101,1), (7,1,102,NULL), (8,4,201,3)
                ), stack_profile_callsite(id, frame_id, parent_id) AS (VALUES (1,1,2), (2,1,3), (3,2,NULL)),
                stack_profile_frame(id, name, deobfuscated_name, mapping) AS (VALUES (1,'native',NULL,1), (2,'x','App.load',2))
                """.trimIndent(),
            )
        val after = (metadata["post_launch_workers"] as List<*>).single() as Map<*, *>
        assertEquals("App.load", after["name"])
        assertEquals(1, after["count"])
        assertEquals(
            listOf(
                mapOf("name" to "App.load", "count" to 2, "firstMs" to 0.0, "file" to null),
                mapOf("name" to "native", "count" to 1, "firstMs" to 0.0, "file" to "/lib/a.so"),
            ),
            metadata["cpu_samples"],
        )
    }

    @Test fun `a large startup cannot exhaust the worker symbol budget`(
        @TempDir directory: Path,
    ) {
        val metadata =
            nativeSamples(
                directory,
                """
                ids(i) AS (VALUES (1) UNION ALL SELECT i+1 FROM ids WHERE i<6001),
                perf_sample(id, utid, ts, callsite_id) AS (
                  SELECT i, 4, CASE WHEN i<=4000 THEN 150 ELSE 200 END, i FROM ids
                ), stack_profile_callsite(id, frame_id, parent_id) AS (SELECT i, i, NULL FROM ids),
                stack_profile_frame(id, name, deobfuscated_name, mapping) AS (SELECT i, 'method'||i, NULL, 2 FROM ids)
                """.trimIndent(),
            )
        assertEquals(2000, (metadata["cpu_samples"] as List<*>).size)
        val workers = metadata["post_launch_workers"] as List<*>
        assertEquals(2000, workers.size)
        assertEquals("method4001", (workers.first() as Map<*, *>)["name"])
    }
}
