package com.bromano.mobile.perf.profilers.simpleperf

import com.bromano.mobile.perf.SimpleperfOptions
import com.bromano.mobile.perf.profilers.Profiler
import com.bromano.mobile.perf.tools.SimpleperfTools
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.Logger
import com.bromano.mobile.perf.utils.Shell
import com.bromano.mobile.perf.utils.shellQuote
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * Collects a simpleperf profile on-device and converts it to a Gecko profile on the host.
 */
class SimpleperfProfiler(
    private val shell: Shell,
    private val adb: Adb,
    private val options: SimpleperfOptions,
    private val startupTimeoutMs: Long = TimeUnit.SECONDS.toMillis(10),
    private val shutdownTimeoutMs: Long = TimeUnit.SECONDS.toMillis(60),
    private val awaitStop: () -> Unit = { readlnOrNull() },
) : Profiler {
    override fun execute(
        packageName: String,
        output: Path,
    ) {
        var simpleperfBinary = "simpleperf"
        var bufferSize = ""

        // The default user buffer size for simpleperf can lead to corrupted stacktraces.
        // https://android.googlesource.com/platform/system/extras/+/ee0f808682635b1b5885585559f62a139b07ecfc
        // Unfortunately, `--user-buffer-size` can only be modified on a rooted device.
        if (adb.isRootable()) {
            // TODO: Can we use sideloaded binaries on non-rooted devices as well?
            SimpleperfTools(shell).sideload(adb)
            bufferSize = "--user-buffer-size 1G"
            simpleperfBinary = SimpleperfTools.DEVICE_PATH
        }

        val data = "/data/local/tmp/mperf-${UUID.randomUUID()}.data"
        val args = "$simpleperfBinary record --app ${shellQuote(packageName)} -o $data $bufferSize ${options.simpleperfArgs}"
        // exec preserves the shell PID. Checking argv again before signalling avoids stopping
        // an unrelated profiler, even if the recording exited and its PID was reused.
        val start = adb.getShellEscapedCommand("echo \$\$ > $data.pid && exec $args", withRoot = true)
        val process = shell.startProcess("adb ${adb.deviceOpts} $start")
        try {
            val pid = waitForStart(process, data)
            try {
                Logger.info("Press Enter to end tracing...")
                awaitStop()
            } finally {
                val stop = "if [ -d /proc/$pid ]; then tr '\\000' '\\n' < /proc/$pid/cmdline | grep -Fxq '$data' && kill -INT $pid; fi"
                adb.runCommand(adb.getShellEscapedCommand(stop, withRoot = true))
                check(process.waitFor(shutdownTimeoutMs, TimeUnit.MILLISECONDS)) { "Timed out finalizing simpleperf" }
                check(process.exitValue() == 0) { "simpleperf exited with code ${process.exitValue()}" }
            }
            adb.pullCapture(data, output) { raw ->
                convertToGecko(raw)
            }
        } finally {
            if (process.isAlive) process.destroy()
            adb.shell("rm -f $data $data.pid", withRoot = true, ignoreErrors = true)
        }
    }

    private fun waitForStart(
        process: Process,
        data: String,
    ): Int {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
        while (process.isAlive && System.nanoTime() < deadline) {
            val pid = adb.shell("cat $data.pid", withRoot = true, ignoreErrors = true).trim().toIntOrNull()
            if (pid != null && pid > 1) return pid
            Thread.sleep(100)
        }
        error("simpleperf did not start. Check the adb output for errors.")
    }

    /**
     * Convert perf data to Gecko format used by Firefox Profiler.
     */
    private fun convertToGecko(input: Path) {
        val geckoConverter = SimpleperfTools(shell).scripts().resolve("gecko_profile_generator.py")

        val symFsOption = options.symfs?.let { "--symfs ${shellQuote(it.toString())}" } ?: ""
        val mappingOption = options.mapping?.let { "--proguard-mapping-file ${shellQuote(it.toString())}" } ?: ""
        val showArtFrames = if (options.showArtFrames) "--show-art-frames" else ""

        // Ensure regexes are escaped
        val removeMethodArgs =
            if (options.removeMethods.isNotEmpty()) {
                "--remove-method ${options.removeMethods.joinToString(" ") { shellQuote(it) }}"
            } else {
                ""
            }

        val uncompressedProfile = Files.createTempFile("mperf-simpleperf", ".json")
        val command =
            "python3 ${shellQuote(geckoConverter.toString())} -i ${shellQuote(input.toString())} " +
                "$symFsOption $mappingOption $showArtFrames $removeMethodArgs > ${shellQuote(uncompressedProfile.toString())}"
        Logger.debug("Converting perf data to gecko (command: $command)")

        try {
            shell.runCommand(command)
            Files.newInputStream(uncompressedProfile).use { inputStream ->
                Files.newOutputStream(input).use { outputStream ->
                    GZIPOutputStream(outputStream).use(inputStream::copyTo)
                }
            }
        } finally {
            Files.deleteIfExists(uncompressedProfile)
        }
    }
}
