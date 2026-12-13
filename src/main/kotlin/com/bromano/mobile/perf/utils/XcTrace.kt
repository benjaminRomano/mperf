package com.bromano.mobile.perf.utils

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object XcTrace {
    private val baseCommand by lazy {
        // A translated JVM on Apple Silicon must still use native Instruments.
        val translated =
            System.getProperty("os.name").startsWith("Mac") &&
                System.getProperty("os.arch") == "x86_64" &&
                Processes.run(listOf("/usr/sbin/sysctl", "-n", "hw.optional.arm64"), check = false).stdout.trim() == "1"
        if (translated) listOf("/usr/bin/arch", "-arm64", "xcrun", "xctrace") else listOf("xcrun", "xctrace")
    }

    fun command(vararg arguments: String): List<String> = baseCommand + arguments

    private const val SIGSEGV_EXIT_CODE = 139
    private val runExport: (List<String>) -> Unit = { Processes.run(it) }

    fun export(
        input: Path,
        output: Path,
        xpath: String? = null,
        execute: (List<String>) -> Unit = runExport,
    ) {
        require(Files.notExists(output)) { "Export already exists: $output" }
        val selector = if (xpath == null) listOf("--toc") else listOf("--xpath", xpath)
        val args = command("export", "--input", input.toString()) + selector + listOf("--output", output.toString())
        var retry = false
        withRetry(
            delayMillis = 500,
            shouldRetry = { (it as? CommandFailure)?.result?.exitCode == SIGSEGV_EXIT_CODE },
        ) {
            if (retry) Files.deleteIfExists(output)
            retry = true
            execute(args)
        }
        require(Files.isRegularFile(output)) { "xctrace did not create XML output at $output" }
    }

    fun <T> withExport(
        input: Path,
        xpath: String? = null,
        execute: (List<String>) -> Unit = runExport,
        read: (Path) -> T,
    ): T {
        val directory = Files.createTempDirectory("mperf-xctrace-")
        val output = directory.resolve("export.xml")
        try {
            export(input, output, xpath, execute)
            return read(output)
        } finally {
            Files.deleteIfExists(output)
            Files.delete(directory)
        }
    }

    private val duration = Regex("""(\d+)(ms|s|m|h)""")
    private val finalizationMillis = TimeUnit.MINUTES.toMillis(5)

    // Even short recordings may spend minutes saving and symbolicating on hosted Macs.
    private fun timeoutMillis(timeLimit: String?): Long {
        val match = duration.matchEntire(timeLimit.orEmpty().trim()) ?: return finalizationMillis
        val amount = match.groupValues[1].toLongOrNull() ?: return Long.MAX_VALUE
        val unit =
            when (match.groupValues[2]) {
                "ms" -> TimeUnit.MILLISECONDS
                "s" -> TimeUnit.SECONDS
                "m" -> TimeUnit.MINUTES
                "h" -> TimeUnit.HOURS
                else -> error("Unsupported xctrace duration unit")
            }
        return unit.toMillis(amount).coerceAtMost(Long.MAX_VALUE - finalizationMillis) + finalizationMillis
    }

    class RecordingFailure(
        val exitCode: Int,
        detail: String,
    ) : IllegalStateException("xctrace failed ($exitCode): $detail")

    fun awaitCompletion(
        recorder: Process,
        timeLimit: String?,
        diagnostics: () -> String,
    ) {
        val timeout = timeoutMillis(timeLimit)
        check(recorder.waitFor(timeout, TimeUnit.MILLISECONDS)) {
            "xctrace timed out after ${timeout / 1000}s waiting for the recording to finish: ${diagnostics()}"
        }
        val exit = recorder.exitValue()
        if (exit != 0) throw RecordingFailure(exit, diagnostics())
    }

    fun terminate(recorder: Process) {
        if (!recorder.isAlive) return
        recorder.destroy()
        if (!recorder.waitFor(5, TimeUnit.SECONDS)) {
            recorder.destroyForcibly()
            check(recorder.waitFor(5, TimeUnit.SECONDS)) { "xctrace could not be terminated after the collection timeout" }
        }
    }
}
