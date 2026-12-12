package com.bromano.mobile.perf.profilers.method

import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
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

    init {
        shell.runCommandResponses["adb -s device shell getprop ro.build.version.sdk"] = "35"
        shell.runArgumentsHandler = { args, _, _ ->
            val stdout =
                when {
                    "pull" in args -> {
                        Files.writeString(Path.of(args.last()), "trace")
                        ""
                    }
                    args.last().startsWith("stat ") -> "5"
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
            assertEquals("trace", Files.readString(output))
        }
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
