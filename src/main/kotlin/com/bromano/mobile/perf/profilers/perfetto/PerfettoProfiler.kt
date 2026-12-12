package com.bromano.mobile.perf.profilers.perfetto

import com.bromano.mobile.perf.profilers.Profiler
import com.bromano.mobile.perf.profilers.buildBenchmarkInstrumentationCommand
import com.bromano.mobile.perf.profilers.findNewBenchmarkOutput
import com.bromano.mobile.perf.profilers.validateBenchmarkInstrumentationOutput
import com.bromano.mobile.perf.tools.PerfettoTools
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class PerfettoProfiler(
    private val adb: Adb,
    private val configPb: Path? = null,
    private val sampleStacks: Boolean = true,
    private val awaitStop: () -> Unit = { readlnOrNull() },
) : Profiler {
    override fun execute(
        packageName: String,
        output: Path,
    ) {
        val sdk = adb.sdkVersion
        val bundled = sdk >= 29
        val binary = if (bundled) "perfetto" else PerfettoTools.TRACEBOX_PATH.also { PerfettoTools.sideload(adb) }
        if (sdk in 28..29) adb.setProp("persist.traced.enable", "1")

        val id = "mperf-${UUID.randomUUID()}"
        val config = "/data/local/tmp/$id.pb"
        val directory = if (bundled) "/data/misc/perfetto-traces" else "/data/local/tmp"
        val trace = "$directory/$id.perfetto-trace"
        val local = configPb ?: Files.createTempFile("mperf-", ".pb")
        try {
            if (configPb == null) Files.write(local, createPerfettoConfig(packageName, adb, sampleStacks).toByteArray())
            adb.push(local.toString(), config)
            val waitForSources = !bundled || sdk >= 33
            val mode = if (waitForSources) "--background-wait" else "--background"
            val start = adb.shellResult("cat $config | $binary $mode -c - -o $trace", check = false)
            val pid = start.stdout.trim().toIntOrNull()
            check(pid != null && pid > 1 && start.exitCode in setOf(0, 2)) {
                "Perfetto failed to start: ${start.stderr} ${start.stdout}"
            }
            try {
                if (start.exitCode == 2) Logger.warning("Some Perfetto sources were not ready: ${start.stderr}")
                if (!waitForSources && configPb == null) {
                    adb.shellResult(
                        "until grep -q 1 /sys/kernel/tracing/tracing_on 2>/dev/null || " +
                            "grep -q 1 /sys/kernel/debug/tracing/tracing_on 2>/dev/null; do sleep 0.1; done",
                        timeout = Duration.ofSeconds(10),
                    )
                }
                Logger.info("Press Enter to end tracing...")
                awaitStop()
            } finally {
                // A custom config may already have stopped. Never signal an unrelated session
                // that happens to have reused this PID. Android can deny kill -0 on perfetto.
                adb.shellResult(
                    "if [ -d /proc/$pid ]; then " +
                        "tr '\\000' '\\n' < /proc/$pid/cmdline | grep -Fxq '$trace' || exit 1; " +
                        "kill -TERM $pid; while [ -d /proc/$pid ]; do sleep 0.1; done; fi",
                    timeout = Duration.ofSeconds(35),
                )
            }
            adb.pullCapture(trace, output)
        } finally {
            if (configPb == null) Files.deleteIfExists(local)
            adb.shellResult("rm -f $config $trace", check = false)
        }
    }

    override fun executeTest(
        packageName: String,
        instrumentationRunner: String,
        testCase: String,
        output: Path,
    ) {
        Logger.info("Running performance test: $testCase")

        val outputDir = adb.getDirUsableByAppAndShell(instrumentationRunner.substringBefore("/"))
        val filesBeforeRun = adb.ls(outputDir, ignoreErrors = true).toSet()
        val instrumentationOutput =
            adb.shell(
                buildBenchmarkInstrumentationCommand(
                    instrumentationRunner = instrumentationRunner,
                    testCase = testCase,
                    outputDirectory = outputDir,
                    arguments =
                        linkedMapOf(
                            // Macrobenchmark uses dry-run mode to run one measurement iteration.
                            "androidx.benchmark.dryRunMode.enable" to "true",
                            // Emulator traces validate collection, but aren't useful for performance comparisons.
                            "androidx.benchmark.suppressErrors" to "EMULATOR",
                        ),
                ),
            )
        validateBenchmarkInstrumentationOutput(instrumentationOutput)

        Logger.info("Test complete. Pulling trace...")

        val trace =
            findNewBenchmarkOutput(
                instrumentationOutput = instrumentationOutput,
                filesBeforeRun = filesBeforeRun,
                filesAfterRun = adb.ls(outputDir),
                outputDirectory = outputDir,
                matches = { it.endsWith(".perfetto-trace") },
            )
                ?: throw PrintMessage("No perfetto trace found by instrumentation test in $outputDir", printError = true)

        adb.pull(trace, output.toString())
    }
}
