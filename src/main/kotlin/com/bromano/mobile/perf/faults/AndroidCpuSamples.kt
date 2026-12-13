package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.profilers.perfetto.cpuDataSource
import com.bromano.mobile.perf.utils.Logger
import com.google.protobuf.TextFormat
import perfetto.protos.traceConfig

internal object AndroidCpuSamples {
    fun config(
        packageName: String,
        pageSize: Int,
    ): String = "\n" + TextFormat.printer().printToString(traceConfig { dataSources += cpuDataSource(packageName, pageSize) })

    private const val NO_STACKS = "No named CPU stacks for the startup process and window. Sampling requires Android 13+."
    private const val READ_FAILURE = "Could not read startup CPU samples. "

    private fun skippedWarning(count: Number) = "Perfetto skipped $count CPU samples device-wide. The startup profile may be incomplete."

    private fun lostWarning(count: Number) = "Perfetto lost $count CPU profiling records device-wide. Loss per process is unknown."

    fun export(
        metadata: MutableMap<String, Any?>,
        pid: Long,
        startup: AndroidFaultProcessor.Startup,
        lost: Long,
        skipped: Long = 0,
        query: (String) -> List<Map<String, String>>,
    ) {
        val warnings = mutableListOf<String>()
        val previous =
            listOfNotNull(
                NO_STACKS,
                (metadata.put("cpu_lost_records", lost) as? Number)?.let(::lostWarning),
                (metadata.put("cpu_skipped_samples", skipped) as? Number)?.let(::skippedWarning),
            )
        if (skipped > 0) warnings += skippedWarning(skipped)
        if (lost > 0) warnings += lostWarning(lost)
        val (samples, background) =
            try {
                val rows = query(sql(pid, startup))

                fun frames(rows: List<Map<String, String>>) =
                    rows.map { row ->
                        mapOf(
                            "name" to row.getValue("symbol"),
                            "count" to row.getValue("hits").toInt(),
                            "firstMs" to (row.getValue("first_ns").toLong() - startup.start) / 1e6,
                            "file" to row["file"]?.takeIf { it.isNotBlank() },
                        )
                    }
                val (during, after) = rows.partition { it["after_end"] != "1" }
                frames(during) to frames(after)
            } catch (failure: Exception) {
                if (failure is InterruptedException) throw failure
                warnings += READ_FAILURE + failure.message
                emptyList<Map<String, Any?>>() to emptyList()
            }
        if (samples.isEmpty()) warnings += NO_STACKS
        warnings.forEach { Logger.warning(it) }
        metadata["cpu_samples"] = samples
        metadata["post_launch_workers"] = background
        val existing = (metadata["warnings"] as? List<*>).orEmpty()
        metadata["warnings"] = existing.filterNot { it in previous || it is String && it.startsWith(READ_FAILURE) } + warnings
    }

    // Count a method once per sample even when recursion puts it on the stack more than once.
    private fun sql(
        pid: Long,
        startup: AndroidFaultProcessor.Startup,
    ): String =
        """
        INCLUDE PERFETTO MODULE android.startup.startups;
        WITH RECURSIVE stack(sample, ts, site, level) AS (
          SELECT s.id, s.ts, s.callsite_id, 0
          FROM perf_sample s
          JOIN thread USING (utid) JOIN process p USING (upid)
          JOIN android_startup_processes sp USING (upid)
          WHERE p.pid = $pid AND sp.startup_id = ${startup.id}
            AND s.ts >= ${startup.start} AND (s.ts < ${startup.end} OR thread.is_main_thread = 0)
            AND s.callsite_id IS NOT NULL
          UNION ALL
          SELECT stack.sample, stack.ts, c.parent_id, stack.level + 1
          FROM stack JOIN stack_profile_callsite c ON c.id = stack.site
          WHERE stack.level < 63 AND c.parent_id IS NOT NULL
        ), frames AS (
          SELECT stack.sample, stack.ts, COALESCE(NULLIF(f.deobfuscated_name, ''), f.name) AS symbol,
                 CASE WHEN m.name GLOB '*.so' THEN m.name ELSE '' END AS file
          FROM stack JOIN stack_profile_callsite c ON c.id = stack.site
          JOIN stack_profile_frame f ON f.id = c.frame_id
          LEFT JOIN stack_profile_mapping m ON m.id = f.mapping
        ), counts AS (
          SELECT symbol, file, count(DISTINCT sample) AS hits, min(ts) AS first_ns, ts >= ${startup.end} AS after_end
          FROM frames WHERE symbol NOT IN ('', '[unknown]', '??') AND symbol NOT GLOB '0x*'
          GROUP BY symbol, file, after_end
        ), ranked AS (
          SELECT *, row_number() OVER (PARTITION BY after_end ORDER BY hits DESC, first_ns, symbol, file) AS position
          FROM counts
        )
        SELECT symbol, file, hits, first_ns, after_end FROM ranked
        WHERE position <= 2000 ORDER BY after_end, position;
        """.trimIndent()
}
