package com.bromano.mobile.perf.faults

import java.nio.file.Files
import java.nio.file.Path

internal data class SampleHit(
    val launch: Int,
    val count: Int,
    val firstMs: Double,
    val phase: String? = null,
)

internal data class SymbolEvidence(
    val name: String,
    val launches: Int,
    val samples: Long,
    val firstMs: Double,
    val rule: String?,
    val hits: List<SampleHit>,
)

internal data class PageEvidence(
    val sampled: List<SymbolEvidence>,
    val sampledBytes: Long?,
)

private data class FrameKey(
    val image: String?,
    val name: String,
)

private fun CodeRange.key(
    platform: String,
    file: String,
): FrameKey? {
    if (platform == "ios") return FrameKey(file, name.removePrefix("_"))
    if (profile != null) {
        val owner = profile.substringBefore(";->").removePrefix("L").replace('/', '.')
        val method = profile.substringAfter(";->").substringBefore('(')
        return FrameKey(null, "$owner.$method")
    }
    val library = name.substringBefore(": ", file).substringAfterLast('/')
    if (!library.endsWith(".so")) return null
    return FrameKey(library, name.substringAfter(": "))
}

private fun coveredBytes(
    page: StartupPage,
    size: Long,
    matches: List<CodeRange>,
): Long? {
    if (page.ranges.none { it.end != null } || matches.any { it.end == null }) return null
    val start = Math.multiplyExact(page.index, size)
    val end = Math.addExact(start, size)
    var cursor = start
    var total = 0L
    for (range in matches.sortedBy { it.start }) {
        val next = minOf(end, requireNotNull(range.end))
        total += (next - maxOf(cursor, range.start)).coerceAtLeast(0)
        cursor = maxOf(cursor, next)
    }
    return total
}

/** Match within a recording, then aggregate. Never borrow a stack from another launch. */
internal class StartupEvidence(
    runs: List<StartupCapture>,
) {
    private val platform = runs.first().platform
    private val size = runs.first().pageSize
    private val samples =
        runs.map { run ->
            run.samples.associateBy { FrameKey(if (platform == "ios") it.file else it.file?.substringAfterLast('/'), it.name) }
        }
    private val identities = mutableMapOf<FrameKey, String>()
    private val ambiguous = mutableSetOf<FrameKey>()
    private val pages = runs.map { run -> run.pages.associateBy { it.file to it.index } }

    init {
        for (run in runs) {
            for (page in run.pages) {
                for (range in page.ranges) {
                    val key = range.key(platform, page.file) ?: continue
                    val identity = range.profile ?: "${page.file}@${range.start}"
                    val previous = identities.putIfAbsent(key, identity)
                    if (previous != null && previous != identity) ambiguous.add(key)
                }
            }
        }
    }

    fun methodPhases(runs: List<StartupCapture>): List<MethodPhase> {
        val frames = mutableMapOf<Pair<String, FrameKey>, MutableList<SampleHit>>()
        runs.forEachIndexed { index, run ->
            fun record(
                sample: CpuSample,
                phase: String,
            ) {
                val key = FrameKey(if (platform == "ios") sample.file else sample.file?.substringAfterLast('/'), sample.name)
                if (key in ambiguous) return
                if (platform == "android" && key !in identities && !sample.name.startsWith(run.target + ".")) return
                frames.getOrPut(phase to key) { mutableListOf() }.add(SampleHit(index + 1, sample.count, sample.firstMs))
            }
            run.samples.forEach { record(it, it.phase ?: "Startup · no phase marker") }
            run.postLaunchWorkers.forEach { record(it, "Worker after startup window") }
        }
        return frames
            .map { (key, hits) -> MethodPhase(key.first, key.second.name, key.second.image, hits) }
            .sortedBy { it.firstMs }
    }

    fun page(key: Pair<String, Long>): PageEvidence {
        val hits = mutableMapOf<CodeRange, MutableList<SampleHit>>()
        val matches = mutableSetOf<CodeRange>()
        var measured: StartupPage? = null
        for (i in pages.indices) {
            val page = pages[i][key] ?: continue
            if (samples[i].isEmpty()) continue
            measured = page
            val seen = mutableSetOf<FrameKey>()
            for (range in page.ranges) {
                val frame = range.key(platform, page.file) ?: continue
                if (frame in ambiguous) continue
                val sample = samples[i][frame] ?: continue
                matches.add(range)
                if (seen.add(frame)) {
                    hits.getOrPut(range) { mutableListOf() }.add(SampleHit(i + 1, sample.count, sample.firstMs, sample.phase))
                }
            }
        }
        val symbols =
            hits
                .map { (range, frames) ->
                    val rule =
                        if (platform == "ios") {
                            range.name
                        } else {
                            (range.sourceProfile ?: range.profile)?.takeIf { it.isNotEmpty() }?.let { "S$it" }
                        }
                    SymbolEvidence(
                        range.name,
                        frames.size,
                        frames.sumOf { it.count.toLong() },
                        distribution(frames.map { it.firstMs }).median,
                        rule,
                        frames,
                    )
                }.sortedBy { it.firstMs }
        return PageEvidence(symbols, measured?.let { coveredBytes(it, size, matches.toList()) })
    }
}

private val artRule = Regex("""SL[^\s;*?]+;->[^\s(*?]+\([^\s*?)]*\)[^\s*?]+""")

internal data class MethodPhase(
    val phase: String,
    val name: String,
    val image: String?,
    val hits: List<SampleHit>,
) {
    val firstMs = distribution(hits.map { it.firstMs }).median
}

internal data class RuleEvidence(
    val image: String,
    val rule: String,
    val locations: Map<String, List<Long>>,
    val hits: List<SampleHit>,
) {
    val launches = hits.size
    val firstMs = distribution(hits.map { it.firstMs }).median
    val samples = hits.sumOf { it.count.toLong() }
}

/** A method spanning two pages contributes its stack count only once per launch. */
internal fun startupRules(
    platform: String,
    pages: List<PageFrequency>,
): List<RuleEvidence> =
    pages
        .flatMap { page ->
            page.evidence.sampled.mapNotNull { symbol ->
                val rule = symbol.rule ?: return@mapNotNull null
                val image = if (platform == "ios") page.file else "Android"
                val valid =
                    if (platform == "android") {
                        artRule.matches(rule)
                    } else {
                        rule.isNotBlank() && !rule.startsWith("#") && rule.none { it.isISOControl() }
                    }
                if (valid) Triple(image to rule, page, symbol.hits) else null
            }
        }.groupBy { it.first }
        .map { (key, matches) ->
            val locations = matches.map { it.second }.groupBy({ it.file }, { it.page })
            val hits = matches.flatMap { it.third }.distinctBy { it.launch }.sortedBy { it.launch }
            RuleEvidence(key.first, key.second, locations, hits)
        }.sortedWith(compareByDescending<RuleEvidence> { it.launches }.thenBy { it.firstMs }.thenBy { it.rule })

internal fun exportSuggestions(
    directory: Path,
    group: StartupGroup,
    minimumLaunches: Int = 2,
): Map<String, String> {
    val exports = mutableMapOf<String, String>()
    val files =
        group.rules
            .filter { it.launches >= minimumLaunches }
            .groupBy { it.image }
            .toSortedMap()
    for ((image, rules) in files) {
        val name = if (group.platform == "android") "startup-prof.txt" else "order-${exports.size + 1}.txt"
        Files.write(directory.resolve(name), rules.map { it.rule })
        exports[image] = name
    }
    return exports
}
