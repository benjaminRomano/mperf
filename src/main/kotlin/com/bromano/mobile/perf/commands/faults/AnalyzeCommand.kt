package com.bromano.mobile.perf.commands.faults

import com.bromano.mobile.perf.faults.Json
import com.bromano.mobile.perf.faults.analyzeStartup
import com.bromano.mobile.perf.faults.exportSuggestions
import com.bromano.mobile.perf.faults.loadLaunches
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal class AnalyzeCommand : CliktCommand("analyze") {
    override fun help(context: Context) = "Summarize saved launches or compare two builds offline"

    private val captures by argument(help = "Baseline capture.json files, fault directories or repeated launch directories")
        .path(mustExist = true)
        .multiple(required = true)
    private val compare by option("--compare", help = "Candidate capture or group. Repeat to add launches")
        .path(mustExist = true)
        .multiple()
    private val export by option("--export", help = "Write sampled startup rules or linker orders for the candidate or sole build").flag()
    private val singletons by option("--include-singletons", help = "Also export speculative rules seen in only one launch").flag()
    private val allow by option("--allow-incomparable", help = "Show differences in capture settings for exploratory comparisons").flag()
    private val timings by option("--timings", help = "Independent startup times in ms as a JSON array or AndroidX benchmark report")
        .path(mustExist = true, canBeDir = false)
    private val comparisonTimings by option("--compare-timings", help = "Independent candidate startup measurements in milliseconds")
        .path(mustExist = true, canBeDir = false)
    private val cache by option("--cache-state", help = "Select a pre-launch cache group for analysis and export")
        .choice("cold", "warm", "unknown")
    private val output by option("-o", "--out", help = "New directory for the analysis").path(canBeFile = false)

    override fun run() {
        if (singletons && !export) throw UsageError("--include-singletons requires --export")
        if (comparisonTimings != null && compare.isEmpty()) throw UsageError("--compare-timings needs --compare")
        val ids = mutableListOf<String>()
        val result =
            try {
                analyzeStartup(
                    captures.flatMap(::loadLaunches).also { runs -> runs.mapTo(ids) { it.id } },
                    compare.flatMap(::loadLaunches),
                    allow,
                    readTimings(timings),
                    readTimings(comparisonTimings),
                    cache,
                )
            } catch (e: Exception) {
                throw UsageError(e.message ?: "Cannot read startup capture")
            }
        val dir = (output ?: defaultFaultOutput("analysis")).absoluteNormalized()
        if (Files.exists(dir)) throw UsageError("Choose a new directory for the analysis: $dir")
        Files.createDirectories(dir.parent)
        Files.createDirectory(dir)
        val minimum = if (singletons) 1 else 2
        val group = result.candidate ?: result.baseline
        val exports = if (export) exportSuggestions(dir, group, minimum) else emptyMap()
        if (export && !singletons && group.rules.any { it.launches == 1 }) {
            echo("Excluded single-launch rules. Use --include-singletons to inspect them.", err = true)
        }
        if (export && exports.isEmpty()) echo("No rules matched the export criteria", err = true)
        if (exports.isNotEmpty() && result.platform == "android") {
            echo("Check rules against build inputs. Minified builds need their original R8 mapping.", err = true)
        }
        exports.forEach { (image, file) -> echo("$image suggestions in $file") }
        val analysis = result.copy(exports = exports, minimumLaunches = minimum)
        Json.write(dir.resolve("analysis.json"), analysis)
        val summary = dir.resolve("index.html")
        val template = requireNotNull(javaClass.getResource("/startup.html")).readText()
        val data = Json.mapper.writeValueAsString(analysis).replace("<", "\\u003c")
        val local = captures.singleOrNull()?.absoluteNormalized() == dir.parent && compare.isEmpty()
        val links =
            if (local) {
                ids
                    .mapIndexed { index, id -> id to "../run-${(index + 1).toString().padStart(2, '0')}/report.html" }
                    .filter { Files.isRegularFile(dir.resolve(it.second)) }
                    .toMap()
            } else {
                emptyMap()
            }
        Files.writeString(
            summary,
            template.replace("__LINKS__", Json.mapper.writeValueAsString(links).replace("<", "\\u003c")).replace("__DATA__", data),
        )
        echo("Pre-launch cache group ${result.cacheState}. Other groups ${result.alternatives.map { it.cacheState }}")
        echo("${result.target} · ${result.baseline.ids.size} baseline and ${result.candidate?.ids?.size ?: 0} candidate launches")
        for ((key, value) in result.baseline.metrics) {
            val change = result.medianChanges[key]?.let { ", change %+.3f".format(Locale.ROOT, it) }.orEmpty()
            echo("$key median %.3f$change".format(Locale.ROOT, value.median))
        }
        result.warnings.forEach { echo("Warning: $it", err = true) }
        echo("Startup analysis: $summary")
    }
}

internal fun readTimings(path: Path?): List<Double> {
    if (path == null) return emptyList()
    val input = Json.mapper.readTree(path.toFile())
    val values =
        if (input.isArray) {
            input
        } else {
            input
                .path("benchmarks")
                .map { it.at("/metrics/timeToInitialDisplayMs/runs") }
                .filter { it.isArray }
                .singleOrNull()
                ?: throw IllegalArgumentException("Choose one benchmark with timeToInitialDisplayMs or provide a JSON array")
        }
    require(values.isArray && !values.isEmpty) { "Expected a non-empty array of startup measurements in milliseconds" }
    return values.map {
        require(it.isNumber && it.asDouble().isFinite() && it.asDouble() > 0) { "Invalid startup measurement" }
        it.asDouble()
    }
}
