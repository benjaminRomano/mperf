package com.bromano.mobile.perf.faults

import java.nio.file.Files
import java.nio.file.Path

/** Normalize Instruments evidence for the same offline explorer used by Android. */
internal class IosFaultReport(
    private val engineRoot: Path,
) {
    fun build(
        capture: Path,
        output: Path,
    ) {
        val run = reportRun(capture)
        val metadata = run.getValue("provenance") as Map<*, *>
        val title = metadata["app_binary_name"] ?: metadata["bundle_id"] ?: "iOS"
        SharedFaultReport(engineRoot).write(listOf(run), output, "$title · startup faults")
        startupCapture(capture, run).save(capture)
    }

    internal fun reportRun(capture: Path): Map<String, Any?> {
        val metadata = Json.readMap(capture.resolve("capture_metadata.json"))
        val stats = Json.readMap(capture.resolve("page_fault_stats.json"))
        require((metadata["schema_version"] as? Number)?.toInt() == 1) { "Unsupported iOS capture schema" }
        val rows = Csv.read(capture.resolve("page_fault_events.csv"))
        require(rows.size == (stats["event_count"] as? Number)?.toInt()) { "Fault CSV count differs from statistics" }
        val pageSize = (stats["page_size_bytes"] as? Number)?.toLong() ?: 0
        require(pageSize > 0 && pageSize and (pageSize - 1) == 0L) { "Capture has no valid page size" }
        val root = metadata["app_bundle_root"]?.toString().orEmpty().removeSuffix("/")
        val sources = linkedMapOf<String, MutableMap<String, Any?>>()
        val targetPid = (metadata["target_pid"] as? Number)?.toLong()

        fun Map<String, String>.targetTid(): Long? =
            get("tid")?.toLongOrNull()?.takeIf { it > 0 && targetPid != null && get("pid")?.toLongOrNull() == targetPid }

        val mainTid =
            rows
                .asSequence()
                .filter { it["thread"]?.substringBefore(" (") == "Main Thread" }
                .mapNotNull { it.targetTid() }
                .distinct()
                .singleOrNull()
        val events =
            rows
                .map { row ->
                    require(row["fault_class"] in setOf("Major", "Minor")) { "Unsupported fault classification" }
                    val source = row["read_file"].orEmpty().ifBlank { "Unattributed memory" }
                    val offset = row["read_file_offset"]?.takeIf(String::isNotBlank)?.toLong()
                    require(offset == null || offset >= 0) { "Negative file offset" }
                    val definition =
                        sources.getOrPut(source) {
                            mutableMapOf(
                                "path" to source,
                                "label" to if (root.isBlank()) source else source.removePrefix("$root/"),
                                "boundaries" to emptyList<Any>(),
                                "mapped" to false,
                                "app" to row.truth("read_file_is_bundle_owned"),
                            )
                        }
                    if (offset != null) definition["mapped"] = true
                    val stack =
                        row["stack_frames_json"]?.takeIf(String::isNotBlank)?.let {
                            Json.mapper.readValue(it, List::class.java)
                        } ?: row["stack"].orEmpty().split(" ← ").filter(String::isNotBlank).map {
                            mapOf("label" to it, "file" to "", "kind" to "user", "app" to false, "unresolved" to true)
                        }
                    val attribution =
                        when {
                            row["read_file"].isNullOrBlank() -> "No unique UUID-matched image"
                            offset == null -> "In-memory section without file bytes"
                            else -> "Mach-O UUID and load address"
                        }
                    val pageCode = row.names("read_page_code_json")
                    val pageCodeCount = row["read_page_code_count"]?.toIntOrNull() ?: pageCode.size
                    val address = row.getValue("address_hex")
                    val numericAddress = address.removePrefix("0x").toULong(16)
                    val time = row.getValue("time_since_first_fault_ms").toDouble()
                    require(time.isFinite() && time >= 0) { "Invalid fault timestamp" }
                    mutableMapOf<String, Any?>(
                        "id" to row.getValue("event_index").toInt(),
                        "time" to time,
                        "major" to (row["fault_class"] == "Major"),
                        "address" to address,
                        "addressPlot" to (numericAddress != ULong.MAX_VALUE),
                        "source" to source,
                        "offset" to offset,
                        "segment" to row["read_segment"].orEmpty(),
                        "section" to row["read_section"].orEmpty(),
                        "isCode" to row.truth("read_section_is_code"),
                        "pageHasCode" to row.truth("read_page_has_code"),
                        "attribution" to attribution,
                        "code" to row.names("read_code_json"),
                        "pageCode" to pageCode,
                        "pageRanges" to
                            row["read_page_ranges_json"]
                                ?.takeIf(String::isNotBlank)
                                ?.let {
                                    Json.mapper.readValue(it, List::class.java)
                                }.orEmpty(),
                        "pageCodeCount" to pageCodeCount,
                        "page" to offset?.div(pageSize),
                        "thread" to "${row["thread"].orEmpty().ifBlank { "unnamed" }} (${row["tid"].orEmpty().ifBlank { "?" }})",
                        "stack" to stack,
                        "detail" to
                            mapOf(
                                "Address note" to
                                    if (numericAddress == ULong.MAX_VALUE) {
                                        "All-ones Instruments address; retained in counts and stacks, excluded from address plots"
                                    } else {
                                        ""
                                    },
                                "section" to row["read_section"].orEmpty(),
                                "Segment" to row["read_segment"].orEmpty(),
                                "Named symbols on page" to pageCodeCount,
                                "VM operation" to row["operation"],
                                "Faulting instruction" to row["faulting_instruction"],
                                "Executing binary" to row["faulting_binary_path"],
                                "VM operation duration (µs)" to row.getValue("duration_ns").toLong() / 1000.0,
                            ),
                    ).apply {
                        if (mainTid != null) row.targetTid()?.let { put("mainThread", it == mainTid) }
                    }
                }.sortedWith(compareBy<Map<String, Any?>> { it["time"] as Double }.thenBy { it["id"] as Int })
        require(events.map { it["id"] }.distinct().size == events.size) { "Duplicate fault identifiers" }
        val boundariesPath = capture.resolve("binary_sections.json")
        if (Files.isRegularFile(boundariesPath)) {
            Json.readMap(boundariesPath).forEach { (path, sections) ->
                sources[path]?.set(
                    "boundaries",
                    (sections as? List<*>)
                        ?.mapNotNull { section ->
                            val s = section as? Map<*, *> ?: return@mapNotNull null
                            val offset = s["offset"] as? Number ?: return@mapNotNull null
                            mapOf("page" to offset.toDouble() / pageSize, "label" to s["name"], "kind" to "section")
                        }.orEmpty(),
                )
            }
        }
        val cache = metadata["cache"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val residency = cache["residency_immediately_before_launch"] as? Map<*, *>
        var cacheText =
            if (cache["procedure"] == null || cache["procedure"] == "none") {
                "Cache: not prepared; no cold-cache claim."
            } else {
                "Cache preparation: ${cache["procedure"]} · ${cache["confidence"] ?: "unverified"}."
            }
        if (residency != null) {
            cacheText += " Pre-launch residency: ${residency["resident_pages"] ?: "?"} pages across ${residency["files"] ?: "?"} app files."
        }
        val published = metadata["published_output"]?.toString()?.let { Path.of(it).fileName.toString() }
        return mapOf(
            "label" to (published ?: capture.fileName.toString()),
            "subtitle" to
                "${metadata["target_kind"] ?: "iOS"} · ${metadata["target_name"] ?: ""} · PID ${metadata["target_pid"]} · ${stats["analysis_window_ms"] ?: stats["capture_span_ms"]} ms analyzed",
            "pageSize" to pageSize,
            "events" to events,
            "sources" to sources,
            "cache" to cacheText,
            "notes" to listOf(
                "Major denotes Instruments file-backed page-in operations; minor groups the other supported VM faults. These are analysis categories, not Darwin process counters.",
                "Simulator events describe the macOS host, not physical iPhone storage. A stock physical device has no supported global page-cache flush.",
                "Each address is matched against UUID-verified Mach-O images observed in the target process during startup. Missing and overlapping images remain unattributed.",
                "__TEXT,__text contains instructions. __DATA and __DATA_CONST contain data; other __TEXT sections can contain constants or metadata. Zero-fill sections have no file offset.",
                "Page symbols identify instruction symbols starting on that file page. Page-aligned events cannot identify which function was accessed. Stacks describe the executing code.",
                "Pages outside the app bundle list up to ${IosMachO.SYSTEM_PAGE_SYMBOL_LIMIT} names and retain the full count.",
                "Stack columns count faults, not time. Summed VM operation durations are not startup wall time.",
            ) +
                (stats["unmatched_dsyms"] as? List<*>).orEmpty().map {
                    "No UUID-matched debug symbols loaded for $it."
                } + (metadata["capture_quality_warnings"] as? List<*>).orEmpty(),
            "provenance" to metadata,
        )
    }

    private fun Map<String, String>.truth(key: String): Boolean = this[key].equals("true", ignoreCase = true)

    private fun Map<String, String>.names(key: String): List<String> =
        this[key]?.takeIf(String::isNotBlank)?.let { Json.mapper.readValue(it, Array<String>::class.java).toList() }.orEmpty()
}
