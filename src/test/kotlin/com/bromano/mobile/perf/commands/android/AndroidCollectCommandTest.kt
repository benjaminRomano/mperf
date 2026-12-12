package com.bromano.mobile.perf.commands.android

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import com.bromano.mobile.perf.utils.ProfileOpener
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidCollectCommandTest {
    @TempDir
    lateinit var directory: Path

    private val shell =
        object : FakeShell() {
            override fun selectChoice(
                choices: List<String>,
                prompt: String?,
            ): String = choices.last()
        }.apply {
            runCommandResponses["adb -s device shell getprop ro.build.version.sdk"] = "37"
            runArgumentsHandler = { args, _, _ ->
                val result =
                    when {
                        "pull" in args -> {
                            Files.write(Path.of(args.last()), byteArrayOf(10, 0))
                            ""
                        }
                        "-e logOnly" in args.last() ->
                            listOf("First", "Second").joinToString("\n") {
                                "INSTRUMENTATION_STATUS: class=$it\nINSTRUMENTATION_STATUS: test=startup"
                            }
                        "am instrument" in args.last() -> "INSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_CODE: -1"
                        args.last().startsWith("ls ") -> "capture.perfetto-trace"
                        args.last().startsWith("stat ") -> "2"
                        else -> ""
                    }
                CommandResult(0, result, "")
            }
        }

    private val output get() = directory.resolve("my capture.pb")

    private fun collect(
        test: String,
        vararg options: String,
    ) {
        AndroidCollectCommand(shell, Config(), ProfileOpener(shell))
            .parse(
                listOf(
                    "-p",
                    "app",
                    "-i",
                    "benchmark/Runner",
                    "-d",
                    "device",
                    "-t",
                    test,
                    "-o",
                    output.toString(),
                    "--ui",
                    "none",
                ) + options,
            )
    }

    @Test
    fun `qualified case skips enumeration and publishes one sampled trace`() {
        collect("Example#startup")
        val command = shell.runArgumentsCalls.first().last()
        assertContains(command, "-e class 'Example#startup'")
        assertContains(command, "androidx.benchmark.profiling.mode StackSampling")
        assertContains(command, "androidx.benchmark.profiling.sampleFrequency 100 ")
        assertContains(command, "androidx.benchmark.dryRunMode.enable true")
        assertTrue(
            shell.runArgumentsCalls
                .last()
                .last()
                .startsWith("rm -rf '/storage/emulated/0/Android/media/benchmark/mperf-"),
        )
        assertEquals(2, Files.size(output))
    }

    @Test
    fun `short name lets the user select the second matching class`() {
        collect("startup", "--no-sampling")
        val command = shell.runArgumentsCalls[1].last()
        assertContains(command, "-e class 'Second#startup'")
        assertContains(command, "profiling.mode None")
        assertTrue("sampleFrequency" !in command)
    }

    @Test
    fun `heap failure preserves the trace and cleans both device files`() {
        val error = assertFailsWith<PrintMessage> { collect("Example#startup", "--heap-dump") }
        assertContains(error.message.orEmpty(), "Heap dump failed")
        assertEquals(1, error.statusCode)
        assertEquals(2, Files.size(output))
        assertContains(shell.runArgumentsCalls.first().last(), "am dumpheap -g")
        assertContains(shell.runArgumentsCalls.last().last(), ".hprof")
    }

    @Test
    fun `preserves existing heap without starting the test`() {
        val previous = Files.writeString(directory.resolve("my capture.hprof"), "previous")
        assertFailsWith<PrintMessage> { collect("Example#startup", "--heap-dump") }
        assertEquals("previous", Files.readString(previous))
        assertTrue(shell.runArgumentsCalls.isEmpty())
    }

    @Test
    fun `invalid runner fails before starting instrumentation`() {
        val result = AndroidCollectCommand(shell, Config(), ProfileOpener(shell)).test("-p app -d device -i ../outside")
        assertTrue(result.statusCode != 0)
        assertTrue(shell.runArgumentsCalls.isEmpty())
    }
}
