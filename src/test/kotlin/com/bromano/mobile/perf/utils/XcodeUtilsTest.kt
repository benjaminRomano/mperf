package com.bromano.mobile.perf.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith

class XcodeUtilsTest {
    private val simulatorId = "12345678-1234-1234-1234-123456789012"
    private val listDevices = "xcrun simctl list devices available --json"
    private val processes = "xcrun simctl spawn '$simulatorId' launchctl list"
    private val shell =
        FakeShell().apply {
            runCommandResponses[listDevices] =
                """
                {"devices":{"com.apple.CoreSimulator.SimRuntime.iOS-17-0":[
                    {"name":"iPhone 15","udid":"$simulatorId","state":"Booted","isAvailable":true}
                ]}}
                """.trimIndent()
        }
    private val simulator = XcodeUtils(simulatorId, shell)
    private val xcodeUtils = XcodeUtils("test-device-id", shell)

    @Test
    fun `getAvailableDevices parses simulator output correctly`() {
        assertEquals(listOf("Simulator: iPhone 15 ($simulatorId) [Booted]"), xcodeUtils.getAvailableDevices())
    }

    @Test
    fun `getAvailableDevices parses physical device JSON correctly`(
        @TempDir tempDir: Path,
    ) {
        val deviceOutput =
            """
            {"result":{"devices":[{
              "identifier":"ABCDEF12-3456-7890-ABCD-EF1234567890",
              "connectionProperties":{"tunnelState":"connected"},
              "deviceProperties":{"name":"My iPhone"}
            }]}}
            """.trimIndent()
        val jsonOutput = tempDir.resolve("devices.json").also { it.writeText(deviceOutput) }
        val utils = XcodeUtils("test-device-id", shell, temporaryFile = { jsonOutput })

        shell.runCommandResponses[listDevices] = ""

        val devices = utils.getAvailableDevices()

        assertEquals(1, devices.size)
        assertTrue(devices[0].startsWith("Device:"))
        assertTrue(devices[0].contains("ABCDEF12-3456-7890-ABCD-EF1234567890"))
    }

    @Test
    fun `getAvailableDevices handles no devices available`() {
        shell.runCommandResponses[listDevices] = ""

        val devices = xcodeUtils.getAvailableDevices()

        assertTrue(devices.isEmpty())
    }

    @Test
    fun `isSimulatorIdentifier checks CoreSimulator inventory instead of UUID shape`() {
        assertTrue(xcodeUtils.isSimulatorIdentifier(simulatorId))
        assertFalse(xcodeUtils.isSimulatorIdentifier("ABCDEF12-3456-7890-ABCD-EF1234567890"))
    }

    @Test
    fun `getInstrumentsTemplates parses xctrace output correctly`() {
        val xctraceOutput =
            """
            == Standard Templates ==
            Activity Monitor
            Allocations
            Time Profiler
            """.trimIndent()

        shell.runCommandResponses["xcrun xctrace list templates"] = xctraceOutput

        val templates = xcodeUtils.getInstrumentsTemplates()

        assertTrue("Time Profiler" in templates)
        assertTrue("Allocations" in templates)
        assertFalse(templates.any { it.startsWith("==") })
    }

    @Test
    fun `isAppRunning matches the complete bundle ID`() {
        shell.runCommandResponses[processes] = "456\t0\tUIKitApplication:com.example.application[def]"
        assertTrue(simulator.isAppRunning("com.example.application"))
        assertFalse(simulator.isAppRunning("com.example.app"))
    }

    @Test
    fun `Allocations attaches to the running app on its simulator`() {
        shell.runCommandResponses[processes] =
            "123\t0\tUIKitApplication:com.example.app[abc]"
        val command = mutableListOf<String>()
        val simulatorUtils =
            XcodeUtils(simulatorId, shell, processStarter = {
                command += it.command()
                FakeShell.FakeProcess()
            })

        simulatorUtils.record(
            template = "Allocations",
            instruments = listOf("Core Animation", "Time Profiler"),
            bundleIdentifier = "com.example.app",
            outputPath = "/tmp/output.trace",
            timeLimit = "2s",
        )

        assertEquals(listOf("--attach", "123"), command.takeLast(2))
        assertTrue(listOf("--device", simulatorId) in command.windowed(2))
        assertTrue(listOf("--instrument", "Core Animation") in command.windowed(2))
        assertTrue(listOf("--instrument", "Time Profiler") in command.windowed(2))
        assertFalse("--all-processes" in command)
    }

    @Test
    fun `retries a timed attach on the same simulator PID without relaunching`(
        @TempDir dir: Path,
    ) {
        val launch = "xcrun simctl launch '$simulatorId' 'com.example.app'"
        val output = dir.resolve("my output.trace").toString()
        shell.runCommandResponses[launch] = "com.example.app: 321"
        val commands = mutableListOf<List<String>>()
        val utils =
            XcodeUtils(simulatorId, shell, awaitSimulatorProcessRegistration = {}, processStarter = {
                commands.add(it.command().toList())
                shell.runCommandResponses[processes] = "321\t0\tUIKitApplication:com.example.app[abc]"
                FakeShell.FakeProcess(exitCode = if (commands.size == 1) 21 else 0)
            })

        utils.record("Time Profiler", emptyList(), "com.example.app", output, "2s")

        assertEquals(1, shell.runCommandCalls.count { it == launch })
        assertEquals(321L, utils.lastRecordedProcessId)
        val command = commands.first()
        assertEquals(listOf(command, command), commands)
        assertEquals(listOf("--attach", "321"), command.takeLast(2))
        assertTrue(listOf("--device", simulatorId) in command.windowed(2))
        assertTrue(listOf("--output", output) in command.windowed(2))
        assertFalse("--all-processes" in command)
    }

    @Test
    fun `attach retry stops on a changed PID, partial trace or other recording error`(
        @TempDir dir: Path,
    ) {
        fun attempts(
            exit: Int,
            pid: Int,
            output: Path,
        ): Int {
            var count = 0
            shell.runCommandResponses[processes] = "321\t0\tUIKitApplication:com.example.app[abc]"
            val utils =
                XcodeUtils(simulatorId, shell, processStarter = {
                    count++
                    shell.runCommandResponses[processes] = "$pid\t0\tUIKitApplication:com.example.app[abc]"
                    FakeShell.FakeProcess(exitCode = exit)
                })
            assertFailsWith<XcTrace.RecordingFailure> {
                utils.record("Time Profiler", emptyList(), "com.example.app", output.toString(), "2s")
            }
            return count
        }

        val trace = dir.resolve("out.trace")
        assertEquals(2, attempts(21, 321, trace))
        assertEquals(1, attempts(21, 322, trace))
        assertEquals(1, attempts(1, 321, trace))
        trace.writeText("partial")
        assertEquals(1, attempts(21, 321, trace))
    }

    @Test
    fun `physical devices still launch by bundle identifier`() {
        val command = mutableListOf<String>()
        val utils =
            XcodeUtils("test-device-id", shell, processStarter = {
                command += it.command()
                FakeShell.FakeProcess()
            })
        utils.record("Time Profiler", emptyList(), "com.example.app", "/tmp/output.trace", "2s")
        assertEquals(listOf("--launch", "--", "com.example.app"), command.takeLast(3))
        assertTrue(listOf("--device", "test-device-id") in command.windowed(2))
    }

    @Test
    fun `recording reserves time for Xcode finalization and distinguishes timeout from recorder failure`() {
        val recorder = mock(Process::class.java)
        `when`(recorder.waitFor(303_000, TimeUnit.MILLISECONDS)).thenReturn(false, true, true)
        val timeout =
            assertFailsWith<IllegalStateException> {
                XcTrace.awaitCompletion(recorder, "3s") { "saving trace" }
            }
        assertTrue(timeout.message.orEmpty().contains("timed out"))
        verify(recorder, never()).exitValue()

        `when`(recorder.exitValue()).thenReturn(1, 0)
        val failure =
            assertFailsWith<IllegalStateException> {
                XcTrace.awaitCompletion(recorder, "3s") { "recording stopped" }
            }
        assertTrue(failure.message.orEmpty().contains("failed (1): recording stopped"))
        XcTrace.awaitCompletion(recorder, "3s") { error("Unexpected log read") }
    }

    @Test
    fun `timeout terminates the recorder and identifies the output directory`() {
        val process = mock(Process::class.java)
        `when`(process.isAlive).thenReturn(true)
        `when`(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(true)
        val utils = XcodeUtils("test-device-id", shell, processStarter = { process })

        val error =
            assertThrows(IllegalStateException::class.java) {
                utils.record("Time Profiler", emptyList(), "com.example.app", "/tmp/output.trace", "2m")
            }

        assertTrue(error.message.orEmpty().contains("timed out after 420s"))
        assertTrue(error.message.orEmpty().contains("/tmp/output.trace"))
        verify(process).destroy()
        verify(process, never()).destroyForcibly()
    }

    @Test
    fun `stuck recorder escalates to forced termination and reports if it survives`() {
        val process = mock(Process::class.java)
        `when`(process.isAlive).thenReturn(true)
        assertFailsWith<IllegalStateException> { XcTrace.terminate(process) }
        verify(process).destroy()
        verify(process).destroyForcibly()
    }

    @Test
    fun `interactive recording interrupts xctrace and allows time for symbolication`() {
        val process = mock(Process::class.java)
        `when`(process.isAlive).thenReturn(true, false)
        `when`(process.pid()).thenReturn(321)
        `when`(process.waitFor(300_000, TimeUnit.MILLISECONDS)).thenReturn(true)
        val utils = XcodeUtils("test-device-id", shell, awaitStop = {}, processStarter = { process })

        utils.record("Time Profiler", emptyList(), "com.example.app", "/tmp/output.trace")

        assertEquals(listOf("/bin/kill", "-INT", "321"), shell.runArgumentsCalls.single())
        verify(process, never()).destroy()
    }

    @Test
    fun `isAppInstalled checks exact simulator bundle identifier`() {
        shell.runCommandResponses[
            "xcrun simctl get_app_container '$simulatorId' 'com.example.app' app",
        ] = "/tmp/Example.app"

        assertTrue(simulator.isAppInstalled("com.example.app"))
        assertFalse(simulator.isAppInstalled("com.example.other"))
    }
}
