package com.bromano.mobile.perf.profilers.instruments

import com.bromano.mobile.perf.profilers.Profiler
import com.bromano.mobile.perf.utils.XcodeUtils
import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * Simple data class for Instruments profiler options
 */
data class InstrumentsProfilerOptions(
    val template: String = "Time Profiler",
    val instruments: List<String> = emptyList(),
    val timeLimit: String? = null,
)

/**
 * iOS Instruments profiler using xctrace
 */
class InstrumentsProfiler(
    private val xcodeUtils: XcodeUtils,
    private val options: InstrumentsProfilerOptions,
) : Profiler {
    override val targetProcessId: Long?
        get() = xcodeUtils.lastRecordedProcessId

    override fun execute(
        packageName: String,
        output: Path,
    ) {
        output.parent?.toFile()?.mkdirs()
        if (output.exists()) {
            throw PrintMessage("Output already exists: $output. Choose a new trace path.", printError = true, statusCode = 1)
        }

        xcodeUtils.record(
            template = options.template,
            instruments = options.instruments,
            bundleIdentifier = packageName,
            outputPath = output.toString(),
            timeLimit = options.timeLimit,
        )
        if (!output.exists()) {
            throw PrintMessage("Trace file was not created at $output", printError = true, statusCode = 1)
        }

        println("Recording complete: $output")
    }
}
