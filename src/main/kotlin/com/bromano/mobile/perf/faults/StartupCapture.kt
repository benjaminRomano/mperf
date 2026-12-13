package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.utils.sha256
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal data class CodeRange(
    val name: String,
    val start: Long,
    val end: Long? = null,
    val profile: String? = null,
    val sourceProfile: String? = null,
)

internal data class CpuSample(
    val name: String,
    val count: Int,
    val firstMs: Double,
    val file: String? = null,
    val phase: String? = null,
) {
    init {
        require(name.isNotBlank() && count > 0 && firstMs.isFinite() && firstMs >= 0)
    }
}

internal data class StartupPage(
    val file: String,
    val index: Long,
    val firstMs: Double,
    val reads: Int,
    val code: Boolean,
    val names: List<String>,
    val ranges: List<CodeRange>,
    val mainReads: Int? = null,
    val mainReadMs: Double? = null,
)

/** A compact, portable snapshot of the application pages, independent of raw trace formats. */
internal data class StartupCapture(
    val version: Int,
    val platform: String,
    val target: String,
    val id: String,
    val pageSize: Long,
    val settings: Map<String, String>,
    val binaries: Map<String, String>,
    val artifacts: List<String>,
    val metrics: Map<String, Double>,
    val pages: List<StartupPage>,
    val samples: List<CpuSample> = emptyList(),
    val postLaunchWorkers: List<CpuSample> = emptyList(),
) {
    init {
        require(version == 1 && platform in setOf("android", "ios")) { "Unsupported startup capture" }
        require(target.isNotBlank() && id.isNotBlank() && pageSize > 0 && pageSize and (pageSize - 1) == 0L)
        require(pages.distinctBy { it.file to it.index }.size == pages.size) { "Duplicate page identity" }
        require(pages.all { it.index >= 0 && it.firstMs.isFinite() && it.firstMs >= 0 && it.reads >= 0 })
        require(pages.all { it.mainReads == null || it.mainReads in 0..it.reads })
        require(pages.all { it.mainReadMs == null || it.mainReadMs.isFinite() && it.mainReadMs >= 0 })
        require(metrics.values.all { it.isFinite() && it >= 0 })
    }

    fun save(directory: Path) {
        val temp = Files.createTempFile(directory, ".capture-", ".tmp")
        try {
            Json.mapper.writeValue(temp.toFile(), this)
            Files.move(temp, directory.resolve(FILE), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val FILE = "capture.json"

        fun read(file: Path): StartupCapture = Json.mapper.readValue(file.toFile())
    }
}

private fun Map<*, *>.rows(key: String) = (get(key) as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()

private fun Map<*, *>.strings(key: String) = (get(key) as? List<*>).orEmpty().filterIsInstance<String>()

private fun Map<*, *>.number(key: String) = get(key)?.toString()?.toDoubleOrNull()

private fun Map<*, *>.firstSamplePhase(ms: Double): String? {
    val startup = this["startup"] as? Map<*, *>
    if (startup == null) {
        return rows("phases")
            .singleOrNull {
                val start = it.number("startMs") ?: return@singleOrNull false
                val end = it.number("endMs") ?: return@singleOrNull false
                ms >= start && ms < end
            }?.get("name") as? String
    }
    val start = startup.number("ts") ?: return null
    val firstFrame = startup.number("first_frame_ts_end") ?: return null
    val activity = startup.number("activity_start_ts")
    val ts = start + ms * 1e6
    return when {
        activity != null && ts < activity -> "Application initialization"
        ts < firstFrame -> if (activity == null) "Before first frame" else "First frame"
        startup["end_marker"] == "reportFullyDrawn" -> "First frame to fully drawn"
        else -> null
    }
}

internal fun startupCapture(
    directory: Path,
    run: Map<String, Any?>,
): StartupCapture {
    val meta = run["provenance"] as Map<*, *>
    val android = meta["package"] != null
    val app = (meta["package"] ?: meta["bundle_id"] ?: meta["app_binary_name"] ?: "unknown").toString()
    val size = (run.getValue("pageSize") as Number).toLong()
    val sources = run["sources"] as Map<*, *>
    val startup = meta["startup"] as? Map<*, *>
    val io = (run["io"] as? Map<*, *>).orEmpty()
    val events = run.rows("events")
    val pages =
        events
            .filter { e ->
                val source = sources[e["source"]] as? Map<*, *>
                val op = (e["detail"] as? Map<*, *>)?.get("VM operation")
                val fileAccess = if (android) e["fileBacked"] == true else op == "File Backed Page In" || op == "Page Cache Hit"
                source?.get("app") == true && e["page"] != null && fileAccess
            }.groupBy { it["source"] to it["page"] }
            .map { (key, hits) ->
                val file = (sources[key.first] as Map<*, *>).get("label").toString()
                val ranges =
                    hits.flatMap { it.rows("pageRanges") }.distinct().map {
                        Json.mapper.convertValue(it, CodeRange::class.java)
                    }
                val names = hits.flatMap { it.strings("pageCode") + it.strings("code") }.distinct()
                val reads = hits.filter { it["major"] == true }
                val mainReads = reads.filter { it["mainThread"] == true }
                val durations = mainReads.mapNotNull { (it["detail"] as? Map<*, *>)?.number("VM operation duration (µs)") }
                StartupPage(
                    file,
                    (key.second as Number).toLong(),
                    hits.minOf { (it["time"] as Number).toDouble() },
                    reads.size,
                    names.isNotEmpty() || ranges.isNotEmpty() || hits.any { it["pageHasCode"] == true || it["isCode"] == true },
                    names,
                    ranges,
                    mainReads.size.takeIf { hits.any { it["mainThread"] is Boolean } && reads.all { it["mainThread"] is Boolean } },
                    if (mainReads.isNotEmpty() && durations.size == mainReads.size) durations.sum() / 1000 else null,
                )
            }.sortedBy { it.firstMs }
    val samples =
        meta.rows("cpu_samples").map {
            val frame = Json.mapper.convertValue(it, CpuSample::class.java)
            frame.copy(phase = meta.firstSamplePhase(frame.firstMs))
        }
    val workers = meta.rows("post_launch_workers").map { Json.mapper.convertValue(it, CpuSample::class.java) }
    val metrics =
        buildMap {
            if (meta["cpu_sampling"] == true) put("namedFrames", samples.size.toDouble())
            startup?.number("duration_ns")?.let { put("startupMs", it / 1e6) }
            put("pages", pages.size.toDouble())
            put("codePages", pages.count { it.code }.toDouble())
            put("appPageIns", pages.sumOf { it.reads }.toDouble())
            if (pages.isNotEmpty() && pages.all { it.mainReads != null }) {
                put("mainPageIns", pages.sumOf { requireNotNull(it.mainReads) }.toDouble())
            }
            val mainReads = pages.filter { (it.mainReads ?: 0) > 0 }
            if (mainReads.isNotEmpty() && mainReads.all { it.mainReadMs != null }) {
                put("mainVmMs", mainReads.sumOf { requireNotNull(it.mainReadMs) })
            }
            put("totalPageIns", events.count { it["major"] == true }.toDouble())
            if (android) {
                val verification = meta["cache_verification"] as? Map<*, *>
                if (verification?.get("phase") == "before_launch") {
                    verification.number("resident_pages")?.let { put("residentPages", it) }
                }
                meta.number("cpu_lost_records")?.let { put("cpuLostRecords", it) }
                meta.number("cpu_skipped_samples")?.let { put("cpuSkippedSamples", it) }
                val cache = io.rows("cache")
                if (cache.isNotEmpty()) put("cachePages", cache.sumOf { it.number("page_count") ?: 1.0 })
                val block = io.rows("block").filter { it["event"] == "block_rq_issue" && it["rwbs"].toString().startsWith("R") }
                block.mapNotNull { it.number("bytes") }.takeIf { it.isNotEmpty() }?.let { put("systemReadBytes", it.sum()) }
                val main = io.rows("blocking").filter { it["tid"] == meta["pid"].toString() && it["io_wait"] == "1" }
                main.mapNotNull { it.number("startup_overlap_ns") }.takeIf { it.isNotEmpty() }?.let { put("mainIoWaitMs", it.sum() / 1e6) }
            } else {
                val cache = meta["cache"] as? Map<*, *>
                val beforeLaunch = cache?.get("residency_immediately_before_launch") as? Map<*, *>
                if (cache?.get("prelaunch_inventory_changed") != true) {
                    beforeLaunch?.number("resident_pages")?.let { put("residentPages", it) }
                }
                put(
                    "appCacheHits",
                    events
                        .count {
                            (sources[it["source"]] as? Map<*, *>)?.get("app") == true &&
                                (it["detail"] as? Map<*, *>)?.get("VM operation") == "Page Cache Hit"
                        }.toDouble(),
                )
            }
        }
    val settings =
        buildMap {
            if (meta["cpu_sampling"] == true) put("cpu_sampling", "true")
            val keys =
                if (android) {
                    listOf(
                        "serial",
                        "build_fingerprint",
                        "abi",
                        "activity",
                        "cache_procedure",
                        "cache_max_resident_pages",
                        "reboot_before_collect",
                        "reclaim_mapped_apks",
                        "compilation_mode",
                        "trace_config_sha256",
                        "collector_source_sha256",
                        "capture_native_callchains",
                        "simpleperf_status",
                    )
                } else {
                    listOf("target_identifier", "target_kind", "target_runtime", "settle_seconds", "instrument")
                }
            for (key in keys) meta[key]?.let { put(key, it.toString()) }
            if (android) {
                startup?.get("end_marker")?.let { put("end", it.toString()) }
                startup?.get("type")?.let { put("launch", it.toString()) }
                for (phase in listOf("before", "after")) {
                    (meta["compilation_$phase"] as? Map<*, *>)?.get("statuses")?.let { put("filters_$phase", it.toString()) }
                }
            } else {
                val cache = meta["cache"] as? Map<*, *>
                for (key in listOf("procedure", "confidence")) cache?.get(key)?.let { put(key, it.toString()) }
            }
        }
    val identity =
        if (android) {
            listOf(meta["boot_id"], meta["pid"], startup?.get("ts"))
        } else {
            listOf(meta["target_pid"], meta["capture_time"], meta["capture_lifecycle"])
        }
    val artifacts =
        listOf(
            "capture_metadata.json",
            "faults.pftrace",
            "faults.trace",
            "virtual-memory.xml",
            "time-profile.xml",
            "artifacts.json",
            "oatdump.json",
            "fault_details.json",
            "binary_sections.json",
            "report.html",
        ).filter {
            Files.exists(directory.resolve(it)) ||
                it == "report.html"
        }
    val images =
        if (android) {
            androidImages(directory, app)
        } else {
            (meta["image_uuids"] as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value.toString() }
        }
    return StartupCapture(
        1,
        if (android) "android" else "ios",
        app,
        sha256(identity.toString().toByteArray()),
        size,
        settings,
        images,
        artifacts,
        metrics,
        pages,
        samples,
        workers,
    )
}

private fun androidImages(
    directory: Path,
    app: String,
): Map<String, String> {
    val files = directory.resolve("artifacts.json")
    if (!Files.isRegularFile(files)) return emptyMap()
    val root = directory.toRealPath()
    return buildMap {
        for ((file, relative) in Json.readMap(files)) {
            if (!androidAppOwned(file, app) || relative !is String) continue
            val local = root.resolve(relative).normalize()
            if (local.startsWith(root) && Files.isRegularFile(local) && local.toRealPath().startsWith(root)) {
                put(stableAndroidSourceLabel(file, app), sha256(local))
            }
        }
    }
}
