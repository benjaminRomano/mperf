package com.bromano.mobile.perf.utils

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * Set of utility Xcode/iOS operations using xcrun commands
 */
class XcodeUtils(
    private val deviceId: String?,
    private val shell: Shell,
    private val awaitStop: () -> Unit = { readlnOrNull() },
    private val temporaryFile: () -> Path = { Files.createTempFile("mperf-devicectl", ".json") },
    private val awaitSimulatorProcessRegistration: () -> Unit = { Thread.sleep(1_000) },
    private val processStarter: (ProcessBuilder) -> Process = { it.start() },
) {
    var lastRecordedProcessId: Long? = null
        private set

    /**
     * Get list of available devices (both physical devices and simulators)
     */
    fun getAvailableDevices(): List<String> {
        val devices = mutableListOf<String>()

        // Get simulators (only include Booted)
        try {
            val simulatorOutput = shell.runCommand(SIMULATOR_LIST_COMMAND, ignoreErrors = true)
            parseSimulatorDevices(simulatorOutput)
                .filter { it.state == "Booted" && it.isAvailable }
                .forEach { devices.add("Simulator: ${it.name} (${it.udid}) [${it.state}]") }
        } catch (_: Exception) {
            // Simulators not available
        }

        // Get physical devices (iOS 17+)
        try {
            withDeviceControlJson("xcrun devicectl list devices") { root ->
                root
                    .resultArray("devices")
                    .filter { device ->
                        val state = device.objectAt("connectionProperties")?.stringAt("tunnelState")
                        state == null || state.equals("connected", ignoreCase = true)
                    }.forEach { device ->
                        val identifier = device.stringAt("identifier") ?: return@forEach
                        val name = device.objectAt("deviceProperties")?.stringAt("name") ?: identifier
                        devices.add("Device: $name ($identifier)")
                    }
            }
        } catch (_: Exception) {
            // Physical devices not available or older Xcode
        }

        return devices
    }

    /**
     * Check whether a device identifier belongs to an available simulator. CoreDevice identifiers for physical
     * devices are UUIDs too, so identifier shape alone cannot distinguish the two.
     */
    fun isSimulatorIdentifier(deviceId: String): Boolean =
        try {
            parseSimulatorDevices(shell.runCommand(SIMULATOR_LIST_COMMAND, ignoreErrors = true))
                .any { it.udid.equals(deviceId, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }

    private val boundDeviceIsSimulator: Boolean by lazy {
        deviceId?.let(::isSimulatorIdentifier) == true
    }

    /** Check that the exact bundle identifier is installed on the selected target. */
    fun isAppInstalled(bundleIdentifier: String): Boolean = isAppInstalled(bundleIdentifier, boundDeviceIsSimulator)

    internal fun isAppInstalled(
        bundleIdentifier: String,
        simulator: Boolean,
    ): Boolean {
        val target = deviceId ?: return false
        return if (simulator) {
            simulatorAppPath(target, bundleIdentifier) != null
        } else {
            try {
                withDeviceControlJson(
                    "xcrun devicectl device info apps --device ${shellQuote(target)} " +
                        "--bundle-id ${shellQuote(bundleIdentifier)}",
                ) { root -> root.resultArray("apps").any { it.stringAt("bundleIdentifier") == bundleIdentifier } }
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun simulatorAppPath(
        target: String,
        bundleIdentifier: String,
    ): String? =
        shell
            .runCommand(
                "xcrun simctl get_app_container ${shellQuote(target)} ${shellQuote(bundleIdentifier)} app",
                ignoreErrors = true,
            ).trim()
            .takeIf { it.isNotEmpty() }

    /**
     * Launch an app on the device/simulator
     */
    fun launchApp(bundleIdentifier: String): Long? {
        val target = requireNotNull(deviceId) { "A device is required to launch an iOS app" }
        return if (boundDeviceIsSimulator) {
            shell
                .runCommand("xcrun simctl launch ${shellQuote(target)} ${shellQuote(bundleIdentifier)}")
                .substringAfterLast(":", "")
                .trim()
                .toLongOrNull()
        } else {
            shell.runCommand(
                "xcrun devicectl device process launch --device ${shellQuote(target)} ${shellQuote(bundleIdentifier)}",
            )
            null
        }
    }

    /**
     * Check if app is running
     */
    fun isAppRunning(bundleIdentifier: String): Boolean = simulatorProcessId(bundleIdentifier) != null

    private fun simulatorProcessId(bundleIdentifier: String): Long? =
        try {
            if (boundDeviceIsSimulator) {
                val target = requireNotNull(deviceId)
                val output =
                    shell.runCommand(
                        "xcrun simctl spawn ${shellQuote(target)} launchctl list",
                        ignoreErrors = true,
                    )
                val appLabel = Regex("(?:^|:)${Regex.escape(bundleIdentifier)}(?:\\[|$)")
                output.lineSequence().firstNotNullOfOrNull { line ->
                    val columns = line.split('\t', limit = 3)
                    columns
                        .takeIf { it.size == 3 && appLabel.containsMatchIn(it[2]) }
                        ?.get(0)
                        ?.toLongOrNull()
                }
            } else {
                null // Physical device process discovery is not available on older Xcode releases.
            }
        } catch (_: Exception) {
            null
        }

    /**
     * Get available Instruments templates
     */
    fun getInstrumentsTemplates(): List<String> {
        val output = shell.runCommand("xcrun xctrace list templates")
        return output
            .lines()
            .filter { it.trim().isNotEmpty() && !it.startsWith("== ") }
            .map { it.trim() }
    }

    /**
     * Start xctrace recording
     */
    fun record(
        template: String,
        instruments: List<String>,
        bundleIdentifier: String,
        outputPath: String,
        timeLimit: String? = null,
    ) {
        lastRecordedProcessId = null
        // simctl launches Simulator apps reliably. Instruments can then target the exact guest PID on this device.
        val pid =
            if (boundDeviceIsSimulator) {
                simulatorProcessId(bundleIdentifier) ?: run {
                    val launched = requireNotNull(launchApp(bundleIdentifier)) { "simctl did not return a PID for $bundleIdentifier" }
                    awaitSimulatorProcessRegistration()
                    launched
                }
            } else {
                null
            }
        lastRecordedProcessId = pid
        val command =
            buildList {
                addAll(XcTrace.command("record", "--template", template, "--no-prompt", "--output", outputPath))
                deviceId?.let { addAll(listOf("--device", it)) }
                instruments.forEach { addAll(listOf("--instrument", it)) }
                timeLimit?.let { addAll(listOf("--time-limit", it)) }
                if (pid != null) {
                    addAll(listOf("--attach", pid.toString()))
                } else {
                    addAll(listOf("--launch", "--", bundleIdentifier))
                }
            }
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT)
        // On a fresh launch, simctl can see the app before Instruments can attach to its PID.
        withRetry(
            maxAttempts = 2,
            shouldRetry = { error ->
                error is XcTrace.RecordingFailure &&
                    error.exitCode == PROCESS_NOT_FOUND &&
                    pid != null &&
                    timeLimit != null &&
                    Files.notExists(Path.of(outputPath)) &&
                    simulatorProcessId(bundleIdentifier) == pid
            },
        ) {
            val process = processStarter(builder)
            try {
                if (timeLimit == null) {
                    println("Press Enter to stop recording and save the trace.")
                    awaitStop()
                    if (process.isAlive) shell.runArguments(listOf("/bin/kill", "-INT", process.pid().toString()), check = false)
                }
                XcTrace.awaitCompletion(process, timeLimit) {
                    "$template for $bundleIdentifier on $deviceId. Check $outputPath for a partial trace."
                }
            } finally {
                XcTrace.terminate(process)
            }
        }
    }

    private fun <T> withDeviceControlJson(
        command: String,
        block: (JsonObject) -> T,
    ): T {
        val output = temporaryFile()
        return try {
            shell.runCommand("$command --json-output ${shellQuote(output.toString())} --quiet", ignoreErrors = true)
            require(Files.isRegularFile(output)) { "devicectl did not create JSON output" }
            block(JsonParser.parseString(Files.readString(output)).asJsonObject)
        } finally {
            Files.deleteIfExists(output)
        }
    }

    private fun JsonObject.resultArray(name: String): List<JsonObject> =
        objectAt("result")
            ?.getAsJsonArray(name)
            ?.mapNotNull { it.takeIf { element -> element.isJsonObject }?.asJsonObject }
            .orEmpty()

    private fun JsonObject.objectAt(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.stringAt(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

    internal fun simulatorState(json: String): String? =
        parseSimulatorDevices(json).firstOrNull { it.isAvailable && it.udid.equals(deviceId, true) }?.state

    private fun parseSimulatorDevices(json: String): List<SimulatorDevice> {
        if (json.isBlank()) return emptyList()
        val devices = JsonParser.parseString(json).asJsonObject.objectAt("devices") ?: return emptyList()
        return devices.entrySet().flatMap { (_, runtimeDevices) ->
            runtimeDevices.asJsonArray.mapNotNull { element ->
                val device = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                SimulatorDevice(
                    name = device.stringAt("name") ?: return@mapNotNull null,
                    udid = device.stringAt("udid") ?: return@mapNotNull null,
                    state = device.stringAt("state") ?: return@mapNotNull null,
                    isAvailable = device.get("isAvailable")?.asBoolean ?: true,
                )
            }
        }
    }

    private data class SimulatorDevice(
        val name: String,
        val udid: String,
        val state: String,
        val isAvailable: Boolean,
    )

    private companion object {
        const val PROCESS_NOT_FOUND = 21
        const val SIMULATOR_LIST_COMMAND = "xcrun simctl list devices available --json"
    }
}
