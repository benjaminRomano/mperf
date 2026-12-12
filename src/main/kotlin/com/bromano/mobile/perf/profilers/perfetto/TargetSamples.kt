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
        SELECT count(callsite_id) FROM perf_sample
        JOIN thread USING (utid) JOIN process USING (upid)
        WHERE process.name = '${packageName.replace("'", "''")}'
        """.trimIndent()
    val processor = NativeTraceProcessor().materialize()
    val result = Processes.run(listOf(processor.toString(), "-Q", query, path.toAbsolutePath().toString()), timeout = Duration.ofMinutes(2))
    val stacks =
        result.stdout
            .trim()
            .substringAfterLast('\n')
            .trim()
            .toLong()
    if (stacks == 0L) {
        throw PrintMessage(
            "No sampled stacks for $packageName. Check that the app is profileable and try a warm process. Kept $path",
            printError = true,
            statusCode = 1,
        )
    }
    Logger.info("Target samples with call stacks: $stacks")
}
