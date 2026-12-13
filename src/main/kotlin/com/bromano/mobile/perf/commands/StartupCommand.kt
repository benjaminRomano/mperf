package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.commands.android.AndroidCollectCommand
import com.bromano.mobile.perf.commands.android.AndroidStartCommand
import com.bromano.mobile.perf.commands.faults.AnalyzeCommand
import com.bromano.mobile.perf.commands.faults.AndroidFaultsCommand
import com.bromano.mobile.perf.commands.faults.IosFaultsCommand
import com.bromano.mobile.perf.commands.faults.absoluteNormalized
import com.bromano.mobile.perf.commands.ios.IosStartCommand
import com.bromano.mobile.perf.faults.FaultEngine
import com.bromano.mobile.perf.faults.Json
import com.bromano.mobile.perf.profilers.ProfilerExecutor
import com.bromano.mobile.perf.utils.ProfileOpener
import com.bromano.mobile.perf.utils.Shell
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.nullableFlag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.types.restrictTo
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.invariantSeparatorsPathString

internal class StartupCommand(
    private val shell: Shell,
    private val config: Config,
    private val executor: ProfilerExecutor,
    private val opener: ProfileOpener,
    private val faultEngine: FaultEngine,
    private val dispatch: (CliktCommand, List<String>) -> Unit = { command, args -> command.parse(args) },
) : CliktCommand("startup") {
    override fun help(context: Context) = "Record repeated launches or profiling sessions and keep the artifacts together"

    private val platform by option("--platform", help = "Target platform").choice("android", "ios").required()
    private val preset by option("--preset", help = "Recording type").choice("startup", "cpu", "memory", "io").default("startup")
    private val runs by option("--runs", help = "Number of recordings").int().restrictTo(1, 20).default(1)
    private val retainDays by option("--retain-days", help = "Clean up older managed sessions under the default directory")
        .int()
        .restrictTo(min = 1)
    private val output by option("-o", "--out", help = "New session directory").path(canBeFile = false)
    private val device by option("-d", "--device", help = "Device serial or simulator UDID")
    private val packageName by option("-p", "--package", help = "Android package")
    private val bundle by option("-b", "--bundle", help = "iOS bundle identifier")
    private val cpuSamples by option("--cpu-samples", help = "Include CPU stacks in startup and I/O recordings by default")
        .nullableFlag("--no-cpu-samples")

    private val activity by option("--activity", help = "Android launch activity")
    private val compilation by option("--compilation", help = "Android compilation mode").choice("speed-profile", "as-is")
    private val settleMs by option("--settle-ms", help = "Android recording time after display in milliseconds")
    private val maxResidentPages by option("--max-resident-pages", help = "Android resident page limit before launch")
    private val reboot by option("--reboot-before-collect", help = "Reboot the selected Android target before each fault recording").flag()
    private val reclaim by option("--reclaim-mapped-apks", help = "Request eviction of shared read-only APK mappings").flag()
    private val mapping by option("--mapping", help = "R8 or ProGuard mapping")
    private val symbols by option("--native-symbols", help = "Unstripped Android ELF or directory. Repeat as needed").multiple()
    private val runner by option("-i", "--instrumentation", help = "Android Macrobenchmark runner")
    private val test by option("-t", "--test", help = "Android Macrobenchmark test")
    private val timing by option("--timing", help = "Run a separate unprofiled Macrobenchmark before profiling").flag()

    private val app by option("--app", help = "iOS .app to install for startup or I/O capture")
    private val dsyms by option("--dsym", help = "iOS symbol bundle or DWARF file. Repeat as needed").multiple()
    private val cachePolicy by option("--cache-policy", help = "iOS startup cache policy")
    private val settleSeconds by option("--settle-seconds", help = "iOS startup window in seconds")
    private val timeLimit by option("--time-limit", help = "iOS recording duration in seconds")

    private val android get() = platform == "android"
    private val faults get() = preset == "startup" || preset == "io"
    private val benchmark get() = android && !faults && (preset == "memory" || runner != null || test != null || timing)

    private fun recorder(): CliktCommand =
        when {
            faults && android -> AndroidFaultsCommand(shell, config, faultEngine)
            faults -> IosFaultsCommand(shell, config, faultEngine)
            benchmark -> AndroidCollectCommand(shell, config, opener)
            android -> AndroidStartCommand(shell, config, executor)
            else -> IosStartCommand(shell, config, executor)
        }

    private fun arguments(): List<String> =
        buildList {
            fun forward(
                name: String,
                value: String?,
                allowed: Boolean,
            ) {
                if (value == null) return
                if (!allowed) throw UsageError("$name is unavailable for $platform $preset")
                add(name)
                add(value)
            }

            forward("--package", packageName, android)
            forward("--bundle", bundle, !android)
            forward("--activity", activity, android && faults)
            forward("--compilation", compilation, android && faults)
            forward("--settle-ms", settleMs, android && faults)
            forward("--max-resident-pages", maxResidentPages, android && faults)
            forward("--mapping", mapping, android && faults)
            symbols.forEach { forward("--native-symbols", it, android && faults) }
            forward("--instrumentation", runner, benchmark)
            forward("--test", test, benchmark)
            forward("--app", app, !android && faults)
            forward("--cache-policy", cachePolicy, !android && faults)
            forward("--settle-seconds", settleSeconds, !android && faults)
            dsyms.forEach { forward("--dsym", it, !android && faults) }
            if (reboot && !(android && faults)) throw UsageError("--reboot-before-collect requires Android startup or io")
            if (reclaim && !(android && faults)) throw UsageError("--reclaim-mapped-apks requires Android startup or io")
            if (timing && !benchmark) throw UsageError("--timing requires an Android CPU or memory benchmark")
            if (cpuSamples != null && !faults) throw UsageError("Use --[no-]cpu-samples with startup or io")
            if (android && timeLimit != null) throw UsageError("--time-limit requires iOS")
            val seconds = timeLimit?.removeSuffix("s")
            if (seconds != null && (seconds.toIntOrNull() ?: 0) < 1) throw UsageError("--time-limit requires positive whole seconds")
            if (faults) {
                add("--no-open")
                if (cpuSamples != false) add("--cpu-samples")
                if (android && preset == "io") add("--io-evidence")
                if (reboot) add("--reboot-before-collect")
                if (reclaim) add("--reclaim-mapped-apks")
                forward("--time-limit", seconds, !android)
            } else {
                addAll(listOf("--ui", "none"))
                if (timing) add("--timing")
                if (android && preset == "memory") add("--heap-dump")
                if (!android) {
                    val template = if (preset == "cpu") "Time Profiler" else "Allocations"
                    addAll(listOf("--template", template, "--time-limit", "${seconds ?: 5}s"))
                }
            }
        }

    override fun run() {
        if (retainDays != null && output != null) throw UsageError("--retain-days requires the default output directory")
        val args = arguments()
        var selectedTarget =
            when {
                android -> packageName ?: config.android?.packageName
                app != null -> bundle
                else -> bundle ?: config.ios?.bundleIdentifier
            }
        if (selectedTarget == null && app == null) {
            throw UsageError(if (android) "Provide --package" else "Provide --bundle or --app")
        }
        val created = Instant.now()
        val name = "${created.toString().replace(':', '-')}-$platform-$preset"
        val dir = (output ?: Path.of("artifacts", "startup", name)).absoluteNormalized()
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) throw UsageError("Choose a new session directory: $dir")
        Files.createDirectories(dir.parent)
        Files.createDirectory(dir)
        var selectedDevice = device ?: config.ios?.deviceId.takeUnless { android }
        for (index in 1..runs) {
            val run = dir.resolve("run-${index.toString().padStart(2, '0')}")
            val destination =
                if (faults) run else Files.createDirectory(run).resolve(if (android) "trace.perfetto-trace" else "profile.trace")
            val selection = selectedDevice?.let { listOf("--device", it) }.orEmpty()
            dispatch(recorder(), args + selection + listOf("--out", destination.toString()))
            if (index == 1 && faults) {
                val metadata = Json.readMap(run.resolve("capture_metadata.json"))
                selectedTarget = selectedTarget ?: metadata["bundle_id"] as? String
                selectedDevice = metadata[if (android) "serial" else "target_identifier"] as? String ?: selectedDevice
            }
        }
        if (faults) dispatch(AnalyzeCommand(), listOf(dir.toString(), "--out", dir.resolve("summary").toString()))
        writeSession(dir, created, requireNotNull(selectedTarget), selectedDevice)
        echo("Saved session in $dir")
        retainDays?.let { days ->
            pruneSessions(dir.parent, days, apply = true).forEach { echo("Removed expired session $it") }
        }
    }

    private fun writeSession(
        dir: Path,
        created: Instant,
        target: String,
        selectedDevice: String?,
    ) {
        val files =
            Files.walk(dir).use { paths ->
                paths
                    .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                    .iterator()
                    .asSequence()
                    .associate { dir.relativize(it).invariantSeparatorsPathString to Files.size(it) }
                    .toSortedMap()
            }
        Json.write(
            dir.resolve("session.json"),
            mapOf(
                "format" to "mperf-session",
                "version" to 1,
                "createdAt" to created.toString(),
                "platform" to platform,
                "preset" to preset,
                "target" to target,
                "device" to selectedDevice,
                "runs" to runs,
                "files" to files,
            ),
        )
    }
}
