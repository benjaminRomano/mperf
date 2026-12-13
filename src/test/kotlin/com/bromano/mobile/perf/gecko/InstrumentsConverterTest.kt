package com.bromano.mobile.perf.gecko

import com.bromano.mobile.perf.utils.ZipUtils
import com.google.gson.Gson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.io.path.inputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class InstrumentsConverterTest {
    @Test
    fun rejectsNonPositiveRunNumber(
        @TempDir tempDir: Path,
    ) {
        val error = assertFailsWith<IllegalArgumentException> { InstrumentsConverter.convert(null, tempDir, 0) }

        assertEquals("Instruments run number must be at least 1", error.message)
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun convertsTraceToExpectedGeckoProfile(
        @TempDir tempDir: Path,
    ) {
        val zipPath = Path.of(this::class.java.getResource("/example.trace.zip").path)
        val input = tempDir.resolve("example.trace")
        ZipUtils.unzipInstruments(zipPath, input)
        val output = tempDir.resolve("profile.json.gz")

        InstrumentsConverter.convert("perftestexample", input, processId = 5376).toFile(output)
        val expected = profile(requireNotNull(javaClass.getResourceAsStream("/example.json.gz")))
        val actual = profile(output.inputStream())

        // Xcode can improve symbolication of a saved trace over time, changing frame and string table IDs.
        // Raw sample timing and thread identity remain stable across Xcode releases.
        assertEquals(expected.meta.startTime, actual.meta.startTime)
        assertEquals(expected.meta.categories, actual.meta.categories)
        val threads = actual.threads.associateBy { it.tid }
        assertEquals(expected.threads.map { it.tid }.toSet(), threads.keys)
        assertEquals(setOf(5376L), actual.threads.map { it.pid }.toSet())
        for (expectedThread in expected.threads) {
            val tid = expectedThread.tid
            val actualThread = threads.getValue(tid)
            assertEquals(
                expectedThread.name.substringAfterLast("(perftestexample"),
                actualThread.name.substringAfterLast("(perftestexample"),
            )
            assertEquals(
                expectedThread.samples.data.map { it[1] },
                actualThread.samples.data.map { it[1] },
                "sample timestamps changed for thread $tid",
            )
            assertEquals(actualThread.frameTable.data.size, actualThread.stringTable.size)
        }
    }

    private fun profile(input: InputStream): GeckoProfile =
        GZIPInputStream(input).bufferedReader().use { Gson().fromJson(it, GeckoProfile::class.java) }
}
