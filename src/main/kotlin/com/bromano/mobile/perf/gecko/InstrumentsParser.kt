package com.bromano.mobile.perf.gecko

import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml
import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Binary
import com.bromano.mobile.perf.utils.XcTrace
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class ThreadDescription(
    val threadName: String,
    val tid: Int,
    val pid: Int,
)

data class InstrumentsSettings(
    val highFrequency: Boolean,
    val hasThreadStates: Boolean,
)

data class InstrumentsTraceData(
    val samples: List<InstrumentsSample>,
    val loadedImageList: List<Library>,
)

data class InstrumentsSample(
    val thread: ThreadDescription,
    val sampleTime: Double,
    val weightMs: Double,
    val backtrace: List<SymbolEntry>,
)

data class Library(
    val path: String,
    val uuid: String,
    val loadAddress: ULong,
    val arch: String,
    val pid: Int,
)

data class SymbolEntry(
    val address: ULong,
    val name: String,
    val image: Library? = null,
)

object InstrumentsParser {
    private val schemas = setOf("time-profile", "thread-state", "virtual-memory", "syscall")

    fun loadTraceData(
        input: Path,
        runNum: Int = 1,
        processId: Long? = null,
    ): InstrumentsTraceData {
        val predicate = schemas.joinToString(" or ") { "@schema=\"$it\"" }
        return XcTrace.withExport(input, "/trace-toc[1]/run[$runNum]/data[1]/table[$predicate]") {
            parseTraceData(it, processId)
        }
    }

    internal fun parseTraceData(
        path: Path,
        processId: Long? = null,
    ): InstrumentsTraceData {
        val samples = mutableListOf<InstrumentsSample>()
        val libraries = mutableSetOf<Library>()
        forEachSample(path, processId) { sample ->
            samples += sample
            sample.backtrace.mapNotNullTo(libraries) { it.image }
        }
        return InstrumentsTraceData(samples, libraries.sortedBy { it.loadAddress })
    }

    internal fun forEachSample(
        path: Path,
        processId: Long?,
        consume: (InstrumentsSample) -> Unit,
    ) {
        var cpuRows = 0
        var decodedCpu = false
        InstrumentsXml.read(path) { row ->
            if (row.schema != null && row.schema !in schemas) return@read
            val pid = row.process?.pid
            if (processId != null && pid != processId) return@read
            val cpu = row.schema == "time-profile"
            if (cpu) cpuRows++
            val thread = row.thread ?: return@read
            val id = pid?.toInt() ?: -1
            val frames = mutableListOf<SymbolEntry>()
            if (row.schema == "thread-state") {
                if (row.threadState != "Idle") return@read
            } else {
                val stack = row.stack ?: return@read
                if (cpu && stack.frames.isEmpty()) return@read
                if (cpu) decodedCpu = true
                row.vmOperation?.let { frames += SymbolEntry(VIRTUAL_MEMORY_ADDR, it) }
                for (frame in stack.frames) {
                    val address = frame.address.removePrefix("0x").toULongOrNull(16) ?: ULong.MAX_VALUE
                    frames += SymbolEntry(address, frame.name.ifEmpty { "<unknown>" }, frame.binary.library(id))
                }
            }
            val time = if (cpu) row.sampleTimeNs else row.startNs
            requireNotNull(time) { "Missing timestamp in Instruments row" }
            consume(
                InstrumentsSample(
                    ThreadDescription(thread.name.ifEmpty { "<unknown>" }, thread.tid?.toInt() ?: -1, id),
                    time.milliseconds(),
                    row.weightNs.milliseconds(),
                    frames,
                ),
            )
        }
        require(cpuRows == 0 || decodedCpu) {
            "No usable stack frames in Time Profiler data (rows read = $cpuRows). Check stack recording and the xctrace XML format."
        }
    }

    // Keep the original nanosecond to microsecond to millisecond rounding in saved profiles.
    private fun Long.milliseconds() = this / 1000.0 / 1000.0

    private fun Binary.library(pid: Int): Library? {
        if (path.isEmpty() || uuid.isEmpty() || arch.isEmpty()) return null
        val address = loadAddress.removePrefix("0x").toULongOrNull(16) ?: return null
        return Library(path, uuid, address, arch, pid)
    }

    fun getInstrumentsSettings(
        input: Path,
        runNum: Int = 1,
    ): InstrumentsSettings {
        val runs = queryXCTraceTOC(input).getElementsByTagName("run")
        val run =
            (0 until runs.length)
                .asSequence()
                .map { runs.item(it) as Element }
                .firstOrNull { it.getAttribute("number") == runNum.toString() }
                ?: error("Cannot find run $runNum in table of contents")
        val tables = run.getElementsByTagName("table")
        var highFrequency = false
        var threadStates = false
        for (i in 0 until tables.length) {
            val table = tables.item(i) as Element
            when (table.getAttribute("schema")) {
                "time-profile" -> if (table.getAttribute("high-frequency-sampling") == "1") highFrequency = true
                "thread-state" -> threadStates = true
            }
        }
        return InstrumentsSettings(highFrequency, threadStates)
    }

    internal fun queryXCTraceTOC(input: Path): Document = XcTrace.withExport(input) { processXCTraceOutput(Files.readString(it)) }

    internal fun processXCTraceOutput(xmlStr: String): Document {
        require(xmlStr.isNotBlank()) { "xctrace returned empty XML output" }
        val xmlStart = xmlStr.indexOf('<')
        require(xmlStart >= 0) { "xctrace output did not contain XML" }

        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        factory.isXIncludeAware = false
        factory.isExpandEntityReferences = false

        return factory
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xmlStr.substring(xmlStart))))
    }
}
