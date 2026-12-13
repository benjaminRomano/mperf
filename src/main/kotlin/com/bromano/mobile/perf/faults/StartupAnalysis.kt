package com.bromano.mobile.perf.faults

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

internal data class Distribution(
    val count: Int,
    val median: Double,
    val min: Double,
    val max: Double,
)

internal fun distribution(values: List<Double>): Distribution {
    val sorted = values.sorted()
    val middle = sorted.size / 2
    val median = (sorted[(sorted.size - 1) / 2] + sorted[middle]) / 2
    return Distribution(sorted.size, median, sorted.first(), sorted.last())
}

internal data class PageFrequency(
    val file: String,
    val page: Long,
    val launches: Int,
    val firstMs: Double,
    val names: List<String>,
    val evidence: PageEvidence,
    val pageIns: Int,
    val mainPageIns: Int?,
    val mainVmMs: Double?,
)

internal data class PackingEstimate(
    val sampledPages: Int,
    val sampledBytes: Long,
    val minimumPages: Long,
)

private fun estimatePacking(
    pages: List<PageFrequency>,
    pageSize: Long,
): Map<String, PackingEstimate> =
    pages
        .filter { (it.evidence.sampledBytes ?: 0) > 0 }
        .groupBy { it.file }
        .mapValues { (_, measured) ->
            val bytes = measured.sumOf { requireNotNull(it.evidence.sampledBytes) }
            PackingEstimate(measured.size, bytes, (bytes - 1) / pageSize + 1)
        }

internal data class CodeJump(
    val file: String,
    val from: Long,
    val to: Long,
    val launches: Int,
    val intervalMs: Double,
    val distanceBytes: Long,
)

internal data class StartupGroup(
    val ids: List<String>,
    val binaries: Map<String, String>,
    val metrics: Map<String, Distribution>,
    val pages: List<PageFrequency>,
    val jumps: List<CodeJump>,
    val platform: String,
    val methods: List<MethodPhase>,
    val packing: Map<String, PackingEstimate>,
    val rules: List<RuleEvidence> = startupRules(platform, pages),
)

internal data class StartupAnalysis(
    val platform: String,
    val target: String,
    val pageSize: Long,
    val baseline: StartupGroup,
    val candidate: StartupGroup?,
    val medianChanges: Map<String, Double>,
    val warnings: List<String>,
    val exports: Map<String, String> = emptyMap(),
    val minimumLaunches: Int = 2,
    val cacheState: String,
    val alternatives: List<StartupAnalysis> = emptyList(),
)

private fun StartupCapture.jumps(): List<CodeJump> =
    pages.filter { it.code }.groupBy { it.file }.flatMap { (file, entries) ->
        val sorted = entries.sortedBy { it.firstMs }
        val groups = mutableMapOf<Long, Long>()
        for (index in entries.map { it.index }.sorted()) groups[index] = groups[index - 1] ?: index
        sorted.zipWithNext().mapNotNull { (a, b) ->
            if (groups[a.index] == groups[b.index]) return@mapNotNull null
            val distance = Math.multiplyExact(abs(b.index - a.index), pageSize)
            CodeJump(file, a.index, b.index, 1, b.firstMs - a.firstMs, distance)
        }
    }

private fun verifyBuild(runs: List<StartupCapture>): Map<String, String> {
    val binaries = mutableMapOf<String, String>()
    for (run in runs) {
        for ((file, hash) in run.binaries) {
            require((binaries.putIfAbsent(file, hash) ?: hash) == hash) { "Mixed builds for $file. Use --compare to separate them." }
        }
    }
    return binaries
}

private fun summarize(
    runs: List<StartupCapture>,
    timings: List<Double>,
): StartupGroup {
    val binaries = verifyBuild(runs)
    val evidence = StartupEvidence(runs)
    val pages =
        runs
            .flatMap { it.pages }
            .groupBy { it.file to it.index }
            .map { (key, hits) ->
                val known = hits.all { it.mainReads != null }
                val mainReads = hits.filter { (it.mainReads ?: 0) > 0 }
                val durations = mainReads.mapNotNull { it.mainReadMs }
                PageFrequency(
                    key.first,
                    key.second,
                    hits.size,
                    distribution(hits.map { it.firstMs }).median,
                    hits.flatMap { it.names }.distinct(),
                    evidence.page(key),
                    hits.sumOf { it.reads },
                    if (known) hits.sumOf { requireNotNull(it.mainReads) } else null,
                    if (known && durations.isNotEmpty() && durations.size == mainReads.size) durations.sum() else null,
                )
            }.sortedWith(
                compareByDescending<PageFrequency> { (it.mainPageIns ?: 0) > 0 }
                    .thenByDescending { it.launches }
                    .thenBy { it.firstMs },
            )
    val jumps = runs.map { it.jumps() }
    val transitions =
        jumps
            .flatten()
            .groupBy { Triple(it.file, it.from, it.to) }
            .values
            .map { hits ->
                hits.first().copy(launches = hits.size, intervalMs = distribution(hits.map { it.intervalMs }).median)
            }.sortedWith(compareByDescending<CodeJump> { it.launches }.thenBy { it.intervalMs }.thenByDescending { it.distanceBytes })
    val metrics =
        runs
            .flatMap { it.metrics.entries }
            .groupBy({ it.key }, { it.value })
            .mapValues { distribution(it.value) }
            .toMutableMap()
    metrics["codeJumps"] = distribution(jumps.map { it.size.toDouble() })
    metrics["jumpBytes"] = distribution(jumps.map { it.sumOf { jump -> jump.distanceBytes.toDouble() } })
    if (timings.isNotEmpty()) metrics["timingMs"] = distribution(timings)
    return StartupGroup(
        runs.map { it.id },
        binaries,
        metrics,
        pages,
        transitions,
        runs.first().platform,
        evidence.methodPhases(runs),
        estimatePacking(pages, runs.first().pageSize),
    )
}

private fun cacheState(run: StartupCapture): String =
    when (run.metrics["residentPages"]) {
        null -> "unknown"
        0.0 -> "cold"
        else -> "warm"
    }

internal fun analyzeStartup(
    baseline: List<StartupCapture>,
    candidate: List<StartupCapture> = emptyList(),
    allowIncomparable: Boolean = false,
    timings: List<Double> = emptyList(),
    comparisonTimings: List<Double> = emptyList(),
    requestedCache: String? = null,
): StartupAnalysis {
    val first = baseline.first()
    val all = baseline + candidate
    require(all.map { it.id }.distinct().size == all.size) { "Duplicate recording. Supply independent launches." }
    require(all.all { it.platform == first.platform && it.target == first.target && it.pageSize == first.pageSize }) {
        "Use the same platform, app and kernel page size"
    }
    verifyBuild(baseline)
    verifyBuild(candidate)
    val left = baseline.groupBy(::cacheState)
    val right = candidate.groupBy(::cacheState)
    val states =
        listOf("cold", "warm", "unknown").filter {
            it in left && (right.isEmpty() || it in right) && (requestedCache == null || requestedCache == it)
        }
    require(states.isNotEmpty()) { "No matching pre-launch cache state. Baseline ${left.keys}, candidate ${right.keys}." }
    val mixed = (left.keys + right.keys).size > 1
    require(!mixed || requestedCache != null || (timings.isEmpty() && comparisonTimings.isEmpty())) {
        "Specify --cache-state for the independent timings when launches have different cache states"
    }
    val reports =
        states.map { state ->
            val before = left.getValue(state)
            val after = right[state].orEmpty()
            val selected = before + after
            val report = compareGroup(before, after, allowIncomparable, timings, comparisonTimings, state)
            if (mixed) {
                val message = "Using ${selected.size} of ${all.size} launches. Other cache states are excluded from these results."
                report.copy(warnings = listOf(message) + report.warnings)
            } else {
                report
            }
        }
    return reports.first().copy(alternatives = reports.drop(1))
}

private fun compareGroup(
    baseline: List<StartupCapture>,
    candidate: List<StartupCapture>,
    allowIncomparable: Boolean,
    timings: List<Double>,
    comparisonTimings: List<Double>,
    state: String,
): StartupAnalysis {
    val first = baseline.first()
    val all = baseline + candidate
    val conflicts = all.flatMap { it.settings.keys }.distinct().filter { key -> all.any { it.settings[key] != first.settings[key] } }
    require(conflicts.isEmpty() || allowIncomparable) {
        "Different capture settings: ${conflicts.joinToString()}. Use --allow-incomparable for exploration."
    }
    val warnings =
        buildList {
            if (conflicts.isNotEmpty()) add("Exploratory only. Different settings include ${conflicts.joinToString()}.")
            if (all.any { it.binaries.isEmpty() }) add("Missing binary identity. Verify that repeated runs use the same build.")
            if (all.any { it.settings["target_kind"] == "simulator" }) add("Simulator storage activity reflects the Mac host.")
            val warm = all.count { (it.metrics["residentPages"] ?: 0.0) > 0 }
            if (warm > 0) add("Partially warm cache in $warm of ${all.size} launches. Check pre-launch residency before comparing builds.")
            if (all.any { (it.metrics["cpuLostRecords"] ?: 0.0) > 0 || (it.metrics["cpuSkippedSamples"] ?: 0.0) > 0 }) {
                add("Perfetto lost or skipped CPU samples on the device. Startup stacks may be incomplete.")
            }
            if (all.any { it.settings["procedure"] == "none" }) add("Cache state was uncontrolled.")
            if (all.any { it.settings["cpu_sampling"] == "true" && it.samples.isEmpty() }) {
                add("Some launches have no named CPU stacks. Their faults contribute no profile suggestions.")
            }
            if (all.any { it.pages.isEmpty() }) add("Some launches have no attributed app pages. Check matching binaries.")
            if (baseline.size == 1 || candidate.size == 1) add("One launch cannot establish repeatability.")
        }
    val before = summarize(baseline, timings)
    val after = candidate.takeIf { it.isNotEmpty() }?.let { summarize(it, comparisonTimings) }
    val changes =
        after
            ?.metrics
            .orEmpty()
            .mapNotNull { (name, metric) ->
                before.metrics[name]?.let { name to (metric.median - it.median) }
            }.toMap()
    return StartupAnalysis(first.platform, first.target, first.pageSize, before, after, changes, warnings, cacheState = state)
}

internal fun loadLaunches(path: Path): List<StartupCapture> {
    if (Files.isRegularFile(path)) return listOf(StartupCapture.read(path))
    val manifest = path.resolve(StartupCapture.FILE)
    if (Files.isRegularFile(manifest)) return listOf(StartupCapture.read(manifest))
    val metadata = path.resolve("capture_metadata.json")
    if (Files.isRegularFile(metadata)) {
        val run =
            if (Json.readMap(metadata).containsKey("package")) {
                AndroidFaultReport(path).reportRun(path, "Capture")
            } else {
                IosFaultReport(path).reportRun(path)
            }
        return listOf(startupCapture(path, run))
    }
    val folders =
        Files.list(path).use { files ->
            files.filter { Files.isDirectory(it) && it.fileName.toString().startsWith("run-") }.sorted().toList()
        }
    require(folders.isNotEmpty()) { "No startup manifests or run-* directories in $path" }
    return folders.map { StartupCapture.read(it.resolve(StartupCapture.FILE)) }
}
