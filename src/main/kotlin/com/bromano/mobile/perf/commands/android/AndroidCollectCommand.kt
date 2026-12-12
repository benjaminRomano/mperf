package com.bromano.mobile.perf.commands.android

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.ProfilerFormat
import com.bromano.mobile.perf.profilers.BenchmarkInstrumentation
import com.bromano.mobile.perf.profilers.perfetto.verifyTargetSamples
import com.bromano.mobile.perf.requireSamplesOption
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.ProfileOpener
import com.bromano.mobile.perf.utils.ProfileViewer
import com.bromano.mobile.perf.utils.Shell
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.path

class AndroidCollectCommand(
    private val shell: Shell,
    private val config: Config,
    private val opener: ProfileOpener,
) : CliktCommand(name = "collect") {
    override fun help(context: Context) = "Capture a Macrobenchmark test on Android"

    private val output by option("-o", "--out", help = "Output path for trace").path(canBeDir = false)
    private val packageName by option("-p", "--package", help = "Package name")
    private val runner by option(
        "-i",
        "--instrumentation",
        help = "Instrumentation runner (e.g. com.example.macrobenchmark/androidx.test.runner.AndroidJUnitRunner)",
    )
    private val device by option("-d", "--device", help = "Device serial")
    private val test by option("-t", "--test", help = "Performance test to run")
    private val viewer by option("--ui", help = "Profile viewer to open trace in").enum<ProfileViewer>(ignoreCase = true)
    private val requireSamples by requireSamplesOption()
    private val timing by option(
        "--timing",
        help = "First run the benchmark without profiling and save its metrics and iteration traces in a separate .timing directory",
    ).flag()
    private val heapDump by option("--heap-dump", help = "Save a local .hprof from the new target process (pauses the app)").flag()
    private val sampleStacks by option("--sampling", help = "Request CPU stack samples on API 33+")
        .flag("--no-sampling", default = true)
    private val format by option("-f", "--format", help = "Macrobenchmark capture format")
        .choice("perfetto" to ProfilerFormat.PERFETTO, "simpleperf" to ProfilerFormat.SIMPLEPERF, "method" to ProfilerFormat.METHOD)
        .default(ProfilerFormat.PERFETTO)

    override fun run() {
        val target = packageName ?: config.android?.packageName ?: throw UsageError("Provide --package or set it in config.yml")
        if ((heapDump || requireSamples) && format == ProfilerFormat.METHOD) throw UsageError("Expected a Perfetto capture")
        if (requireSamples && !sampleStacks) throw UsageError("--require-samples needs sampling enabled")
        if (heapDump && !target.matches(Regex("""\w+(\.\w+)*"""))) throw UsageError("Invalid target package")
        val serial = device ?: shell.selectChoice(shell.getConnectedAndroidDevices()) ?: throw UsageError("No devices connected")
        val adb = Adb(serial, shell)
        val component =
            runner ?: config.android?.instrumentationRunner ?: shell.selectChoice(adb.findInstrumentationRunners())
                ?: throw UsageError("No instrumentation runner found for $target")
        if (!component.matches(Regex("""\w+(\.\w+)*/\.?[\w$]+(\.[\w$]+)*"""))) throw UsageError("Invalid instrumentation runner")
        val requested = test
        val selected =
            if (requested != null && '#' in requested) {
                requested
            } else {
                val tests = adb.getTests(component).filter { requested == null || it.substringAfter('#') == requested }
                shell.selectChoice(tests, "Select a test case:") ?: throw UsageError("No matching test for $component")
            }
        val traceFormat = if (format == ProfilerFormat.METHOD) format else ProfilerFormat.PERFETTO
        val destination = output ?: defaultAndroidOutput(traceFormat)
        BenchmarkInstrumentation(adb, component, selected).collect(format, sampleStacks, destination, target.takeIf { heapDump }, timing)
        if (traceFormat == ProfilerFormat.PERFETTO) {
            verifyTargetSamples(destination, target, requireSamples, sampleStacks && adb.sdkVersion >= 33)
        }
        opener.openProfile(target, destination, traceFormat, viewer)
    }
}
