package com.bromano.mobile.perf.profilers.method

import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import com.github.ajalt.clikt.core.PrintMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MethodProfilerTest {
    @TempDir
    lateinit var directory: Path

    private val shell = FakeShell()
    private val adb = Adb("device", shell)
    private val output get() = directory.resolve("capture.trace")
    private var running = true
    private val complete = "SLOW...\n*threads\n*methods\n*end\n"
    private var downloaded = complete
    private var tail = { complete.takeLast(6) }

    init {
        shell.runCommandResponses["adb -s device shell getprop ro.build.version.sdk"] = "35"
        shell.runArgumentsHandler = { args, _, _ ->
            val stdout =
                when {
                    "pull" in args -> {
                        Files.writeString(Path.of(args.last()), downloaded)
                        ""
                    }
                    args.last().startsWith("tail -c 6 ") -> tail()
                    args.last().startsWith("stat ") -> complete.length.toString()
                    args.last().startsWith("pidof ") && running -> "42"
                    args.last().startsWith("cmd package") -> "app/.Activity"
                    else -> ""
                }
            CommandResult(0, stdout, "")
        }
    }

    @Test
    fun `cold and running captures each own one trace through cleanup`() {
        val profiler = MethodProfiler(adb, flushPollMs = 1) {}
        for (active in listOf(true, false)) {
            running = active
            shell.runArgumentsCalls.clear()
            profiler.execute("app", output)
            val calls = shell.runArgumentsCalls
            val remote = calls.single { "pull" in it }[4]
            assertTrue(remote.startsWith("/data/local/tmp/mperf-"))
            val expected =
                if (active) {
                    "am profile start --streaming --clock-type wall 'app' $remote"
                } else {
                    "am start --start-profiler $remote --streaming 'app/.Activity'"
                }
            assertTrue(calls.any { it.last() == expected })
            assertTrue(calls.any { it.last() == "am profile stop 'app'" })
            assertEquals("rm -f $remote", calls.last().last())
            assertEquals(complete, Files.readString(output))
        }
    }

    @Test
    fun `waits through a pause between stream records before measuring and pulling once`() {
        var probes = 0
        tail = { if (++probes <= 6) "rkload" else complete.takeLast(6) }
        MethodProfiler(adb, flushPollMs = 1) {}.execute("app", output)
        val commands = shell.runArgumentsCalls.map { it.last() }
        assertEquals(7, probes)
        assertTrue(commands.indexOfLast { it.startsWith("tail ") } < commands.indexOfFirst { it.startsWith("stat ") })
        assertEquals(1, shell.runArgumentsCalls.count { "pull" in it })
        assertEquals(complete, Files.readString(output))
    }

    @Test
    fun `missing summary times out without downloading a partial trace`() {
        tail = { "rkload" }
        Files.writeString(output, "previous")
        val profiler = MethodProfiler(adb, flushTimeoutMs = 10, flushPollMs = 1) {}
        assertFailsWith<PrintMessage> { profiler.execute("app", output) }
        assertTrue(shell.runArgumentsCalls.none { "pull" in it })
        assertTrue(
            shell.runArgumentsCalls
                .last()
                .last()
                .startsWith("rm -f "),
        )
        assertEquals("previous", Files.readString(output))
    }

    @Test
    fun `a same-size download missing the summary cannot replace a previous trace`() {
        downloaded = complete.dropLast(6) + "rkload"
        Files.writeString(output, "previous")
        val profiler = MethodProfiler(adb) {}
        assertFailsWith<IllegalStateException> { profiler.execute("app", output) }
        assertEquals("previous", Files.readString(output))
    }

    @Test
    fun `interruption stops the profiler without publishing`() {
        val profiler = MethodProfiler(adb) { error("cancelled") }
        assertFailsWith<IllegalStateException> { profiler.execute("app", output) }
        assertEquals(
            "am profile stop 'app'",
            shell.runArgumentsCalls
                .dropLast(1)
                .last()
                .last(),
        )
        assertTrue(
            shell.runArgumentsCalls
                .last()
                .last()
                .startsWith("rm -f /data/local/tmp/mperf-"),
        )
        assertTrue(Files.notExists(output))
    }
}
