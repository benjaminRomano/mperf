package com.bromano.mobile.perf.profilers.perfetto

import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import org.junit.jupiter.api.Test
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
}
