package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.utils.CommandResult
import com.bromano.mobile.perf.utils.FakeShell
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DoctorCommandTest {
    private val shell = FakeShell()
    private val command = DoctorCommand(shell, Config())

    private fun android(
        sdk: String = "37",
        uid: String = "0",
        kernel: String = "16",
    ) {
        shell.runArgumentsHandler = { args, _, _ ->
            if (args != listOf("adb", "version")) assertEquals(listOf("adb", "-s", "test"), args.take(3))
            val reply =
                when (val probe = args.last()) {
                    "version" -> "Android Debug Bridge version 1.0.41"
                    "get-state" -> "device"
                    "getprop sys.boot_completed", "getprop ro.kernel.qemu" -> "1"
                    "getprop ro.build.version.sdk" -> sdk
                    "getprop ro.product.cpu.abi" -> "arm64-v8a"
                    "pm path 'example.app'" -> "package:/data/app/base.apk"
                    "pm list instrumentation" -> "instrumentation:example.runner/Runner (target=example.runner)"
                    "command -v perfetto" -> "/system/bin/perfetto"
                    "getconf PAGE_SIZE" -> "16384"
                    "grep '^KernelPageSize:' /proc/self/smaps | sort -u" -> "KernelPageSize: $kernel kB"
                    "id -u" -> uid
                    else -> error("Unexpected device command $probe")
                }
            CommandResult(0, reply, "")
        }
    }

    @Test
    fun `host check never selects a device`() {
        android()
        assertEquals(0, command.test("--platform android").statusCode)
        assertEquals(listOf(listOf("adb", "version")), shell.runArgumentsCalls)
        assertTrue(shell.runCommandCalls.isEmpty())
    }

    @Test
    fun `explicit emulator checks app kernel page size and capability limits`() {
        android()
        val result = command.test("--platform android -d test -p example.app")
        assertEquals(0, result.statusCode)
        assertContains(result.output, "Installed example.app")
        assertContains(result.output, "userspace 16384, kernel 16384")
        assertContains(result.output, "1 instrumentation")
        assertContains(result.output, "profileable or debuggable")
        assertFalse(result.output.contains("requires root"))
        assertTrue(shell.runCommandCalls.isEmpty())
    }

    @Test
    fun `unprivileged older device can record timelines without claiming sampled or rooted capture`() {
        android("29", "2000", "4")
        val result = command.test("--platform android --device test")
        assertEquals(0, result.statusCode)
        assertContains(result.output, "built in")
        assertContains(result.output, "requires Android 13")
        assertContains(result.output, "requires root")
        assertContains(result.output, "page sizes unverified or different")
    }

    @Test
    fun `offline device fails without inspecting other devices`() {
        shell.runArgumentsHandler = { _, _, _ -> CommandResult(1, "", "offline") }
        val result = command.test("--platform android --device test")
        assertEquals(1, result.statusCode)
        assertContains(result.output, "authorize USB debugging")
        assertEquals(listOf("adb", "-s", "test", "get-state"), shell.runArgumentsCalls.last())
    }

    private fun ios(
        devices: String,
        state: String = "Booted",
    ) {
        shell.runArgumentsHandler = { args, _, _ ->
            val output =
                when (args.joinToString(" ")) {
                    "xcodebuild -version" -> "Xcode"
                    "xcrun xctrace list templates" -> "Time Profiler\nAllocations"
                    "xcrun xctrace list instruments" -> "Virtual Memory Trace\nTime Profiler"
                    "xcrun xctrace list devices" -> devices
                    "xcrun --find devicectl" -> "devicectl"
                    "xcrun simctl list devices test --json" ->
                        """{"devices":{"iOS":[{"name":"Phone","udid":"test","state":"$state"}]}}"""
                    "xcrun simctl list devices phone --json" -> """{"devices":{}}"""
                    else -> error("Unexpected command $args")
                }
            CommandResult(0, output, "")
        }
    }

    @Test
    fun `checks only the selected simulator and its exact app`() {
        ios("")
        shell.runCommandResponses["xcrun simctl get_app_container 'test' 'example.app' app"] = "/tmp/Example.app"
        val result = command.test("--platform ios -d test -b example.app")
        assertEquals(0, result.statusCode)
        assertContains(result.output, "Booted Simulator")
        assertContains(result.output, "Installed example.app")
        assertContains(result.output, "Virtual Memory Trace available")
        assertEquals(1, shell.runCommandCalls.size)
    }

    @Test
    fun `never boots a shutdown simulator or selects an offline physical device`() {
        ios("== Devices ==\n== Devices Offline ==\nPhone (phone)", "Shutdown")
        assertContains(command.test("--platform ios -d test").output, "Shutdown")
        assertEquals(1, DoctorCommand(shell, Config()).test("--platform ios -d phone").statusCode)
        assertTrue(shell.runCommandCalls.isEmpty())
    }

    @Test
    fun `physical app lookup requires a matching bundle ID`() {
        ios("== Devices ==\nPhone (phone)\n== Simulators ==")
        shell.runCommandHandler = { args, _, _, _, _ ->
            assertTrue(args.startsWith("xcrun devicectl device info apps --device 'phone' --bundle-id 'example.app'"))
            val file = Path.of(args.substringAfter("--json-output '").substringBefore("'"))
            Files.writeString(file, """{"result":{"apps":[{"bundleIdentifier":"example.other"}]}}""")
            ""
        }
        val result = command.test("--platform ios -d phone -b example.app")
        assertEquals(1, result.statusCode)
        assertContains(result.output, "strict cold-cache verification unavailable")
        assertContains(result.output, "Cannot verify example.app")
    }
}
