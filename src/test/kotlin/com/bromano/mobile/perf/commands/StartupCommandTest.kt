package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.IosConfig
import com.bromano.mobile.perf.commands.android.AndroidCollectCommand
import com.bromano.mobile.perf.commands.android.AndroidStartCommand
import com.bromano.mobile.perf.commands.faults.AndroidFaultRequest
import com.bromano.mobile.perf.commands.faults.AndroidFaultsCommand
import com.bromano.mobile.perf.commands.faults.IosFaultsCommand
import com.bromano.mobile.perf.commands.ios.IosStartCommand
import com.bromano.mobile.perf.faults.FaultEngine
import com.bromano.mobile.perf.faults.Json
import com.bromano.mobile.perf.faults.StartupCapture
import com.bromano.mobile.perf.utils.FakeShell
import com.bromano.mobile.perf.utils.ProfileOpener
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.mock
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class StartupCommandTest {
    @TempDir lateinit var root: Path

    private val shell = FakeShell()
    private val config = Config(ios = IosConfig("configured.bundle", "sim"))
    private val engine = mock<FaultEngine>()

    private fun command(dispatch: (CliktCommand, List<String>) -> Unit) =
        StartupCommand(shell, config, mock(), ProfileOpener(shell), engine, dispatch)

    private fun StartupCommand.runWith(args: String) {
        val result = test(args.split(' '))
        assertEquals(0, result.statusCode, result.output)
    }

    private fun capture(
        dir: Path,
        platform: String,
    ): Path {
        val target = "example.app"
        val metadata = mapOf("bundle_id" to target, "serial" to "emulator", "target_identifier" to "sim")
        Json.write(dir.resolve("capture_metadata.json"), metadata)
        StartupCapture(1, platform, target, dir.fileName.toString(), 4096, emptyMap(), emptyMap(), emptyList(), emptyMap(), emptyList())
            .save(dir)
        return dir.resolve("report.html")
    }

    @Test fun `Android io records independent launches and analyzes saved captures once`() {
        val requests = mutableListOf<AndroidFaultRequest>()
        val dir = root.resolve("recordings")
        val command =
            command { cmd, args ->
                if (cmd is AndroidFaultsCommand) {
                    AndroidFaultsCommand(shell, config, engine) {
                        requests += it
                        capture(it.output, "android")
                    }.parse(args)
                } else {
                    cmd.parse(args)
                }
            }
        command.runWith(
            "--platform android -p example.app --preset io --compilation as-is --max-resident-pages 4 " +
                "--runs 2 --reboot-before-collect --reclaim-mapped-apks --out $dir",
        )
        assertEquals(listOf("run-01", "run-02"), requests.map { it.output.fileName.toString() })
        assertTrue(
            requests.all {
                it.cpuSamples &&
                    it.ioEvidence &&
                    it.rebootBeforeCollect &&
                    it.reclaimMappedApks &&
                    it.compilation == "as-is"
            },
        )
        assertEquals("emulator", requests.last().device)
        assertEquals(4, requests.last().maxResidentPages)
        val session = Json.readMap(dir.resolve("session.json"))
        assertEquals("mperf-session", session["format"])
        assertEquals(2, session["runs"])
        assertEquals("example.app", session["target"])
        val files = session["files"] as Map<*, *>
        assertFalse("session.json" in files)
        for (path in listOf("run-01/capture.json", "run-02/capture.json", "summary/analysis.json")) {
            assertEquals(Files.size(dir.resolve(path)), (files[path] as Number).toLong())
        }
    }

    @Test fun `iOS app identity overrides config and CPU sampling can be disabled`() {
        val app = Files.createDirectory(root.resolve("Example.app"))
        val dir = root.resolve("session")
        val command =
            command { cmd, args ->
                if (cmd is IosFaultsCommand) {
                    IosFaultsCommand(shell, config, engine) {
                        assertEquals(null, it.bundleIdentifier)
                        assertEquals(app, it.app)
                        assertEquals("none", it.cachePolicy)
                        assertEquals(5, it.timeLimit)
                        assertEquals(1.5, it.settleSeconds)
                        assertFalse(it.cpuSamples)
                        capture(it.output, "ios")
                    }.parse(args)
                } else {
                    cmd.parse(args)
                }
            }
        command.runWith("--platform ios --app $app --cache-policy none --time-limit 5s --settle-seconds 1.5 --no-cpu-samples -o $dir")
        assertEquals("example.app", Json.readMap(dir.resolve("session.json"))["target"])
    }

    @Test fun `CPU and memory route to native profilers and retain every result`() {
        fun record(
            flags: String,
            check: (CliktCommand, List<String>) -> Unit,
        ) {
            val dir = root.resolve(flags.hashCode().toString())
            val cmd =
                command { recorder, args ->
                    check(recorder, args)
                    assertEquals("none", args[args.indexOf("--ui") + 1])
                    val path = Path.of(args[args.indexOf("--out") + 1])
                    Files.createDirectories(path.parent)
                    Files.writeString(path, "trace")
                }
            cmd.runWith("$flags -o $dir")
            assertEquals(1, (Json.readMap(dir.resolve("session.json"))["files"] as Map<*, *>).size)
        }
        record("--platform android -p app --preset cpu") { cmd, _ -> assertIs<AndroidStartCommand>(cmd) }
        record("--platform android -p app --preset cpu -t Example#test") { cmd, args ->
            assertIs<AndroidCollectCommand>(cmd)
            assertTrue("Example#test" in args)
            assertFalse("--heap-dump" in args)
        }
        record("--platform android -p app --preset memory -i runner --timing") { cmd, args ->
            assertIs<AndroidCollectCommand>(cmd)
            assertTrue("--heap-dump" in args && "--timing" in args)
        }
        for ((preset, template) in mapOf("cpu" to "Time Profiler", "memory" to "Allocations")) {
            record("--platform ios --preset $preset") { cmd, args ->
                assertIs<IosStartCommand>(cmd)
                assertEquals(template, args[args.indexOf("--template") + 1])
                assertEquals("5s", args[args.indexOf("--time-limit") + 1])
            }
        }
    }

    @Test fun `refuse incompatible options and existing sessions before dispatch`() {
        val output = root.resolve("fresh")
        for (bad in listOf(
            "--runs 0",
            "--runs 21",
            "--cache-policy none",
            "--timing",
            "--preset cpu --mapping x",
            "--preset cpu --reboot-before-collect",
        )) {
            val cmd = command { _, _ -> error("Must not record") }
            assertNotEquals(0, cmd.test("--platform android -p app $bad --out $output").statusCode)
            assertFalse(Files.exists(output))
        }
        val cmd = command { _, _ -> error("Must not overwrite") }
        assertNotEquals(0, cmd.test("--platform ios -b app --out $root").statusCode)
    }
}
