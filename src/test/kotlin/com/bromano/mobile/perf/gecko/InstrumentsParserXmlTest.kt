package com.bromano.mobile.perf.gecko

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.xml.sax.SAXParseException
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InstrumentsParserXmlTest {
    @TempDir
    lateinit var tempDir: Path

    @ParameterizedTest
    @ValueSource(strings = ["legacy", "xcode-27.2"])
    fun `resolves nested and direct frames across process and table boundaries`(fixture: String) {
        val path = Path.of(requireNotNull(javaClass.getResource("/instruments/$fixture.xml")).toURI())
        val result = InstrumentsParser.parseTraceData(path, 42)
        val image = Library("/Fixture", "abc", 0x100u, "arm64", 42)
        assertEquals(listOf(2.0, 3.0), result.samples.map { it.sampleTime })
        assertEquals(listOf(image), result.loadedImageList)
        for (sample in result.samples) {
            assertEquals(5, sample.thread.tid)
            assertEquals(42, sample.thread.pid)
            assertEquals(SymbolEntry(0x105u, "work", image), sample.backtrace.single())
        }
    }

    @Test
    fun `reports unreadable CPU stacks only for matching rows even alongside valid idle samples`() {
        val path =
            export(
                """
                <trace-query-result>
                  <node><schema name="thread-state"/>
                    <row><start-time>1</start-time><thread id="1"><process><pid>42</pid></process></thread>
                      <thread-state fmt="Idle"/></row>
                  </node>
                  <node><row><sample-time>2</sample-time><thread ref="1"/>
                    <tagged-backtrace><unknown/></tagged-backtrace></row></node>
                </trace-query-result>
                """.trimIndent(),
            )
        assertTrue(InstrumentsParser.parseTraceData(path, 99).samples.isEmpty())
        val error = assertThrows<IllegalArgumentException> { InstrumentsParser.parseTraceData(path, 42) }
        assertContains(error.message.orEmpty(), "No usable stack frames in Time Profiler data")
    }

    @Test
    fun `identifies the missing reference`() {
        val path = export("<trace-query-result><node><row><thread ref=\"23\"/></row></node></trace-query-result>")
        val error = assertThrows<IllegalArgumentException> { InstrumentsParser.parseTraceData(path) }
        assertContains(error.message.orEmpty(), "Missing thread reference 23")
    }

    @Test
    fun `accepts diagnostics before the table of contents`() {
        val document = InstrumentsParser.processXCTraceOutput("warning from xctrace\n<?xml version=\"1.0\"?>\n<trace-toc/>")
        assertEquals("trace-toc", document.documentElement.tagName)
    }

    @Test
    fun `rejects document types in both exports and tables of contents`() {
        val xml = """<!DOCTYPE trace-toc [<!ENTITY secret SYSTEM "file:///etc/passwd">]><trace-toc>&secret;</trace-toc>"""
        assertThrows<SAXParseException> { InstrumentsParser.processXCTraceOutput(xml) }
        assertThrows<IllegalStateException> { InstrumentsParser.parseTraceData(export(xml)) }
    }

    private fun export(xml: String) = tempDir.resolve("export.xml").apply { writeText(xml) }
}
