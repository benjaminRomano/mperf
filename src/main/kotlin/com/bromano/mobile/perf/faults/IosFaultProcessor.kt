package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Binary
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Frame
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.ProcessInfo
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Row
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Stack
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.ThreadInfo
import com.bromano.mobile.perf.utils.Processes
import java.nio.file.Files
import java.nio.file.Path

internal class IosFaultProcessor {
    private data class Trace(
        val events: MutableList<Event> = mutableListOf(),
        val periods: MutableList<Row> = mutableListOf(),
    )

    private data class Phase(
        val name: String,
        val startMs: Double,
        val endMs: Double,
    )

    private data class Event(
        val sourceIndex: Int,
        val timestamp: Long,
        val faultClass: String,
        val operation: String,
        val processName: String,
        val address: ULong,
        val sizeBytes: Long,
        val durationNs: Long,
        val thread: ThreadInfo,
        val tagged: Stack,
    )

    private val minorOperations = setOf("Page Cache Hit", "Zero Fill", "Copy On Write", "Decompress Memory")
    private val majorOperations = setOf("File Backed Page In")

    fun process(
        output: Path,
        localApp: Path? = null,
        dsyms: List<Path> = emptyList(),
    ) {
        val metadataPath = output.resolve("capture_metadata.json")
        require(Files.isRegularFile(metadataPath)) { "Missing iOS capture metadata: $metadataPath" }
        val metadata = Json.readMap(metadataPath)
        require((metadata["schema_version"] as? Number)?.toInt() == 1) {
            "Unsupported iOS capture schema: ${metadata["schema_version"]}"
        }
        val vmPath = output.resolve("virtual-memory.xml")
        require(Files.size(vmPath) >= 100) { "The trace exported no Virtual Memory rows" }
        val targetPid = (metadata["target_pid"] as Number).toLong()
        val appBinaryName = metadata["app_binary_name"].toString()
        val explicitBundleRoot = Path.of(metadata["app_bundle_root"]?.toString().orEmpty()).normalize().toString()
        val analysisWindowMs = (metadata["settle_seconds"] as Number).toDouble() * 1_000.0
        val trace = parse(vmPath, targetPid)
        val appNames = setOf(appBinaryName, "$appBinaryName ($targetPid)")
        val parsed =
            trace.events.filter { event ->
                event.processName in appNames ||
                    (event.processName.isBlank() && event.tagged.frames.any { pathWithin(it.binary.path, explicitBundleRoot) })
            }
        require(parsed.isNotEmpty()) { "No supported Virtual Memory fault rows were found for PID $targetPid" }
        val sorted = parsed.sortedWith(compareBy<Event> { it.timestamp }.thenBy { it.sourceIndex })
        val start = if (metadata["target_kind"] == "simulator") simulatorAppStart(sorted, explicitBundleRoot) else 0
        val first = sorted[start].timestamp
        val events = sorted.subList(start, sorted.size).takeWhile { it.timestamp - first <= analysisWindowMs * 1_000_000.0 }
        val pageSize =
            events
                .map { it.sizeBytes }
                .filter { it == 4096L || it == 16384L }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
                ?: error("No supported VM page size was recorded for PID $targetPid")
        val binaries =
            events
                .asSequence()
                .flatMap { it.tagged.frames }
                .map { it.binary }
                .toSet()
        val bundleRoot = explicitBundleRoot.ifBlank { inferBundleRoot(binaries, appBinaryName) }
        val images = IosMachO.Resolver(binaries, pageSize, bundleRoot, localApp, dsyms)
        val rows =
            events.mapIndexed { index, event ->
                eventRow(index + 1, event, first, appBinaryName, bundleRoot, images)
            }
        val majorRows = rows.filter { it["fault_class"] == "Major" }
        val summaries = summarize(majorRows, pageSize)
        val appCodePages =
            rows
                .filter { it["read_file_is_bundle_owned"] == true && it["read_page_has_code"] == true }
                .distinctBy { it["read_file"] to (it["read_file_offset"] as Long) / pageSize }
        Csv.write(output.resolve("page_fault_events.csv"), eventFields, rows)
        Csv.write(output.resolve("major_page_fault_events.csv"), eventFields, majorRows)
        Csv.write(output.resolve("major_page_fault_code_summary.csv"), summaryFields, summaries)
        Json.write(output.resolve("binary_sections.json"), images.boundaries)
        writeSqlite(output)

        val classCounts = rows.groupingBy { it["fault_class"].toString() }.eachCount().toSortedMap()
        val operationCounts = rows.groupingBy { it["operation"].toString() }.eachCount().toSortedMap()
        val stats =
            mapOf(
                "schema_version" to 1,
                "target_pid" to targetPid,
                "event_count" to rows.size,
                "matched_dsyms" to images.matchedDsyms.size,
                "unmatched_dsyms" to images.unmatchedDsyms,
                "app_code_pages" to appCodePages.size,
                "named_app_code_pages" to appCodePages.count { it["read_page_code_json"] != "[]" },
                "excluded_launcher_events" to start,
                "class_counts" to classCounts,
                "operation_counts" to operationCounts,
                "capture_span_ms" to rows.last()["time_since_first_fault_ms"],
                "analysis_window_ms" to analysisWindowMs,
                "page_size_bytes" to pageSize,
                "major_faults_with_stack" to majorRows.count { (it["stack_depth"] as Number).toInt() > 0 },
                "major_faults_with_symbolicated_top_frame" to
                    majorRows.count {
                        it["faulting_frame"].toString().isNotBlank() &&
                            !it["faulting_frame"].toString().startsWith("0x")
                    },
                "major_faults_with_app_frame" to majorRows.count { it["first_app_frame"].toString().isNotBlank() },
                "major_faults_with_bundle_owned_faulting_binary" to
                    majorRows.count { it["faulting_binary_is_bundle_owned"] == true },
                "ordering_candidate_groups" to summaries.size,
                "ordering_candidate_faults" to summaries.sumOf { (it["major_fault_count"] as Number).toInt() },
                "classification" to mapOf("Major" to majorOperations.sorted(), "Minor" to minorOperations.sorted()),
                "classification_note" to
                    "Major/minor are analysis buckets inferred from Instruments VM operations, not kernel accounting labels emitted by iOS.",
            )
        Json.write(output.resolve("page_fault_stats.json"), stats)
        metadata["app_bundle_root"] = bundleRoot
        metadata["image_uuids"] = images.imageUuids
        metadata["phases"] = launchPhases(trace.periods, appNames, first, analysisWindowMs)
        if (metadata["cpu_sampling"] == true) {
            val samples = iosCpuSamples(output, targetPid, first, analysisWindowMs, images)
            metadata["cpu_samples"] = samples
            if (samples.isEmpty()) System.err.println("No matched app frames in the startup CPU profile")
        }
        metadata["stats"] = stats
        metadata["processing_engine"] = "kotlin"
        metadata["processing_status"] = "complete"
        Json.write(metadataPath, metadata)
    }

    // Instruments can label the Simulator launcher's pre-exec faults with the app's PID and name.
    // Keep its address space separate only when the launcher gives way to dyld on a new thread.
    private fun simulatorAppStart(
        events: List<Event>,
        bundleRoot: String,
    ): Int {
        if (bundleRoot.isBlank()) return 0
        val launcher = events.first().thread.tid ?: return 0
        val start = events.indexOfFirst { it.thread.tid != launcher }
        if (launcher <= 0 || start < 1 || (events[start].thread.tid ?: 0) <= 0) return 0
        if (events[start].tagged.frames.none { it.binary.path == "/usr/lib/dyld" }) return 0
        if (events.subList(start, events.size).any { it.thread.tid == launcher }) return 0
        val prefix = events.subList(0, start).asSequence().flatMap { it.tagged.frames }
        if (prefix.any { pathWithin(it.binary.path, bundleRoot) }) return 0
        return if (prefix.any { it.binary.path.endsWith("/usr/libexec/xpcproxy_sim") }) start else 0
    }

    private fun launchPhases(
        rows: List<Row>,
        appNames: Set<String>,
        firstNs: Long,
        windowMs: Double,
    ): List<Phase> {
        val periods =
            rows
                .mapNotNull { row ->
                    if (row.process?.name !in appNames) return@mapNotNull null
                    val name = row.appPeriod ?: return@mapNotNull null
                    if (name.substringBefore(" - ") !in setOf("Initializing", "Launching", "Exec")) return@mapNotNull null
                    val start = row.startNs ?: return@mapNotNull null
                    // An open Instruments interval has UInt64.max for duration and no observed end.
                    val duration = row.durationNs ?: return@mapNotNull null
                    if (duration <= 0 || duration > Long.MAX_VALUE - start) return@mapNotNull null
                    val from = maxOf(0.0, (start - firstNs) / 1e6)
                    val to = minOf(windowMs, (start + duration - firstNs) / 1e6)
                    if (from < to) Phase(name, from, to) else null
                }.distinct()
        // Prefer the innermost observed period. Leave gaps and ambiguous overlaps unassigned.
        val boundaries = periods.flatMap { listOf(it.startMs, it.endMs) }.distinct().sorted()
        return boundaries.zipWithNext().mapNotNull { (start, end) ->
            val covering = periods.filter { it.startMs <= start && it.endMs >= end }
            val latest = covering.maxOfOrNull { it.startMs }
            val earliest = covering.minOfOrNull { it.endMs }
            covering.singleOrNull { it.startMs == latest && it.endMs == earliest }?.copy(startMs = start, endMs = end)
        }
    }

    private fun parse(
        path: Path,
        targetPid: Long,
    ): Trace {
        val trace = Trace()
        var index = 0
        InstrumentsXml.read(path) { row ->
            index++
            val process = row.process ?: return@read
            if (process.pid != targetPid) return@read
            if (row.appPeriod != null) {
                trace.periods += row
            } else {
                row.rowEvent(index, process)?.let(trace.events::add)
            }
        }
        return trace
    }

    private fun Row.rowEvent(
        sourceIndex: Int,
        process: ProcessInfo,
    ): Event? {
        if (thread?.process?.pid != null && thread.process.pid != process.pid) return null
        val operation = vmOperation ?: return null
        val faultClass =
            when (operation) {
                in majorOperations -> "Major"
                in minorOperations -> "Minor"
                else -> return null
            }
        return Event(
            sourceIndex = sourceIndex,
            timestamp = startNs ?: 0,
            faultClass = faultClass,
            operation = operation,
            processName = process.name,
            address = address ?: 0UL,
            sizeBytes = sizeBytes ?: 0,
            durationNs = durationNs ?: 0,
            thread = thread?.copy(process = process) ?: ThreadInfo("", null, process),
            tagged = stack ?: Stack(),
        )
    }

    private fun inferBundleRoot(
        binaries: Set<Binary>,
        appBinaryName: String,
    ): String =
        binaries
            .filter { it.name == appBinaryName && it.path.endsWith("/$appBinaryName") }
            .map { it.path.substringBeforeLast('/') }
            .filter { it.endsWith(".app") }
            .distinct()
            .singleOrNull()
            .orEmpty()

    private fun eventRow(
        eventIndex: Int,
        event: Event,
        firstTimestamp: Long,
        appBinaryName: String,
        bundleRoot: String,
        images: IosMachO.Resolver,
    ): Map<String, Any?> {
        val frames = event.tagged.frames
        val faulting = frames.firstOrNull()
        val symbolicated = frames.firstOrNull { it.name.isNotBlank() && !it.name.startsWith("0x") }
        val appFrame = frames.firstOrNull { appOwned(it.binary, event.processName, appBinaryName, bundleRoot) }
        val faultingName = faulting?.name?.ifBlank { faulting.address } ?: event.tagged.label
        val read = images.resolve(event.address)
        return read +
            mapOf(
                "read_file_is_bundle_owned" to pathWithin(read["read_file"]?.toString().orEmpty(), bundleRoot),
                "stack_frames_json" to
                    Json.mapper.writeValueAsString(
                        frames.map { frame ->
                            mapOf(
                                "label" to frame.name.ifBlank { frame.address.ifBlank { "Unresolved" } },
                                "file" to frame.binary.path,
                                "kind" to "user",
                                "app" to pathWithin(frame.binary.path, bundleRoot),
                                "unresolved" to (frame.name.isBlank() || frame.name.startsWith("0x")),
                            )
                        },
                    ),
                "event_index" to eventIndex,
                "trace_time_seconds" to event.timestamp / 1_000_000_000.0,
                "time_since_first_fault_ms" to (event.timestamp - firstTimestamp) / 1_000_000.0,
                "fault_class" to event.faultClass,
                "operation" to event.operation,
                "process_name" to event.processName,
                "pid" to event.thread.process.pid,
                "address" to event.address,
                "address_hex" to "0x${event.address.toString(16)}",
                "size_bytes" to event.sizeBytes,
                "duration_ns" to event.durationNs,
                "thread" to event.thread.name,
                "tid" to event.thread.tid,
                "faulting_frame" to faultingName,
                "faulting_instruction" to faulting?.address.orEmpty(),
                "faulting_binary" to faulting?.binary?.name.orEmpty(),
                "faulting_binary_path" to faulting?.binary?.path.orEmpty(),
                "faulting_binary_is_bundle_owned" to (faulting?.let { pathWithin(it.binary.path, bundleRoot) } ?: false),
                "faulting_source_path" to faulting?.source?.path.orEmpty(),
                "faulting_source_line" to (faulting?.source?.line ?: 0),
                "first_symbolicated_frame" to symbolicated?.name.orEmpty(),
                "first_symbolicated_binary" to symbolicated?.binary?.name.orEmpty(),
                "first_app_frame" to appFrame?.name.orEmpty(),
                "first_app_binary" to appFrame?.binary?.name.orEmpty(),
                "first_app_source_path" to appFrame?.source?.path.orEmpty(),
                "first_app_source_line" to (appFrame?.source?.line ?: 0),
                "stack_depth" to frames.size,
                "stack" to frames.joinToString(" ← ") { frameLabel(it) },
            )
    }

    private fun summarize(
        majorRows: List<Map<String, Any?>>,
        pageSize: Long,
    ): List<Map<String, Any?>> =
        majorRows
            .filter { it["read_file_is_bundle_owned"] == true && it["read_page_has_code"] == true }
            .groupBy { it["read_file"] to (it["read_file_offset"] as Long) / pageSize }
            .map { (key, events) ->
                mapOf(
                    "read_file" to key.first,
                    "page_offset" to key.second * pageSize,
                    "read_page_code_json" to events.first()["read_page_code_json"],
                    "major_fault_count" to events.size,
                    "first_fault_ms" to events.first()["time_since_first_fault_ms"],
                    "last_fault_ms" to events.last()["time_since_first_fault_ms"],
                    "total_fault_duration_ms" to events.sumOf { it["duration_ns"] as Long } / 1_000_000.0,
                )
            }

    private fun writeSqlite(output: Path) {
        val sqlite = Processes.run(listOf("sh", "-c", "command -v sqlite3"), check = false).stdout.trim()
        if (sqlite.isBlank()) return
        val database = output.resolve("page_faults.sqlite")
        Files.deleteIfExists(database)
        Processes.run(
            listOf(
                sqlite,
                database.toString(),
                ".mode csv",
                ".import ${sqliteArgument(output.resolve("page_fault_events.csv"))} page_fault_events",
                ".import ${sqliteArgument(output.resolve("major_page_fault_code_summary.csv"))} major_page_fault_code_summary",
            ),
        )
    }

    private fun sqliteArgument(path: Path): String = "\"${path.toString().replace("\"", "\"\"")}\""

    private fun appOwned(
        binary: Binary,
        processName: String,
        appBinaryName: String,
        bundleRoot: String,
    ): Boolean =
        if (bundleRoot.isNotBlank()) {
            pathWithin(binary.path, bundleRoot)
        } else {
            binary.name in setOf(processName, appBinaryName) &&
                (binary.path.isBlank() || binary.path.substringAfterLast('/') == appBinaryName)
        }

    private fun pathWithin(
        path: String,
        root: String,
    ): Boolean = root.isNotBlank() && path.startsWith("$root/")

    private fun frameLabel(frame: Frame): String {
        val name = frame.name.ifBlank { frame.address }
        val location =
            when {
                frame.source.path.isNotBlank() && frame.source.line > 0 -> "${frame.source.path}:${frame.source.line}"
                frame.source.path.isNotBlank() -> frame.source.path
                else -> frame.binary.name
            }
        return if (location.isBlank()) name else "$name [$location]"
    }

    companion object {
        val eventFields =
            listOf(
                "event_index",
                "read_file",
                "read_segment",
                "read_section",
                "read_page_has_code",
                "read_code_json",
                "read_page_code_json",
                "read_page_code_count",
                "read_page_ranges_json",
                "read_file_offset",
                "read_section_is_code",
                "read_file_is_bundle_owned",
                "stack_frames_json",
                "trace_time_seconds",
                "time_since_first_fault_ms",
                "fault_class",
                "operation",
                "process_name",
                "pid",
                "address",
                "address_hex",
                "size_bytes",
                "duration_ns",
                "thread",
                "tid",
                "faulting_frame",
                "faulting_instruction",
                "faulting_binary",
                "faulting_binary_path",
                "faulting_binary_is_bundle_owned",
                "faulting_source_path",
                "faulting_source_line",
                "first_symbolicated_frame",
                "first_symbolicated_binary",
                "first_app_frame",
                "first_app_binary",
                "first_app_source_path",
                "first_app_source_line",
                "stack_depth",
                "stack",
            )
        val summaryFields =
            listOf(
                "read_file",
                "page_offset",
                "read_page_code_json",
                "major_fault_count",
                "first_fault_ms",
                "last_fault_ms",
                "total_fault_duration_ms",
            )
    }
}
