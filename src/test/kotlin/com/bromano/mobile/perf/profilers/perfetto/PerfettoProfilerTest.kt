package com.bromano.mobile.perf.profilers.perfetto

import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.nio.file.Files
import kotlin.io.path.createTempFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PerfettoProfilerTest {
    @Test
    fun `stops only the returned PID and cleans up on interruption`() {
        val shell = FakeShell()
        shell.runCommandResponses["adb -s emulator shell getprop ro.build.version.sdk"] = "37"
        shell.runArgumentsHandler = { _, _, _ -> CommandResult(0, "4321\n", "") }
        val adb = Adb("emulator", shell)
        val profiler = PerfettoProfiler(adb) { error("interrupted") }
        val output = createTempFile()
        assertFailsWith<IllegalStateException> { profiler.execute("com.example", output) }
        val commands = shell.runArgumentsCalls.map { it.last() }
        assertTrue(commands.first().contains("perfetto --background-wait"))
        assertTrue(commands[1].contains("kill -TERM 4321"))
        assertTrue(commands.last().startsWith("rm -f "))
        assertTrue(commands.none { it.contains("killall") })
    }

    @Test
    fun `truncated transfer preserves the previous local capture`() {
        val shell = FakeShell()
        shell.runArgumentsHandler = { _, _, _ -> CommandResult(0, "100", "") }
        val output = createTempFile()
        Files.writeString(output, "original")
        assertFailsWith<IllegalStateException> { Adb("emulator", shell).pullCapture("/trace", output) }
        assertEquals("original", Files.readString(output))
    }

    @Test
    fun `executeTest runs instrumentation and pulls single perfetto trace`() {
        val pkg = "com.example.macrobenchmark"
        val instr = "$pkg/androidx.test.runner.AndroidJUnitRunner"
        val testCase = "$pkg.benchmark.LoginBenchmark#loginByIntent"
        val mediaDir = "/storage/emulated/0/Android/media/$pkg/"
        val producedTrace = "LoginBenchmark_loginByIntent_iter000_2025-09-07-22-20-24.perfetto-trace"

        val adb =
            mock<Adb> {
                on { getDirUsableByAppAndShell(eq(pkg)) } doReturn mediaDir
                on { ls(eq(mediaDir), eq(true)) } doReturn emptyList()
                on { ls(eq(mediaDir)) } doReturn listOf(producedTrace)
                on { shell(any(), any(), any()) } doReturn "INSTRUMENTATION_CODE: -1"
            }

        val out = createTempFile("trace", ".perfetto-trace")

        val profiler = PerfettoProfiler(adb)
        profiler.executeTest(pkg, instr, testCase, out)

        val expectedCmd =
            "am instrument -w -r -e class \"$testCase\" " +
                "-e additionalTestOutputDir \"$mediaDir\" " +
                "-e androidx.benchmark.dryRunMode.enable \"true\" " +
                "-e androidx.benchmark.suppressErrors \"EMULATOR\" " +
                instr

        verify(adb).shell(eq(expectedCmd), any(), any())
        verify(adb).ls(eq(mediaDir), eq(true))
        verify(adb).ls(eq(mediaDir))
        verify(adb).pull(eq(mediaDir + producedTrace), eq(out.toString()))
    }

    @Test
    fun `executeTest throws when no perfetto trace found`() {
        val pkg = "com.example.macrobenchmark"
        val instr = "$pkg/androidx.test.runner.AndroidJUnitRunner"
        val testCase = "$pkg.benchmark.LoginBenchmark#loginByIntent"
        val mediaDir = "/storage/emulated/0/Android/media/$pkg/"

        val adb =
            mock<Adb> {
                on { getDirUsableByAppAndShell(eq(pkg)) } doReturn mediaDir
                on { ls(eq(mediaDir), eq(true)) } doReturn emptyList()
                on { ls(eq(mediaDir)) } doReturn emptyList()
                on { shell(any(), any(), any()) } doReturn "INSTRUMENTATION_CODE: -1"
            }

        val out = createTempFile("trace", ".perfetto-trace")

        val profiler = PerfettoProfiler(adb)

        var thrown = false
        try {
            profiler.executeTest(pkg, instr, testCase, out)
        } catch (e: Exception) {
            thrown = true
        }
        assert(thrown)
    }
}
