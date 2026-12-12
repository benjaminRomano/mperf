package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.gecko.InstrumentsParser
import java.nio.file.Files
import java.nio.file.Path

/** Only retain frames from this PID, analysis window and UUID-matched image. */
internal fun iosCpuSamples(
    output: Path,
    pid: Long,
    firstNs: Long,
    durationMs: Double,
    bundle: String,
    images: IosMachO.Resolver,
): List<Map<String, Any>> {
    val xml = InstrumentsParser.processXCTraceOutput(Files.readString(output.resolve("time-profile.xml")))
    val rows = InstrumentsParser.parseTraceData(xml, pid).samples

    class Hits(
        var first: Double,
        var count: Int = 0,
    )
    val frames = mutableMapOf<Pair<String, String>, Hits>()
    for (sample in rows) {
        val elapsed = sample.sampleTime - firstNs / 1e6
        if (elapsed < 0 || elapsed > durationMs) continue
        val names =
            sample.backtrace.mapNotNull { frame ->
                val image = frame.image ?: return@mapNotNull null
                val path = Path.of(image.path).normalize().toString()
                val file = path.removePrefix("$bundle/")
                val uuid = images.imageUuids[file] ?: return@mapNotNull null
                if (!uuid.equals(image.uuid, true) || images.resolve(frame.address)["read_file"] != path) return@mapNotNull null
                file to frame.name
            }
        for (key in names.distinct()) {
            val hits = frames.getOrPut(key) { Hits(elapsed) }
            hits.count++
            hits.first = minOf(hits.first, elapsed)
        }
    }
    return frames.map { (key, times) ->
        mapOf("file" to key.first, "name" to key.second, "count" to times.count, "firstMs" to times.first)
    }
}
