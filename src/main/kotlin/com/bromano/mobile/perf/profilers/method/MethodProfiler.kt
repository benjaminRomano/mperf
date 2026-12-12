package com.bromano.mobile.perf.profilers.method

import com.bromano.mobile.perf.profilers.Profiler
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.shellQuote
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TRACE_END = "\n*end\n"

/**
 * Collects an Android Runtime streaming method trace for a running or cold-started app.
 */
class MethodProfiler(
    private val adb: Adb,
    private val flushTimeoutMs: Long = 5_000,
    private val flushPollMs: Long = 50,
    private val awaitStop: () -> Unit = { readlnOrNull() },
) : Profiler {
    override fun execute(
        packageName: String,
        output: Path,
    ) {
        val trace = "/data/local/tmp/mperf-${UUID.randomUUID()}.trace"
        val target = shellQuote(packageName)
        val start =
            if (adb.isRunning(packageName)) {
                val clock = if (adb.sdkVersion >= 35) "--clock-type wall " else ""
                "am profile start --streaming ${clock}$target $trace"
            } else {
                val component =
                    adb.resolveLaunchableActivity(packageName)
                        ?: throw PrintMessage("No launchable activity for $packageName", printError = true, statusCode = 1)
                "am start --start-profiler $trace --streaming ${shellQuote(component)}"
            }

        try {
            adb.shellResult(start)
            try {
                Logger.info("Press Enter to end tracing...")
                awaitStop()
            } finally {
                adb.shellResult("am profile stop $target")
            }
            waitForTraceFlush(trace)
            adb.pullCapture(trace, output) { file ->
                Files.newInputStream(file).use { input ->
                    input.skipNBytes(Files.size(file) - TRACE_END.length)
                    check(input.readNBytes(TRACE_END.length).contentEquals(TRACE_END.toByteArray())) {
                        "Missing ART summary at the end of the downloaded method trace"
                    }
                }
            }
        } finally {
            adb.shellResult("rm -f $trace", check = false)
        }
    }

    private fun waitForTraceFlush(path: String) {
        // ART can pause between record batches. The streaming summary is its final write.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushTimeoutMs)
        while (System.nanoTime() < deadline) {
            val tail = adb.shellResult("tail -c ${TRACE_END.length} $path", check = false)
            if (tail.exitCode == 0 && tail.stdout == TRACE_END) return
            Thread.sleep(flushPollMs)
        }
        throw PrintMessage("Method trace did not finish writing within ${flushTimeoutMs}ms: $path", printError = true, statusCode = 1)
    }
}
