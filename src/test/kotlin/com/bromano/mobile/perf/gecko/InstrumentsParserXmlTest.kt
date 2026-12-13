package com.bromano.mobile.perf.gecko

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.xml.sax.SAXParseException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InstrumentsParserXmlTest {
    @Test
    fun `decodes legacy and direct tagged frames including references across process rows`() {
        val document =
            InstrumentsParser.processXCTraceOutput(
                """
                <trace-query-result><node><schema name="time-profile"/>
                <row><sample-time>1000000</sample-time><thread><tid>7</tid><process><pid>99</pid></process></thread>
                <tagged-backtrace id="1"><frame id="2" name="work" addr="0x105">
                <binary path="/Fixture" arch="arm64" UUID="abc" load-addr="0x100"/></frame></tagged-backtrace></row>
                <row><sample-time>2000000</sample-time><thread id="3"><tid>5</tid><process><pid>42</pid></process></thread>
                <tagged-backtrace ref="1"/></row>
                <row><sample-time>3000000</sample-time><thread ref="3"/>
                <tagged-backtrace><backtrace><frame ref="2"/></backtrace></tagged-backtrace></row>
                <row><sample-time>4000000</sample-time><thread ref="3"/><backtrace><frame ref="2"/></backtrace></row>
                </node></trace-query-result>
                """.trimIndent(),
            )
        val result = InstrumentsParser.parseTraceData(document, 42)
        assertEquals(listOf(2.0, 3.0, 4.0), result.samples.map { it.sampleTime })
        val expected = SymbolEntry(0x105u, "work", Library("/Fixture", "abc", 0x100u, "arm64", 42))
        assertTrue(result.samples.all { it.thread.pid == 42 && it.backtrace.single() == expected })
        assertEquals(42, result.loadedImageList.single().pid)
    }

    @Test
    fun `parses XML with prolog and leading xctrace diagnostics`() {
        val document =
            InstrumentsParser.processXCTraceOutput(
                "warning from xctrace\n<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<trace-toc><run number=\"1\"/></trace-toc>",
            )

        assertEquals("trace-toc", document.documentElement.tagName)
        val runNumber =
            document
                .getElementsByTagName("run")
                .item(0)
                .attributes
                .getNamedItem("number")
                .nodeValue
        assertEquals("1", runNumber)
    }

    @Test
    fun `parses XML without a prolog`() {
        val document = InstrumentsParser.processXCTraceOutput("<trace-toc/>")

        assertEquals("trace-toc", document.documentElement.tagName)
    }

    @Test
    fun `rejects document types and external entities`() {
        assertThrows<SAXParseException> {
            InstrumentsParser.processXCTraceOutput(
                """
                <!DOCTYPE trace-toc [<!ENTITY secret SYSTEM "file:///etc/passwd">]>
                <trace-toc>&secret;</trace-toc>
                """.trimIndent(),
            )
        }
    }
}
