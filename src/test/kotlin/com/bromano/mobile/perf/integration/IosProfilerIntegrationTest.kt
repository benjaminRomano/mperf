package com.bromano.mobile.perf.integration

import com.bromano.mobile.perf.faults.Json
import com.bromano.mobile.perf.gecko.InstrumentsConverter
import com.bromano.mobile.perf.profilers.instruments.InstrumentsProfiler
import com.bromano.mobile.perf.profilers.instruments.InstrumentsProfilerOptions
import com.bromano.mobile.perf.utils.ShellExecutor
import com.bromano.mobile.perf.utils.XcodeUtils
import com.bromano.mobile.perf.utils.shellQuote
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeBytes
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosProfilerIntegrationTest {
    private val shell = ShellExecutor()

    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    fun collects_launch_and_attach_traces_and_converts_time_profile() {
        assumeTrue(
            java.lang.Boolean.getBoolean("mperf.integration.ios.enabled"),
            "Set -Dmperf.integration.ios.enabled=true to run iOS simulator integration tests",
        )
        withFixture { deviceId, app, workspace ->
            shell.runCommand("xcrun simctl install ${shellQuote(deviceId)} ${shellQuote(app.toString())}")

            val xcodeUtils = XcodeUtils(deviceId, shell, awaitStop = { Thread.sleep(3_000) })
            assertTrue(xcodeUtils.isAppInstalled(FIXTURE_BUNDLE_ID))

            shell.runCommand("xcrun simctl terminate ${shellQuote(deviceId)} ${shellQuote(FIXTURE_BUNDLE_ID)}", ignoreErrors = true)
            val launchTrace = workspace.resolve("launch.trace")
            val timeProfilerOptions = InstrumentsProfilerOptions(timeLimit = "2s")
            InstrumentsProfiler(xcodeUtils, timeProfilerOptions)
                .execute(FIXTURE_BUNDLE_ID, launchTrace)
            assertTraceCreated(launchTrace, "time-profile")
            val launchProcessId = requireNotNull(xcodeUtils.lastRecordedProcessId)

            val attachPid = requireNotNull(xcodeUtils.launchApp(FIXTURE_BUNDLE_ID))
            assertTrue(xcodeUtils.isAppRunning(FIXTURE_BUNDLE_ID))
            val attachTrace = workspace.resolve("attach.trace")
            val signpostOptions =
                InstrumentsProfilerOptions(
                    template = "Logging",
                    instruments = listOf("Points of Interest"),
                    timeLimit = "2s",
                )
            InstrumentsProfiler(xcodeUtils, signpostOptions)
                .execute(FIXTURE_BUNDLE_ID, attachTrace)
            assertEquals(attachPid, xcodeUtils.lastRecordedProcessId)
            assertTraceCreated(attachTrace, "os-signpost")
            assertFixtureSignpostsEmitted(deviceId, launchProcessId)

            val profile =
                InstrumentsConverter.convert(
                    "MperfFixture",
                    launchTrace,
                    processId = launchProcessId,
                )
            assertEquals(setOf(launchProcessId), profile.threads.map { it.pid }.toSet())
            assertTrue(
                profile.threads.any { it.name.contains("MperfFixture") && it.samples.data.isNotEmpty() },
                "converted Gecko profile should contain fixture samples with a process ID",
            )
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    fun captures_startup_faults() {
        assumeTrue(java.lang.Boolean.getBoolean("mperf.integration.ios.faults.enabled"))
        val jar = Path.of("build/libs").listDirectoryEntries("*-all.jar").single()
        withFixture { deviceId, app, workspace ->
            val output = workspace.resolve("faults")
            val dylib = app.resolve("Startup.dylib")
            val dsym = workspace.resolve("Startup.dylib.dSYM")
            shell.runArguments(listOf("xcrun", "strip", "-x", dylib.toString()))
            assertTrue("_coldCode" !in shell.runArguments(listOf("xcrun", "nm", dylib.toString())).stdout)
            // Run the packaged command outside Gradle's test worker. Even a short host VM export can be hundreds of MiB.
            shell.runArguments(
                listOf(
                    "java",
                    "-jar",
                    jar.toString(),
                    "faults",
                    "ios",
                    "--device",
                    deviceId,
                    "--app",
                    app.toString(),
                    "--dsym",
                    dsym.toString(),
                    "--cpu-samples",
                    "--cache-policy",
                    "none",
                    "--settle-seconds",
                    "1",
                    "--time-limit",
                    "3",
                    "--out",
                    output.toString(),
                    "--no-open",
                ),
                timeout = Duration.ofMinutes(15),
            )
            val metadata = Json.readMap(output.resolve("capture_metadata.json"))
            assertEquals(FIXTURE_BUNDLE_ID, metadata["bundle_id"])
            assertEquals("complete", metadata["processing_status"])
            val samples = metadata["cpu_samples"] as List<*>
            assertTrue(samples.any { (it as Map<*, *>)["file"] == "MperfFixture" })
            assertEquals(true, (metadata["capture_lifecycle"] as Map<*, *>)["readiness_preceded_launch"])
            assertTrue(Files.size(output.resolve("report.html")) > 0)

            val pid = (metadata["target_pid"] as Number).toLong()
            val stats = metadata["stats"] as Map<*, *>
            assertEquals(1, (stats["matched_dsyms"] as Number).toInt())
            assertTrue("Startup.dylib" in metadata["image_uuids"] as Map<*, *>)
            val count = (stats["event_count"] as Number).toInt()
            val pageSize = (stats["page_size_bytes"] as Number).toLong()
            val query =
                """
                WITH fixture AS (
                    SELECT CAST(read_file_offset AS INTEGER) / $pageSize AS page, read_section, read_section_is_code,
                           read_page_has_code, read_page_code_json AS symbols
                    FROM page_fault_events WHERE read_file LIKE '%/Startup.dylib' AND read_file_offset != ''
                ), code AS (
                    SELECT page, symbols FROM fixture
                    WHERE read_section = '__TEXT,__text' AND read_section_is_code = 'true' AND read_page_has_code = 'true'
                )
                SELECT COUNT(*) AS events, COUNT(DISTINCT pid) AS processes, MIN(pid) AS pid,
                       (SELECT MIN(page) FROM code WHERE instr(symbols, '"_fixtureStartup"')) AS startup,
                       (SELECT MIN(page) FROM code WHERE instr(symbols, '"_fixtureLookup"')) AS lookup,
                       (SELECT COUNT(*) FROM code WHERE instr(symbols, '"_coldCode"')) AS restored,
                       (SELECT COUNT(*) FROM fixture WHERE read_section = '__TEXT,__const'
                        AND read_section_is_code = 'false' AND read_page_has_code = 'false' AND symbols = '[]') AS data
                FROM page_fault_events
                """.trimIndent()
            val database = output.resolve("page_faults.sqlite")
            val rows = shell.runArguments(listOf("sqlite3", "-readonly", "-json", database.toString(), query)).stdout
            val summary =
                JsonParser
                    .parseString(rows)
                    .asJsonArray
                    .single()
                    .asJsonObject
            assertEquals(count, summary["events"].asInt)
            assertEquals(1, summary["processes"].asInt)
            assertEquals(pid, summary["pid"].asLong)
            assertTrue(summary["restored"].asInt > 0, "Expected the dSYM to restore the stripped local function")
            assertTrue(summary["data"].asInt > 0, "Expected data pages without code in Startup.dylib")
            val startup = summary["startup"]
            val lookup = summary["lookup"]
            assertTrue(
                !startup.isJsonNull && !lookup.isJsonNull && abs(startup.asLong - lookup.asLong) > 1,
                "Expected nonadjacent pages for fixtureStartup and fixtureLookup in Startup.dylib. Got $summary",
            )
        }
    }

    private fun withFixture(run: (String, Path, Path) -> Unit) {
        check(System.getProperty("os.name").startsWith("Mac")) { "iOS integration tests require macOS" }
        shell.runCommand("xcodebuild -version")

        val (deviceId, wasBooted) = findSimulator()
        val artifactDirectory = IntegrationArtifacts.directory("ios")
        val workspace =
            if (artifactDirectory == null) {
                createTempDirectory("mperf-ios-integration")
            } else {
                Files.createTempDirectory(artifactDirectory, "fixture-")
            }
        val app = workspace.resolve("MperfFixture.app")

        try {
            shell.runCommand("xcrun simctl bootstatus ${shellQuote(deviceId)} -b")
            buildFixtureApp(app)
            run(deviceId, app, workspace)
        } finally {
            shell.runCommand("xcrun simctl terminate ${shellQuote(deviceId)} ${shellQuote(FIXTURE_BUNDLE_ID)}", ignoreErrors = true)
            shell.runCommand("xcrun simctl uninstall ${shellQuote(deviceId)} ${shellQuote(FIXTURE_BUNDLE_ID)}", ignoreErrors = true)
            if (!wasBooted) {
                shell.runCommand("xcrun simctl shutdown ${shellQuote(deviceId)}", ignoreErrors = true)
            }
            if (artifactDirectory == null) {
                workspace.toFile().deleteRecursively()
            }
        }
    }

    private fun buildFixtureApp(app: Path) {
        app.createDirectories()
        app.resolve("Info.plist").writeBytes(resourceBytes("ios-fixture/Info.plist"))
        val target = shell.runCommand("uname -m") + "-apple-ios17.0-simulator"
        val clang = listOf("xcrun", "--sdk", "iphonesimulator", "clang", "-target", target)

        fun compile(
            source: String,
            output: String,
            vararg args: String,
        ) {
            val path = app.resolveSibling(source)
            path.writeBytes(resourceBytes("ios-fixture/$source"))
            shell.runArguments(clang + args + listOf(path.toString(), "-o", app.resolve(output).toString()))
        }

        compile(
            "startup.c",
            "Startup.dylib",
            "-dynamiclib",
            "-g",
            "-install_name",
            "@executable_path/Startup.dylib",
        )
        Files.move(app.resolve("Startup.dylib.dSYM"), app.resolveSibling("Startup.dylib.dSYM"))
        compile(
            "main.m",
            "MperfFixture",
            "-fobjc-arc",
            "-framework",
            "UIKit",
            "-framework",
            "Foundation",
            app.resolve("Startup.dylib").toString(),
        )
    }

    private fun resourceBytes(name: String): ByteArray =
        requireNotNull(javaClass.classLoader.getResourceAsStream(name)) { "Missing integration resource $name" }
            .use { it.readBytes() }

    private fun findSimulator(): Pair<String, Boolean> {
        val requested = System.getProperty("mperf.integration.ios.device")
        val json = shell.runCommand("xcrun simctl list devices available --json")
        val runtimes = JsonParser.parseString(json).asJsonObject.getAsJsonObject("devices")
        val candidates =
            runtimes
                .entrySet()
                .flatMap { (_, runtime) ->
                    runtime.asJsonArray.map { it.asJsonObject }
                }.filter { device ->
                    if (requested == null) {
                        device["name"].asString.startsWith("iPhone")
                    } else {
                        device["udid"].asString.equals(requested, ignoreCase = true)
                    }
                }
        val device =
            candidates.firstOrNull { it["state"].asString == "Booted" } ?: candidates.firstOrNull()
                ?: error("No available simulator for ${requested ?: "iPhone"}")
        return device["udid"].asString to (device["state"].asString == "Booted")
    }

    private fun assertTraceCreated(
        path: Path,
        requiredSchema: String,
    ) {
        assertTrue(path.exists() && path.isDirectory(), "expected Instruments trace directory at $path")
        assertTrue(path.listDirectoryEntries().isNotEmpty(), "expected non-empty Instruments trace at $path")
        val toc =
            shell.runCommand(
                "xcrun xctrace export --input ${shellQuote(path.toString())} --toc",
                redirectOutput = ProcessBuilder.Redirect.PIPE,
                redirectError = ProcessBuilder.Redirect.PIPE,
            )
        assertTrue(toc.contains("schema=\"$requiredSchema\""), "trace should include the $requiredSchema schema")
    }

    private fun assertFixtureSignpostsEmitted(
        deviceId: String,
        processId: Long,
    ) {
        val predicate = "subsystem == \"$FIXTURE_BUNDLE_ID\" AND processID == $processId"
        val signposts =
            shell.runCommand(
                "xcrun simctl spawn ${shellQuote(deviceId)} log show --last 2m --style compact --info --debug " +
                    "--signpost --predicate ${shellQuote(predicate)}",
                redirectOutput = ProcessBuilder.Redirect.PIPE,
                redirectError = ProcessBuilder.Redirect.PIPE,
            )
        assertTrue(
            signposts.contains("mperf.fixture.workload") && signposts.contains("mperf.fixture.checkpoint"),
            "trace should include the fixture workload interval and checkpoint signposts; " +
                "export excerpt: ${signposts.take(2_000)}",
        )
    }

    private companion object {
        const val FIXTURE_BUNDLE_ID = "com.bromano.mperf.integration.fixture"
    }
}
