package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.Config
import com.bromano.mobile.perf.faults.kernelPageSizes
import com.bromano.mobile.perf.tools.AndroidNdk
import com.bromano.mobile.perf.tools.NativeTraceProcessor
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Shell
import com.bromano.mobile.perf.utils.XcodeUtils
import com.bromano.mobile.perf.utils.shellQuote
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import java.nio.file.Files

internal class DoctorCommand(
    private val shell: Shell,
    private val config: Config,
) : CliktCommand("doctor") {
    override fun help(context: Context) = "Check profiling tools and an optional device without recording or requesting root"

    private val platform by option("--platform", help = "Toolchain to check").choice("android", "ios").required()
    private val device by option("-d", "--device", help = "Android serial or iOS UDID")
    private val packageName by option("-p", "--package", help = "Installed Android package")
    private val bundle by option("-b", "--bundle", help = "Installed iOS bundle ID")

    override fun run() {
        if (platform == "android" && bundle != null) throw UsageError("Use --package on Android")
        if (platform == "ios" && packageName != null) throw UsageError("Use --bundle on iOS")
        if (device == null && (packageName != null || bundle != null)) throw UsageError("Checking an app requires --device")
        echo("Java ${Runtime.version().feature()} on ${System.getProperty("os.name")}")
        try {
            if (platform == "android") android() else ios()
        } catch (failure: Exception) {
            if (failure is InterruptedException) throw failure
            throw PrintMessage(failure.message ?: "Readiness check failed", printError = true, statusCode = 1)
        }
        if (device == null) echo("Host tools only. Specify --device to check a target.")
    }

    private fun tool(vararg args: String) = shell.runArguments(args.toList()).stdout.trim()

    private fun android() {
        echo(tool("adb", "version").lineSequence().first())
        val ndk = runCatching { AndroidNdk.find() }.getOrNull()
        echo(ndk?.let { "Android NDK $it" } ?: "Android NDK missing. Set ANDROID_NDK_HOME for fault capture.")
        val processor = NativeTraceProcessor().cached()
        echo(if (processor == null) "Trace Processor will need a first-use download." else "Trace Processor cache verified.")
        val serial = device ?: return
        val adb = Adb(serial, shell)
        val state = adb.run("get-state", check = false)
        check(state.exitCode == 0 && state.stdout.trim() == "device") {
            "Device $serial unavailable. Check adb devices and authorize USB debugging."
        }

        fun read(command: String) = adb.shellResult(command, check = false).let { if (it.exitCode == 0) it.stdout.trim() else "" }
        check(read("getprop sys.boot_completed") == "1") { "Wait for $serial to finish booting." }
        val sdk = read("getprop ro.build.version.sdk").toIntOrNull() ?: error("Cannot read Android API level")
        val abi = read("getprop ro.product.cpu.abi")
        val kind = if (read("getprop ro.kernel.qemu") == "1") "emulator" else "device"
        echo("Android $kind $serial · API $sdk · $abi")
        val app = packageName ?: config.android?.packageName
        if (app != null) {
            check(read("pm path ${shellQuote(app)}").startsWith("package:")) { "Cannot find $app on $serial" }
            echo("Installed $app")
        }
        val supported = abi in setOf("armeabi-v7a", "arm64-v8a", "x86_64")
        val perfetto = if (sdk < 29) supported else read("command -v perfetto").isNotBlank()
        echo(
            "Perfetto timeline · " +
                when {
                    sdk < 29 && !supported -> "unsupported tracebox ABI"
                    sdk < 29 -> "uses tracebox"
                    perfetto -> "built in"
                    else -> "missing device binary"
                },
        )
        echo(
            "Perfetto CPU stacks · " +
                when {
                    !perfetto -> "requires Perfetto"
                    sdk < 33 -> "requires Android 13 or newer"
                    else -> "requires a profileable or debuggable app"
                },
        )
        val runners = read("pm list instrumentation").lineSequence().count { it.startsWith("instrumentation:") }
        echo("Macrobenchmark · $runners instrumentation runner(s). Heap dumps also require app permission.")
        echo("ART method tracing · subject to app permissions")
        echo("Simpleperf · " + if (supported) "supported ABI, app permissions apply" else "unsupported ABI")
        val userPage = read("getconf PAGE_SIZE").toLongOrNull()
        val kernel = kernelPageSizes(read("grep '^KernelPageSize:' /proc/self/smaps | sort -u"))
        val uid = read("id -u").ifBlank { "unknown" }
        val kernelPage = kernel.singleOrNull() ?: "unknown"
        echo("Shell UID $uid · page bytes userspace ${userPage ?: "unknown"}, kernel $kernelPage")
        val compiler = ndk?.let { runCatching { AndroidNdk.compiler(it, abi, sdk) }.getOrNull() }
        val blockers =
            buildList {
                if (uid != "0") add("requires root (su and adb root were not attempted)")
                if (sdk < 29 || !perfetto) add("requires built-in Perfetto")
                if (userPage == null || userPage <= 0 || kernel != setOf(userPage)) add("page sizes unverified or different")
                if (compiler == null || !Files.isExecutable(compiler)) add("NDK compiler unavailable")
            }
        val status = blockers.joinToString(", ").ifBlank { "prerequisites found, kernel policy may restrict capture" }
        echo("Startup and I/O faults · $status")
    }

    private fun ios() {
        echo(tool("xcodebuild", "-version").lineSequence().first())
        val templates = tool("xcrun", "xctrace", "list", "templates").lines().map(String::trim)
        val instruments = tool("xcrun", "xctrace", "list", "instruments").lines().map(String::trim)
        for (name in listOf("Time Profiler", "Allocations")) {
            echo("$name · " + if (name in templates) "template available" else "missing template")
        }
        val vm = "Virtual Memory Trace" in instruments
        echo("Startup and I/O faults · " + if (vm) "Virtual Memory Trace available" else "missing Virtual Memory Trace")
        if ("Time Profiler" !in instruments) echo("CPU stacks with VM events require the Time Profiler instrument.")
        val udid = device ?: return
        val xcode = XcodeUtils(udid, shell)
        val state = xcode.simulatorState(tool("xcrun", "simctl", "list", "devices", udid, "--json"))
        if (state != null) {
            check(state == "Booted") { "Simulator $udid is $state. Boot it in Xcode." }
            echo("Booted Simulator $udid · raw VM traces include other Mac processes")
        } else {
            val visible =
                tool("xcrun", "xctrace", "list", "devices")
                    .lineSequence()
                    .dropWhile { it.trim() != "== Devices ==" }
                    .drop(1)
                    .takeWhile { !it.startsWith("==") }
                    .any { it.contains("($udid)", ignoreCase = true) }
            check(visible) { "Device $udid unavailable. Unlock and pair it with Xcode and check Developer Mode." }
            tool("xcrun", "--find", "devicectl")
            echo("Physical device $udid visible to Instruments · strict cold-cache verification unavailable")
        }
        val app = bundle ?: config.ios?.bundleIdentifier
        if (app != null) {
            check(
                xcode.isAppInstalled(app, simulator = state != null),
            ) { "Cannot verify $app on $udid. Check installation and device access." }
            echo("Installed $app")
        }
    }
}
