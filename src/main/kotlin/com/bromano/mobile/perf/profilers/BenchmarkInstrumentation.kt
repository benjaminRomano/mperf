package com.bromano.mobile.perf.profilers

import com.bromano.mobile.perf.ProfilerFormat
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.shellQuote
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipFile

internal class BenchmarkInstrumentation(
    private val adb: Adb,
) {
    fun collect(
        runner: String,
        test: String,
        format: ProfilerFormat,
        sampleStacks: Boolean,
        output: Path,
    ) {
        val method = format == ProfilerFormat.METHOD
        val mode =
            when {
                method -> "MethodTracing"
                sampleStacks && (adb.sdkVersion >= 33 || format == ProfilerFormat.SIMPLEPERF) -> "StackSampling"
                else -> "None"
            }
        val directory = adb.getDirUsableByAppAndShell(runner.substringBefore('/')) + "mperf-${UUID.randomUUID()}"
        val command =
            buildString {
                append("am instrument -w -r -e class ${shellQuote(test)} -e additionalTestOutputDir ${shellQuote(directory)}")
                append(" -e androidx.benchmark.profiling.mode $mode")
                // Method tracing runs in a separate phase which AndroidX disables during a dry run.
                if (!method) append(" -e androidx.benchmark.dryRunMode.enable true")
                append(" -e androidx.benchmark.suppressErrors EMULATOR")
                if (method) append(",METHOD-TRACING-ENABLED")
                append(" ${shellQuote(runner)}")
            }

        Logger.info("Running $test ($mode)")
        try {
            val result = adb.shellResult(command, check = false, timeout = Duration.ofMinutes(10))
            validateBenchmarkInstrumentationOutput(result.stdout, result.exitCode, result.stderr)
            // AndroidX writes into this run's private directory. No timestamp guessing or stale
            // files, even if a runner reports a path outside its additionalTestOutputDir.
            val file =
                adb
                    .shellResult("ls -1 ${shellQuote(directory)}")
                    .stdout
                    .lineSequence()
                    .map { it.trim() }
                    .singleOrNull {
                        '/' !in it && if (method) it.contains("methodTracing") && it.endsWith(".trace") else it.endsWith(".perfetto-trace")
                    } ?: throw PrintMessage("Expected one $mode capture in $directory", printError = true, statusCode = 1)
            adb.pullCapture("$directory/$file", output) { if (!method) unpackPerfettoTrace(it) }
            Logger.success("Saved $output")
        } finally {
            adb.shellResult("rm -rf ${shellQuote(directory)}", check = false)
        }
    }
}

internal fun validateBenchmarkInstrumentationOutput(
    output: String,
    exitCode: Int = 0,
    stderr: String = "",
) {
    val lines = output.lines().map(String::trim)
    val failed =
        lines.any {
            it.startsWith("INSTRUMENTATION_FAILED:") ||
                it.startsWith("INSTRUMENTATION_ABORTED:") ||
                it.startsWith("INSTRUMENTATION_STATUS_CODE: -") ||
                it.contains("shortMsg=Process crashed") ||
                it.contains("FAILURES!!!")
        }
    if (exitCode != 0 || failed || "INSTRUMENTATION_CODE: -1" !in lines || "INSTRUMENTATION_STATUS_CODE: 0" !in lines) {
        throw PrintMessage(
            "Benchmark instrumentation failed (exit $exitCode).\n${lines.takeLast(40).joinToString("\n")}\n$stderr",
            printError = true,
            statusCode = 1,
        )
    }
}

// AndroidX 1.5 can put a ZIP container behind the .perfetto-trace suffix. Keep multi-trace
// archives intact for Perfetto's importer, which handles sequence IDs across producers.
internal fun unpackPerfettoTrace(path: Path) {
    if (Files.newInputStream(path).use { it.read() } != 'P'.code) return
    ZipFile(path.toFile()).use { archive ->
        if (archive.size() > 1) {
            Logger.warning("Multiple trace streams found. Preserving the Perfetto ZIP container.")
            return
        }
        val entry = archive.entries().asSequence().single()
        check(entry.name.endsWith(".pb") && entry.size > 0) { "Expected a non-empty Perfetto protobuf" }
        val extracted = Files.createTempFile(path.parent, ".trace-", ".pb")
        try {
            archive.getInputStream(entry).use { input ->
                Files.newOutputStream(extracted).use { check(input.copyTo(it) == entry.size) }
            }
            Files.move(extracted, path, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(extracted)
        }
    }
}
