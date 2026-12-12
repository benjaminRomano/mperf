package com.bromano.mobile.perf.profilers.simpleperf

import com.bromano.mobile.perf.ProfilerOptionGroup
import com.bromano.mobile.perf.SimpleperfOptions
import com.bromano.mobile.perf.androidProfilerOptions
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.parse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SimpleperfProfilerTest {
    @TempDir
    lateinit var home: Path

    private val shell = FakeShell()
    private val process = mock<Process>()
    private val originalHome = System.getProperty("user.home")
    private val output get() = home.resolve("result.json.gz")
    private var root = false
    private var conversionFails = false

    @BeforeEach
    fun setup() {
        System.setProperty("user.home", home.toString())
        Files.createDirectories(home.resolve("symbol path"))
        Files.writeString(home.resolve("map file"), "")
        val scripts = Files.createDirectories(home.resolve(".mperf/simpleperf"))
        Files.writeString(scripts.resolve(".mperf-version"), "fc2494a2abd7ab21774d03deb09c1362bbb0bba8")
        Files.writeString(scripts.resolve("gecko_profile_generator.py"), "")
        whenever(process.isAlive).thenReturn(true)
        whenever(process.waitFor(any(), any())).thenReturn(true)
        shell.startProcessHandler = { process }
        shell.runCommandHandler = { cmd, _, _, _, _ ->
            when {
                cmd.startsWith("python3") -> {
                    check(!conversionFails) { "conversion failed" }
                    Files.writeString(Path.of(cmd.substringAfterLast("> ").trim('\'')), "profile")
                    ""
                }
                "ro.product.cpu.abi" in cmd -> "arm64-v8a"
                "sha256sum" in cmd -> "bf6d50d8ece60f5bc9c21aa3559993a99f868c0501040aeab3af0b911cb6a200"
                "cat /data/local/tmp/" in cmd -> "1234"
                else -> ""
            }
        }
        shell.runArgumentsHandler = { args, _, _ ->
            when {
                "pull" in args -> {
                    Files.writeString(Path.of(args.last()), "raw")
                    CommandResult(0, "", "")
                }
                args.last().startsWith("stat ") -> CommandResult(0, "3", "")
                root && args.last() == "su 0 sh -c 'id'" -> CommandResult(0, "uid=0(root)", "")
                else -> CommandResult(1, "", "not root")
            }
        }
    }

    @AfterEach
    fun restoreHome() {
        System.setProperty("user.home", originalHome)
    }

    private fun capture() {
        class Options : CliktCommand() {
            lateinit var captured: ProfilerOptionGroup
            private val profiler by androidProfilerOptions()

            override fun run() {
                captured = profiler
            }
        }

        val args = listOf("--format", "simpleperf", "--symfs", "$home/symbol path", "--mapping", "$home/map file", "--show-art-frames")
        val options = Options().apply { parse(args) }.captured as SimpleperfOptions
        SimpleperfProfiler(shell, Adb("device", shell), options, awaitStop = {}).execute("app", output)
    }

    @Test
    fun `session owns pid signal output and cleanup`() {
        capture()
        val start = shell.startProcessCommands.single()
        val data = shell.runArgumentsCalls.single { "pull" in it }[4]
        assertContains(start, "exec simpleperf record --app")
        assertContains(start, "-e cpu-clock -f 4000 -g")
        assertContains(start, "$data.pid")
        val stop = shell.runCommandCalls.single { "kill -INT" in it }
        assertContains(stop, "/proc/1234/cmdline")
        assertContains(stop, data)
        assertContains(stop, "kill -INT 1234")
        val conversion = shell.runCommandCalls.single { it.startsWith("python3") }
        assertContains(conversion, "--show-art-frames")
        assertContains(conversion, "--symfs '$home/symbol path'")
        assertContains(conversion, "--proguard-mapping-file '$home/map file'")
        assertContains(shell.runCommandCalls.last(), "rm -f $data $data.pid")
        assertEquals("profile", GZIPInputStream(Files.newInputStream(output)).bufferedReader().use { it.readText() })
    }

    @Test
    fun `root mode uses the pinned binary and larger buffer`() {
        root = true
        capture()
        val start = shell.startProcessCommands.single()
        assertContains(start, "exec /data/local/tmp/simpleperf record")
        assertContains(start, "--user-buffer-size 1G")
    }

    @Test
    fun `timeout or converter failure preserves the previous output`() {
        Files.writeString(output, "previous")
        conversionFails = true
        assertFailsWith<IllegalStateException> { capture() }
        assertEquals("previous", Files.readString(output))
        whenever(process.waitFor(any(), any())).thenReturn(false)
        shell.runArgumentsCalls.clear()
        assertFailsWith<IllegalStateException> { capture() }
        assertTrue(shell.runArgumentsCalls.none { "pull" in it })
        assertEquals("previous", Files.readString(output))
    }
}
