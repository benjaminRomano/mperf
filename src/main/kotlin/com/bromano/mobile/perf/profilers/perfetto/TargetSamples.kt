package com.bromano.mobile.perf.profilers.perfetto

import com.bromano.mobile.perf.tools.NativeTraceProcessor
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.Processes
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Path
import java.time.Duration

internal fun verifyTargetSamples(
    path: Path,
    packageName: String,
    requireSamples: Boolean = true,
    sampling: Boolean = true,
) {
    val csv =
        try {
            val tool = NativeTraceProcessor()
            val processor = if (requireSamples) tool.materialize() else tool.cached()
            if (processor == null) {
                Logger.warning("Trace health unchecked. Use --require-samples to download and cache Trace Processor.")
                return
            }
            val command = listOf(processor.toString(), "-Q", sampleQuery(packageName), path.toAbsolutePath().toString())
            Processes.run(command, timeout = Duration.ofMinutes(2)).stdout
        } catch (failure: Exception) {
            if (failure is InterruptedException) throw failure
            val message = "Could not verify Perfetto trace $path. ${failure.message}"
            if (requireSamples) throw PrintMessage(message, printError = true, statusCode = 1)
            Logger.warning(message)
            return
        }
    reportTargetSamples(path, packageName, csv, requireSamples, sampling)
}

// A perf_sample can be a counter-only event. Only callsites prove we captured a stack.
// The stats table covers all processes, including benchmarks running alongside the app.
internal fun sampleQuery(packageName: String): String =
    """
    WITH target AS (SELECT upid FROM process WHERE name = '${packageName.replace("'", "''")}')
    SELECT count(s.callsite_id),
           (SELECT coalesce(sum(value), 0) FROM stats WHERE name = 'perf_cpu_lost_records'),
           count(CASE WHEN f.name NOT IN ('', '[unknown]', '??') AND f.name NOT GLOB '0x*' THEN 1 END),
           (SELECT count(*) FROM target),
           (SELECT count(*) FROM stats WHERE severity IN ('error', 'data_loss')
             AND value > 0 AND name != 'perf_cpu_lost_records'),
           (SELECT end_ts > start_ts FROM trace_bounds)
    FROM perf_sample s
    JOIN thread USING (utid) JOIN target USING (upid)
    LEFT JOIN stack_profile_callsite c ON c.id = s.callsite_id
    LEFT JOIN stack_profile_frame f ON f.id = c.frame_id
    """.trimIndent()

internal fun reportTargetSamples(
    path: Path,
    packageName: String,
    csv: String,
    requireSamples: Boolean = true,
    sampling: Boolean = true,
) {
    val counts =
        csv
            .trim()
            .substringAfterLast('\n')
            .split(',')
            .mapNotNull(String::toLongOrNull)
    if (counts.size != 6 || counts.last() == 0L) {
        val message = "No usable Perfetto timeline. Kept $path"
        if (requireSamples) throw PrintMessage(message, printError = true, statusCode = 1)
        Logger.warning(message)
        return
    }
    val (stacks, lost, named, targets, problems) = counts
    if (lost > 0) Logger.warning("Perfetto lost $lost CPU profiling records device-wide. Loss per process is unknown.")
    if (problems > 0) Logger.warning("Trace Processor reported errors or data loss. The timeline may be incomplete.")
    if (targets == 0L) Logger.warning("No process named $packageName in the trace. Check the package and device.")
    if (stacks == 0L) {
        val message = "No sampled stacks for $packageName. Check that the app is profileable and try a warm process. Kept $path"
        if (requireSamples) throw PrintMessage(message, printError = true, statusCode = 1)
        if (sampling && targets > 0) Logger.warning(message)
        return
    }
    Logger.info("Target samples with call stacks: $stacks")
    if (named < stacks) Logger.warning("${stacks - named} of $stacks target samples have an unnamed leaf frame.")
}
