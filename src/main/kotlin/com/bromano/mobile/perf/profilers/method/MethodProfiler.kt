package com.bromano.mobile.perf.profilers.method

import com.bromano.mobile.perf.profilers.Profiler
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.shellQuote
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Path
import java.util.UUID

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
            adb.pullCapture(trace, output)
        } finally {
            adb.shellResult("rm -f $trace", check = false)
        }
    }

    private fun waitForTraceFlush(path: String) {
        val deadline = System.currentTimeMillis() + flushTimeoutMs
        var previousSize = -1L
        var stablePolls = 0
        while (System.currentTimeMillis() < deadline) {
            val size =
                adb
                    .shellResult("stat -c %s $path", check = false)
                    .stdout
                    .trim()
                    .toLongOrNull() ?: -1L
            stablePolls = if (size > 0 && size == previousSize) stablePolls + 1 else 0
            if (stablePolls >= 4) {
                return
            }
            previousSize = size
            Thread.sleep(flushPollMs)
        }
        throw PrintMessage("Method trace did not finish writing within ${flushTimeoutMs}ms: $path", printError = true, statusCode = 1)
    }
}
