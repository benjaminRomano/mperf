package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.commands.faults.AnalyzeCommand
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class StartupAnalysisTest {
    private fun run(
        id: String,
        vararg indices: Long,
    ) = StartupCapture(
        1,
        "android",
        "fixture",
        id,
        4096,
        mapOf("abi" to "arm64"),
        mapOf("base.apk" to "a"),
        emptyList(),
        mapOf("pages" to indices.size.toDouble()),
        indices.mapIndexed {
            time,
            index,
            ->
            StartupPage("base.apk", index, time.toDouble(), 0, true, listOf("method$index"), emptyList())
        },
    )

    @Test fun `normalize by independent launches and count nonadjacent runs of code only`() {
        val a = run("a", 6, 1, 2)
        val b = run("b", 6, 1)
        val c = run("c", 1, 2).copy(binaries = mapOf("base.apk" to "b"))
        val report = analyzeStartup(listOf(a, b), listOf(c))
        assertEquals(
            2,
            report.baseline.jumps
                .single()
                .launches,
        )
        assertEquals(
            20480L,
            report.baseline.jumps
                .single()
                .distanceBytes,
        )
        assertEquals(
            1,
            report.baseline.pages
                .last()
                .launches,
        )
        assertEquals(-0.5, report.medianChanges["pages"])
        assertEquals(-1.0, report.medianChanges["codeJumps"])
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(a, c)) }
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(a), listOf(a)) }
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(a), listOf(c.copy(pageSize = 16384)), true) }
        val other = b.copy(settings = emptyMap())
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(a, other)) }
        assertTrue(analyzeStartup(listOf(a, other), allowIncomparable = true).warnings.any { "abi" in it })
    }

    @Test fun `compare without devices and preserve existing output`(
        @TempDir root: Path,
    ) {
        for (i in 1..2) run(i.toString(), i.toLong()).save(Files.createDirectory(root.resolve("run-$i")))
        val other = Files.createDirectory(root.resolve("other"))
        run("c", 1, 9).save(other)
        val timing = Files.writeString(root.resolve("timing.json"), "[90,100,110]")
        val output = root.resolve("out")
        val args = listOf(root.toString(), "--compare", other.toString(), "--out", output.toString(), "--timings", timing.toString())
        val result = AnalyzeCommand().test(args)
        assertEquals(0, result.statusCode, result.output)
        val json = Json.mapper.readTree(output.resolve("analysis.json").toFile())
        assertEquals(100, json.at("/baseline/metrics/timingMs/median").asInt())
        assertEquals(1, json.at("/medianChanges/pages").asInt())
        assertNotEquals(0, AnalyzeCommand().test(args).statusCode)
        Files.writeString(timing, "[-10]")
        assertNotEquals(0, AnalyzeCommand().test(args.dropLast(4) + listOf("--timings", timing.toString())).statusCode)
    }
}
