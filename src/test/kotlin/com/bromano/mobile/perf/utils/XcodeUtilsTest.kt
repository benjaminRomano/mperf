package com.bromano.mobile.perf.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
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
    private lateinit var shell: FakeShell
    private lateinit var xcodeUtils: XcodeUtils

    @BeforeEach
    fun setUp() {
        shell = FakeShell()
        xcodeUtils = XcodeUtils("test-device-id", shell)
    }

    private fun simulatorJson(
        state: String = "Booted",
        udid: String = "12345678-1234-1234-1234-123456789012",
        name: String = "iPhone 15",
    ): String =
        """
        {
          "devices": {
            "com.apple.CoreSimulator.SimRuntime.iOS-17-0": [
              {"name":"$name","udid":"$udid","state":"$state","isAvailable":true}
            ]
          }
        }
        """.trimIndent()

    @Test
    fun `getAvailableDevices parses simulator output correctly`() {
        shell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()

        val devices = xcodeUtils.getAvailableDevices()

        assertEquals(1, devices.size)
        assertTrue(devices[0].startsWith("Simulator:"))
        assertTrue(devices[0].contains("12345678-1234-1234-1234-123456789012"))
        assertTrue(devices[0].contains("Booted"))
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
        xcodeUtils = XcodeUtils("test-device-id", shell, temporaryFile = { jsonOutput })

        shell.runCommandResponses["xcrun simctl list devices available --json"] = ""

        val devices = xcodeUtils.getAvailableDevices()

        assertEquals(1, devices.size)
        assertTrue(devices[0].startsWith("Device:"))
        assertTrue(devices[0].contains("ABCDEF12-3456-7890-ABCD-EF1234567890"))
    }

    @Test
    fun `getAvailableDevices handles no devices available`() {
        shell.runCommandResponses["xcrun simctl list devices available --json"] = ""

        val devices = xcodeUtils.getAvailableDevices()

        assertTrue(devices.isEmpty())
    }

    @Test
    fun `isSimulatorIdentifier checks CoreSimulator inventory instead of UUID shape`() {
        shell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()

        assertTrue(xcodeUtils.isSimulatorIdentifier("12345678-1234-1234-1234-123456789012"))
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
    fun `launchApp on simulator calls simctl launch`() {
        val simulatorShell = FakeShell()
        simulatorShell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()
        simulatorShell.runCommandResponses[
            "xcrun simctl launch '12345678-1234-1234-1234-123456789012' 'com.example.app'",
        ] = "com.example.app: 321"
        val simulatorUtils = XcodeUtils("12345678-1234-1234-1234-123456789012", simulatorShell)

        simulatorUtils.launchApp("com.example.app")

        assertTrue(
            "xcrun simctl launch '12345678-1234-1234-1234-123456789012' 'com.example.app'" in
                simulatorShell.runCommandCalls,
        )
    }

    @Test
    fun `isAppRunning on simulator checks launchctl list`() {
        val simulatorShell = FakeShell()
        simulatorShell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()
        simulatorShell.runCommandResponses[
            "xcrun simctl spawn '12345678-1234-1234-1234-123456789012' launchctl list",
        ] = "123\t0\tUIKitApplication:com.example.app[abc]\n456\t0\tUIKitApplication:com.example.application[def]"
        val simulatorUtils = XcodeUtils("12345678-1234-1234-1234-123456789012", simulatorShell)

        assertTrue(simulatorUtils.isAppRunning("com.example.app"))
        assertFalse(simulatorUtils.isAppRunning("com.unknown"))
    }

    @Test
    fun `Allocations attaches to the running app on its simulator`() {
        val simulatorShell = FakeShell()
        val simulatorId = "12345678-1234-1234-1234-123456789012"
        simulatorShell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()
        simulatorShell.runCommandResponses["xcrun simctl spawn '$simulatorId' launchctl list"] =
            "123\t0\tUIKitApplication:com.example.app[abc]"
        val command = mutableListOf<String>()
        val simulatorUtils =
            XcodeUtils(simulatorId, simulatorShell, processStarter = {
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
    fun `Time Profiler targets the PID returned by simctl on the selected simulator`() {
        val simulatorId = "12345678-1234-1234-1234-123456789012"
        shell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()
        shell.runCommandResponses["xcrun simctl launch '$simulatorId' 'com.example.app'"] = "com.example.app: 321"
        val command = mutableListOf<String>()
        val simulatorUtils =
            XcodeUtils(
                simulatorId,
                shell,
                awaitSimulatorProcessRegistration = {},
                processStarter = {
                    command += it.command()
                    FakeShell.FakeProcess()
                },
            )

        simulatorUtils.record("Time Profiler", emptyList(), "com.example.app", "/tmp/my output.trace", "2s")

        assertEquals(321L, simulatorUtils.lastRecordedProcessId)
        assertEquals(listOf("--attach", "321"), command.takeLast(2))
        assertTrue(listOf("--device", simulatorId) in command.windowed(2))
        assertTrue(listOf("--output", "/tmp/my output.trace") in command.windowed(2))
        assertFalse("--all-processes" in command)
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
        val simulatorShell = FakeShell()
        val simulatorId = "12345678-1234-1234-1234-123456789012"
        simulatorShell.runCommandResponses["xcrun simctl list devices available --json"] = simulatorJson()
        simulatorShell.runCommandResponses[
            "xcrun simctl get_app_container '$simulatorId' 'com.example.app' app",
        ] = "/tmp/Example.app"
        val simulatorUtils = XcodeUtils(simulatorId, simulatorShell)

        assertTrue(simulatorUtils.isAppInstalled("com.example.app"))
        assertFalse(simulatorUtils.isAppInstalled("com.example.other"))
    }
}
