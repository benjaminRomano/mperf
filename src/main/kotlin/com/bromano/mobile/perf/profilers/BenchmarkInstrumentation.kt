package com.bromano.mobile.perf.profilers

import com.bromano.mobile.perf.ProfilerFormat
import com.bromano.mobile.perf.profilers.perfetto.CPU_SAMPLE_HZ
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.shellQuote
import com.github.ajalt.clikt.core.PrintMessage
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.io.path.nameWithoutExtension

internal class BenchmarkInstrumentation(
    private val adb: Adb,
    private val runner: String,
    private val test: String,
) {
    fun collect(
        format: ProfilerFormat,
        sampleStacks: Boolean,
        output: Path,
        heapPackage: String?,
        timing: Boolean,
    ) {
        val method = format == ProfilerFormat.METHOD
        val mode =
            when {
                method -> "MethodTracing"
                sampleStacks && (adb.sdkVersion >= 33 || format == ProfilerFormat.SIMPLEPERF) -> "StackSampling"
                else -> "None"
            }
        val heap = heapPackage?.let { output.resolveSibling("${output.nameWithoutExtension}.hprof") }
        if (heap != null && (heap == output || Files.exists(heap))) {
            throw PrintMessage("Choose a fresh path for the heap dump: $heap", printError = true, statusCode = 1)
        }
        if (timing) {
            val results = output.resolveSibling("${output.nameWithoutExtension}.timing")
            if (results == output || Files.exists(results)) {
                throw PrintMessage("Choose a fresh path for timing results: $results", printError = true, statusCode = 1)
            }
            Files.createDirectories(results.toAbsolutePath().parent)
            Files.createDirectory(results)
            runBenchmark("None", results, timing = true)
        }
        runBenchmark(mode, output, heapPackage = heapPackage, heap = heap)
    }

    private fun runBenchmark(
        mode: String,
        output: Path,
        timing: Boolean = false,
        heapPackage: String? = null,
        heap: Path? = null,
    ) {
        val method = mode == "MethodTracing"
        val id = "mperf-${UUID.randomUUID()}"
        val directory = adb.getDirUsableByAppAndShell(runner.substringBefore('/')) + id
        val remoteHeap = "/data/local/tmp/$id.hprof"
        val command =
            buildString {
                append("am instrument -w -r -e class ${shellQuote(test)} -e additionalTestOutputDir ${shellQuote(directory)}")
                append(" -e androidx.benchmark.profiling.mode $mode")
                // AndroidX's 1 kHz default can overrun the kernel perf buffers during startup.
                if (mode == "StackSampling") append(" -e androidx.benchmark.profiling.sampleFrequency $CPU_SAMPLE_HZ")
                // Method tracing runs in a separate phase which AndroidX disables during a dry run.
                if (!method && !timing) append(" -e androidx.benchmark.dryRunMode.enable true")
                append(" -e androidx.benchmark.suppressErrors EMULATOR")
                if (method) append(",METHOD-TRACING-ENABLED")
                append(" ${shellQuote(runner)}")
            }

        Logger.info(if (timing) "Measuring $test without profiling" else "Running $test ($mode)")
        try {
            val script = if (heapPackage == null) command else withHeapDump(command, heapPackage, remoteHeap)
            val result = adb.shellResult(script, check = false, timeout = Duration.ofMinutes(10))
            validateBenchmarkInstrumentationOutput(result.stdout, result.exitCode, result.stderr)
            // AndroidX writes into this run's private directory. No timestamp guessing or stale
            // files, even if a runner reports a path outside its additionalTestOutputDir.
            val files =
                adb
                    .shellResult("ls -1 ${shellQuote(directory)}")
                    .stdout
                    .lineSequence()
                    .map { it.trim() }
                    .filter { '/' !in it && '\\' !in it }
                    .toList()
            if (timing) return saveTiming(directory, files, output)
            val file =
                files.singleOrNull {
                    if (method) it.contains("methodTracing") && it.endsWith(".trace") else it.endsWith(".perfetto-trace")
                } ?: throw PrintMessage("Expected one $mode capture in $directory", printError = true, statusCode = 1)
            adb.pullCapture("$directory/$file", output) { if (!method) unpackPerfettoTrace(it) }
            Logger.success("Saved $output")
            if (heap != null) {
                if ("MPERF_HEAP_OK" !in result.stderr.lines()) {
                    throw PrintMessage(
                        "Heap dump failed for $heapPackage. The benchmark must launch a new dumpable process.\n${result.stderr}",
                        printError = true,
                        statusCode = 1,
                    )
                }
                adb.pullCapture(remoteHeap, heap, ::validateHeapDump)
                Logger.success("Saved $heap")
            }
        } finally {
            val cleanup = if (heap == null) "" else " ${shellQuote(remoteHeap)}"
            adb.shellResult("rm -rf ${shellQuote(directory)}$cleanup", check = false)
        }
    }

    private fun saveTiming(
        directory: String,
        files: List<String>,
        output: Path,
    ) {
        val report =
            files.singleOrNull { it.endsWith("-benchmarkData.json") }
                ?: throw PrintMessage("AndroidX did not write a timing report.", printError = true, statusCode = 1)
        val json = output.resolve(report)
        adb.pullCapture("$directory/$report", json)
        val traces = files.filter { it.endsWith(".perfetto-trace") }
        for (trace in traces) adb.pullCapture("$directory/$trace", output.resolve(trace), ::unpackPerfettoTrace)
        val results =
            Files
                .newBufferedReader(json)
                .use(JsonParser::parseReader)
                .asJsonObject
                .getAsJsonArray("benchmarks")
        check(results.size() > 0) { "No benchmark results in $json" }
        for (result in results) {
            for ((name, metric) in result.asJsonObject.getAsJsonObject("metrics").entrySet()) {
                val median = metric.asJsonObject["median"] ?: continue
                Logger.info("Timing median $name = $median")
            }
        }
        Logger.success("Saved timing results and iteration traces in $output")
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
