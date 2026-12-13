package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.commands.faults.AnalyzeCommand
import com.bromano.mobile.perf.commands.faults.readTimings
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

    @Test fun `combine CPU evidence within each recording and count clipped overlapping bytes once`(
        @TempDir dir: Path,
    ) {
        val run = run("a", 1)
        val ranges =
            listOf(
                CodeRange("alpha", 4000, 4550, "Lapp/A;->alpha()V"),
                CodeRange("second", 4500, 4700, "Lapp/A;->second()V"),
                CodeRange("overload", 5000, 5100, "Lapp/A;->overload(I)V"),
                CodeRange("overload", 5100, 5200, "Lapp/A;->overload()V"),
            )
        val a =
            run.copy(
                pages = listOf(run.pages.single().copy(ranges = ranges)),
                samples = listOf(CpuSample("app.A.alpha", 2, 4.0), CpuSample("app.A.second", 3, 2.0), CpuSample("app.A.overload", 5, 6.0)),
            )
        val b = a.copy(id = "b", samples = listOf(CpuSample("app.A.alpha", 1, 3.0)))
        val c = a.copy(id = "c", pages = emptyList())
        val group = analyzeStartup(listOf(a, b, c)).baseline
        val page = group.pages.single().evidence
        assertEquals(604L, page.sampledBytes)
        assertEquals(PackingEstimate(1, 604, 1), group.packing["base.apk"])
        assertEquals(listOf(1, 2), page.sampled.map { it.launches })
        assertEquals(listOf(3L, 3L), page.sampled.map { it.samples })
        exportSuggestions(dir, group)
        assertEquals(listOf("SLapp/A;->alpha()V"), Files.readAllLines(dir.resolve("startup-prof.txt")))
        assertEquals(
            listOf(1, 2),
            group.rules
                .first()
                .hits
                .map { it.launch },
        )
        exportSuggestions(dir, group, minimumLaunches = 1)
        assertEquals(listOf("SLapp/A;->alpha()V", "SLapp/A;->second()V"), Files.readAllLines(dir.resolve("startup-prof.txt")))
    }

    @Test fun `match Instruments names in the right image and preserve linker names`(
        @TempDir dir: Path,
    ) {
        val original = run("a", 0)
        val run =
            original.copy(
                platform = "ios",
                pages =
                    listOf(
                        original.pages.single().copy(file = "app", ranges = listOf(CodeRange("_main", 20), CodeRange("_other", 50))),
                    ),
                samples = listOf(CpuSample("main", 7, 0.5, "app"), CpuSample("other", 2, 2.0, "lib")),
            )
        val group = analyzeStartup(listOf(run)).baseline
        assertEquals(
            null,
            group.pages
                .single()
                .evidence.sampledBytes,
        )
        assertTrue(group.packing.isEmpty())
        assertTrue(exportSuggestions(dir, group).isEmpty())
        assertEquals(mapOf("app" to "order-1.txt"), exportSuggestions(dir, group, minimumLaunches = 1))
        assertEquals(listOf("_main"), Files.readAllLines(dir.resolve("order-1.txt")))
    }

    @Test fun `exclude same-image duplicates from phases and exports but retain matching aliases`() {
        val fixture = run("a", 0, 1)
        val capture =
            fixture.copy(
                platform = "ios",
                pages =
                    listOf(
                        fixture.pages[0].copy(file = "app", ranges = listOf(CodeRange("_helper", 10))),
                        fixture.pages[1].copy(
                            file = "app",
                            ranges = listOf(CodeRange("_helper", 4200), CodeRange("_alias", 4200)),
                        ),
                    ),
                samples =
                    listOf(
                        CpuSample("helper", 3, 0.1, "app", "Launch"),
                        CpuSample("alias", 2, 0.2, "app", "Launch"),
                        CpuSample("helper", 1, 0.3, "lib", "Launch"),
                    ),
            )
        val group = analyzeStartup(listOf(capture)).baseline
        assertEquals(listOf("app" to "alias", "lib" to "helper"), group.methods.map { it.image to it.name })
        assertEquals("_alias", group.rules.single().rule)
    }

    @Test fun `one method crossing a page boundary cannot inflate sample or launch counts`() {
        val range = CodeRange("method", 4000, 4400, "Lapp/A;->method()V")
        val run = run("a", 0, 1)
        val capture =
            run.copy(
                pages = run.pages.map { it.copy(ranges = listOf(range)) },
                samples = listOf(CpuSample("app.A.method", 20, 5.0)),
            )
        val group = analyzeStartup(listOf(capture)).baseline
        assertEquals(PackingEstimate(2, 400, 1), group.packing["base.apk"])
        val rule = group.rules.single()
        assertEquals(1, rule.launches)
        assertEquals(20L, rule.samples)
        assertEquals(mapOf("base.apk" to listOf(0L, 1L)), rule.locations)
    }

    @Test fun `pack only matched ranges within each file and round up to whole pages`() {
        val original = run("a", 0, 1, 2)
        val range = CodeRange("alpha", 0, 4097, "Lapp/A;->alpha()V")
        val pages =
            original.pages.map { page ->
                val method = if (page.index == 2L) CodeRange("beta", 8200, 8300, "Lapp/A;->beta()V") else range
                page.copy(ranges = listOf(method))
            }
        val other = pages.first().copy(file = "base.vdex")
        val run = original.copy(pages = pages + other, samples = listOf(CpuSample("app.A.alpha", 2, 4.0)))
        val packing = analyzeStartup(listOf(run)).baseline.packing
        assertEquals(PackingEstimate(2, 4097, 2), packing["base.apk"])
        assertEquals(PackingEstimate(1, 4096, 1), packing["base.vdex"])
    }

    @Test fun `read clean AndroidX timing runs and reject an ambiguous benchmark report`(
        @TempDir dir: Path,
    ) {
        val benchmark = """{"metrics":{"timeToInitialDisplayMs":{"runs":[50,90]}}}"""
        val file = Files.writeString(dir.resolve("results.json"), """{"benchmarks":[$benchmark]}""")
        assertEquals(listOf(50.0, 90.0), readTimings(file))
        Files.writeString(file, """{"benchmarks":[$benchmark,$benchmark]}""")
        assertFailsWith<IllegalArgumentException> { readTimings(file) }
    }

    @Test fun `warn about partially warm launches and CPU loss even when the median is zero`() {
        val cold = run("a", 1).copy(metrics = mapOf("residentPages" to 0.0))
        val warm = run("c", 1).copy(metrics = mapOf("residentPages" to 3.0, "cpuSkippedSamples" to 1.0))
        val report = analyzeStartup(listOf(cold, cold.copy(id = "b"), warm))
        assertEquals(
            0.0,
            report.baseline.metrics
                .getValue("residentPages")
                .median,
        )
        assertEquals(listOf("a", "b"), report.baseline.ids)
        val other = report.alternatives.single()
        assertEquals("warm", other.cacheState)
        assertEquals(listOf("c"), other.baseline.ids)
        assertTrue(other.warnings.any { "skipped" in it })
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(cold), listOf(warm), allowIncomparable = true) }
        assertFailsWith<IllegalArgumentException> { analyzeStartup(listOf(cold, warm), timings = listOf(5.0)) }
        val selected = analyzeStartup(listOf(cold, warm), requestedCache = "warm", timings = listOf(42.0))
        assertEquals("warm", selected.cacheState)
        assertEquals(
            42.0,
            selected.baseline.metrics
                .getValue("timingMs")
                .median,
        )
        val comparison = analyzeStartup(listOf(cold, warm), listOf(warm.copy(id = "d")))
        assertEquals("warm", comparison.cacheState)
        assertEquals(0.0, comparison.medianChanges["residentPages"])
    }

    @Test fun `compare without devices and preserve existing output`(
        @TempDir root: Path,
    ) {
        for (i in 1..2) run(i.toString(), i.toLong()).save(Files.createDirectory(root.resolve("run-$i")))
        val other = Files.createDirectory(root.resolve("other"))
        run("c", 1, 9).copy(pages = listOf(run("c", 1).pages.single().copy(names = listOf("</script><bad>")))).save(other)
        val timing = Files.writeString(root.resolve("timing.json"), "[90,100,110]")
        val output = root.resolve("out")
        val args = listOf(root.toString(), "--compare", other.toString(), "--out", output.toString(), "--timings", timing.toString())
        val result = AnalyzeCommand().test(args)
        assertEquals(0, result.statusCode, result.output)
        val json = Json.mapper.readTree(output.resolve("analysis.json").toFile())
        val report = Files.readString(output.resolve("index.html"))
        assertTrue("</script><bad>" !in report && "\\u003c/script>" in report && "__DATA__" !in report)
        assertEquals(100, json.at("/baseline/metrics/timingMs/median").asInt())
        assertEquals(1, json.at("/medianChanges/pages").asInt())
        assertNotEquals(0, AnalyzeCommand().test(args).statusCode)
        Files.writeString(timing, "[-10]")
        assertNotEquals(0, AnalyzeCommand().test(args.dropLast(4) + listOf("--timings", timing.toString())).statusCode)
    }
}
