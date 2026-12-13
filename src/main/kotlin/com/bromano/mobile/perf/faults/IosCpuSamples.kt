package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.gecko.InstrumentsParser
import java.nio.file.Path

/** Only retain frames from this PID, analysis window and UUID-matched image. */
internal fun iosCpuSamples(
    output: Path,
    pid: Long,
    firstNs: Long,
    durationMs: Double,
    images: IosMachO.Resolver,
): List<Map<String, Any>> {
    class Hits(
        var first: Double,
        var count: Int = 0,
    )
    val frames = mutableMapOf<Pair<String, String>, Hits>()
    InstrumentsParser.forEachSample(output.resolve("time-profile.xml"), pid) { sample ->
        val elapsed = sample.sampleTime - firstNs / 1e6
        if (elapsed < 0 || elapsed > durationMs) return@forEachSample
        val names =
            sample.backtrace.mapNotNull { frame ->
                val image = frame.image ?: return@mapNotNull null
                val file = images.sampleFile(frame.address, image.path, image.uuid, frame.name) ?: return@mapNotNull null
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
