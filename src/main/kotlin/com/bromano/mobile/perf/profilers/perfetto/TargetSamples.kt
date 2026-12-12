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
) {
    // A perf_sample row can be a counter-only event, including a rejected sample.
    val query =
        """
        SELECT count(callsite_id),
               (SELECT coalesce(sum(value), 0) FROM stats WHERE name = 'perf_cpu_lost_records')
        FROM perf_sample
        JOIN thread USING (utid) JOIN process USING (upid)
        WHERE process.name = '${packageName.replace("'", "''")}'
        """.trimIndent()
    val processor = NativeTraceProcessor().materialize()
    val result = Processes.run(listOf(processor.toString(), "-Q", query, path.toAbsolutePath().toString()), timeout = Duration.ofMinutes(2))
    reportTargetSamples(path, packageName, result.stdout)
}

internal fun reportTargetSamples(
    path: Path,
    packageName: String,
    csv: String,
) {
    val (stacks, lost) =
        csv
            .trim()
            .substringAfterLast('\n')
            .split(',')
            .map(String::toLong)
    if (lost > 0) {
        Logger.warning("Perfetto lost $lost CPU profiling records device-wide. Loss per process is unknown.")
    }
    if (stacks == 0L) {
        throw PrintMessage(
            "No sampled stacks for $packageName. Check that the app is profileable and try a warm process. Kept $path",
            printError = true,
            statusCode = 1,
        )
    }
    Logger.info("Target samples with call stacks: $stacks")
}
