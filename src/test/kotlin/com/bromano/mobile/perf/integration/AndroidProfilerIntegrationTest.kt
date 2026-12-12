package com.bromano.mobile.perf.integration

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.ProfilerOptionGroup
import com.bromano.mobile.perf.SimpleperfOptions
import com.bromano.mobile.perf.androidProfilerOptions
import com.bromano.mobile.perf.commands.android.AndroidCollectCommand
import com.bromano.mobile.perf.profilers.method.MethodProfiler
import com.bromano.mobile.perf.profilers.perfetto.PerfettoProfiler
import com.bromano.mobile.perf.profilers.perfetto.verifyTargetSamples
import com.bromano.mobile.perf.profilers.simpleperf.SimpleperfProfiler
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.ProfileOpener
import com.bromano.mobile.perf.utils.ShellExecutor
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.parse
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidProfilerIntegrationTest {
    private val shell = ShellExecutor()
    private val device by lazy {
        System.getProperty("mperf.integration.device")
            ?: error("Set -Dmperf.integration.device to a dedicated device serial")
    }
    private val instrumentationRunner =
        System.getProperty(
            "mperf.integration.instrumentation",
            "com.bromano.mperf.fixture.benchmark/androidx.test.runner.AndroidJUnitRunner",
        )
    private val packageName =
        System.getProperty("mperf.integration.package", "com.bromano.mperf.fixture")
    private val testCase =
        System.getProperty(
            "mperf.integration.testCase",
            "com.bromano.mperf.fixture.benchmark.FixtureBenchmark#startup",
        )
    private val launchableActivity =
        System.getProperty(
            "mperf.integration.activity",
            "com.bromano.mperf.fixture/.FixtureActivity",
        )

    private fun assumeEnabled() {
        assumeTrue(
            java.lang.Boolean.getBoolean("mperf.integration.enabled"),
            "Set -Dmperf.integration.enabled=true to run emulator integration tests",
        )
    }

    private fun createAdb(): Adb = Adb(device, shell)

    private fun assertBenchmarkSampleAvailable(adb: Adb) {
        assertTargetAvailable(adb)
        assertContains(adb.findInstrumentationRunners(), instrumentationRunner)
        assertContains(adb.getTests(instrumentationRunner), testCase)
    }

    private fun assertTargetAvailable(adb: Adb) {
        assertEquals(launchableActivity, adb.resolveLaunchableActivity(packageName))
    }

    private fun launchTargetApp(adb: Adb) {
        adb.shell("am start -W -n $launchableActivity")
    }

    private fun exerciseTargetApp(adb: Adb) {
        Thread.sleep(1000)
        launchTargetApp(adb)
        Thread.sleep(1500)
    }

    private fun defaultSimpleperfOptions(): SimpleperfOptions {
        class SimpleperfCommand : CliktCommand() {
            lateinit var captured: ProfilerOptionGroup
            private val profiler by androidProfilerOptions()

            override fun run() {
                captured = profiler
            }
        }

        return SimpleperfCommand()
            .apply {
                parse(listOf("--format", "simpleperf"))
            }.captured as SimpleperfOptions
    }

    private fun assertNonEmptyFile(path: Path) {
        assertTrue(path.toFile().exists(), "expected output to exist: $path")
        assertTrue(Files.size(path) > 0, "expected non-empty output: $path")
    }

    private fun assertGeckoProfile(path: Path) {
        val profile =
            Files.newInputStream(path).use { input ->
                GZIPInputStream(input).bufferedReader().use(JsonParser::parseReader).asJsonObject
            }
        assertTrue(profile.getAsJsonArray("threads").size() > 0, "expected Gecko profile to contain threads")
        profile.getAsJsonArray("threads").forEach { thread ->
            val samples =
                thread
                    .asJsonObject
                    .getAsJsonObject("samples")
                    .getAsJsonArray("data")
            assertTrue(samples.size() > 0)
        }
    }

    private fun assertContainsTraceMarkers(path: Path) {
        val traceBytes = Files.readAllBytes(path).toString(Charsets.ISO_8859_1)
        FIXTURE_TRACE_MARKERS.forEach { marker ->
            assertTrue(traceBytes.contains(marker), "expected trace to contain marker: $marker")
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun discovers_macrobenchmark_runner_test_and_launchable_activity() {
        assumeEnabled()

        val adb = createAdb()

        assertBenchmarkSampleAvailable(adb)
    }

    private fun collect(
        format: String,
        vararg options: String,
        destination: Path? = null,
        sampled: Boolean = false,
    ): Path {
        assumeEnabled()
        val suffix = if (format == "method") ".trace" else ".perfetto-trace"
        val output = destination ?: IntegrationArtifacts.androidTrace("macrobenchmark-$format", suffix)
        // A cold process can still have zygote's cmdline when Perfetto first filters the PID.
        // Exercise cold launch separately and require real call stacks on a warm process.
        val selected =
            if (sampled && System.getProperty("mperf.integration.testCase") == null) {
                testCase.substringBefore('#') + "#warmStartup"
            } else {
                testCase
            }
        val verify = if (sampled && createAdb().sdkVersion >= 33) listOf("--require-samples") else emptyList()
        AndroidCollectCommand(shell, Config(), ProfileOpener(shell)).parse(
            listOf(
                "-d",
                device,
                "-i",
                instrumentationRunner,
                "-p",
                packageName,
                "-t",
                selected,
                "-f",
                format,
                "-o",
                output.toString(),
                "--ui",
                "none",
            ) + options + verify,
        )
        assertNonEmptyFile(output)
        return output
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun collect_perfetto() {
        val output = collect("perfetto", sampled = true)
        assertContainsTraceMarkers(output)
        val error = assertFailsWith<PrintMessage> { verifyTargetSamples(output, "$packageName.neverLaunched") }
        assertEquals(1, error.statusCode)
        assertNonEmptyFile(output)
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun collect_perfetto_cold() {
        assertContainsTraceMarkers(collect("perfetto"))
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun collect_heap(
        @TempDir directory: Path,
    ) {
        // Keep heap contents out of CI artifacts, even when an assertion fails.
        val output = collect("perfetto", "--heap-dump", destination = directory.resolve("capture.perfetto-trace"), sampled = true)
        assertNonEmptyFile(directory.resolve("capture.hprof"))
        assertContainsTraceMarkers(output)
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun collect_simpleperf() {
        collect("simpleperf", sampled = true)
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun collect_method() {
        collect("method")
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun start_perfetto() {
        assumeEnabled()

        val adb = createAdb()
        assertTargetAvailable(adb)
        adb.shell("am force-stop $packageName", ignoreErrors = true)
        val output = IntegrationArtifacts.androidTrace("adhoc-perfetto", ".perfetto-trace")

        PerfettoProfiler(
            adb,
            awaitStop = { exerciseTargetApp(adb) },
        ).execute(packageName, output)

        assertNonEmptyFile(output)
        assertContainsTraceMarkers(output)

        // Reuse the live fixture's worker to avoid the cold-start cmdline race.
        if (adb.sdkVersion >= 33) {
            val attached = IntegrationArtifacts.androidTrace("adhoc-perfetto-attach", ".perfetto-trace")
            PerfettoProfiler(adb, requireSamples = true, awaitStop = { Thread.sleep(1_000) })
                .execute(packageName, attached)
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.MINUTES)
    fun start_simpleperf() {
        assumeEnabled()

        val adb = createAdb()
        assertTargetAvailable(adb)
        adb.shell("am force-stop $packageName", ignoreErrors = true)
        val output = IntegrationArtifacts.androidTrace("adhoc-simpleperf", ".json.gz")

        SimpleperfProfiler(
            shell,
            adb,
            defaultSimpleperfOptions(),
            awaitStop = { exerciseTargetApp(adb) },
        ).execute(packageName, output)

        assertNonEmptyFile(output)
        assertGeckoProfile(output)
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun start_method() {
        assumeEnabled()

        val adb = createAdb()
        assertTargetAvailable(adb)
        adb.shell("am force-stop $packageName", ignoreErrors = true)
        val output = IntegrationArtifacts.androidTrace("adhoc-method", ".trace")

        MethodProfiler(
            adb,
            awaitStop = { exerciseTargetApp(adb) },
        ).execute(packageName, output)

        assertNonEmptyFile(output)
    }

    private companion object {
        val FIXTURE_TRACE_MARKERS =
            listOf(
                "mperf.fixture.sync-workload",
                "mperf.fixture.async-lifecycle",
                "mperf.fixture.work-batches",
            )
    }
}
