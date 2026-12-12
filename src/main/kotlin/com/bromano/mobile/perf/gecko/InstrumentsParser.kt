package com.bromano.mobile.perf.gecko

import com.bromano.mobile.perf.utils.Shell
import com.bromano.mobile.perf.utils.ShellCommandException
import com.bromano.mobile.perf.utils.ShellExecutor
import com.bromano.mobile.perf.utils.shellQuote
import com.bromano.mobile.perf.utils.withRetry
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

const val TIME_PROFILE_SCHEMA = "time-profile"
const val VIRTUAL_MEMORY_SCHEMA = "virtual-memory"
private const val THREAD_STATE_SCHEMA = "thread-state"
const val SYSCALL_SCHEMA = "syscall"

// SIGSEGV exit code. XCTrace can transiently fail with this exit code
private const val SIGSEGV_EXIT_CODE = 139
private const val XCTRACE_RETRY_DELAY_MS = 500L

/**
 * ThreadDescription contains a thread name and ID to identify
 * a given thread discovered in an Instruments document.
 */
data class ThreadDescription(
    val threadName: String,
    val tid: Int,
    val pid: Int,
) {
    override fun toString(): String = "$threadName (pid: $pid, tid: $tid)"
}

data class InstrumentsSettings(
    val highFrequency: Boolean,
    val waitingThreads: Boolean,
    val contextSwitches: Boolean,
    val kernelCallstacks: Boolean,
    val hasThreadStates: Boolean,
    val hasVirtualMemory: Boolean,
    val hasSyscalls: Boolean,
)

data class InstrumentsTraceData(
    val samples: List<InstrumentsSample>,
    val loadedImageList: List<Library>,
)

/**
 * InstrumentsSample represents a profile sample discovered in an
 * Instruments document. This contains information about the thread
 * being sampled, such as when it was sampled and a corresponding backtrace.
 */
data class InstrumentsSample(
    val thread: ThreadDescription,
    val sampleTime: Double,
    val weightMs: Double,
    val backtrace: List<SymbolEntry>,
) {
    override fun toString(): String =
        """
        |Time: $sampleTime
        |$thread:
        |${"\t"}${backtrace.reversed().joinToString("\n\t")}
        """.trimMargin()
}

/**
 * Library represents a loaded binary image. This can be the primary executable
 * or any number of shared libraries / frameworks that were part of the process'
 * address space.
 */
data class Library(
    val path: String,
    val uuid: String,
    val loadAddress: ULong,
    val arch: String,
    val pid: Int = -1,
)

/**
 * SymbolEntry represents a symbol, such as from a backtrace.
 */
data class SymbolEntry(
    val address: ULong,
    val name: String,
    val image: Library? = null,
) {
    override fun toString(): String = name
}

/**
 * Utilities for parsing Instruments files
 */
object InstrumentsParser {
    private val conversionSchemas =
        listOf(TIME_PROFILE_SCHEMA, THREAD_STATE_SCHEMA, VIRTUAL_MEMORY_SCHEMA, SYSCALL_SCHEMA)

    /**
     * Export and parse every table needed for Gecko conversion in one xctrace invocation.
     * A single union query avoids exporting the Time Profiler table once for samples and
     * again for loaded images.
     */
    fun loadTraceData(
        input: Path,
        runNum: Int = 1,
        processId: Long? = null,
    ): InstrumentsTraceData {
        val predicate = conversionSchemas.joinToString(" or ") { "@schema=\"$it\"" }
        return parseTraceData(queryXCTrace(input, "/trace-toc[1]/run[$runNum]/data[1]/table[$predicate]"), processId)
    }

    internal fun parseTraceData(
        document: Document,
        processId: Long? = null,
    ): InstrumentsTraceData {
        val libraries = mutableSetOf<Library>()
        val samples = mutableListOf<InstrumentsSample>()
        for (table in document.getElementsByTagName("node").asSequence()) {
            val schema = table.child("schema")?.attr("name") ?: continue
            if (schema !in conversionSchemas) continue
            // References are local to a result table. Index before filtering so a shared frame
            // can be defined in a row belonging to another process.
            val ids = mutableMapOf<String, Node>()
            for (node in (table as Element).getElementsByTagName("*").asSequence()) {
                node.attr("id")?.let { ids["${node.nodeName}:$it"] = node }
            }

            fun resolve(node: Node): Node {
                val ref = node.attr("ref") ?: return node
                return ids["${node.nodeName}:$ref"] ?: error("Missing ${node.nodeName} reference $ref")
            }

            fun Node.field(name: String) = child(name)?.let(::resolve)
            val timeTag = if (schema == TIME_PROFILE_SCHEMA) "sample-time" else "start-time"
            for (row in table.getElementsByTagName("row").asSequence()) {
                val thread = row.field("thread") ?: continue
                val process = row.field("process") ?: thread.field("process")
                val pid = process?.field("pid")?.textContent?.toIntOrNull() ?: -1
                if (processId != null && pid.toLong() != processId) continue
                val frames = mutableListOf<SymbolEntry>()
                if (schema == THREAD_STATE_SCHEMA) {
                    val state = row.field("thread-state") ?: continue
                    if (state.attr("fmt") != "Idle" && state.textContent != "Idle") continue
                } else {
                    // Older exports nest backtrace inside tagged-backtrace. Xcode 27 can
                    // place the frames directly inside tagged-backtrace and reuse it by ref.
                    val stack = row.field("tagged-backtrace") ?: row.field("backtrace") ?: continue
                    val trace = stack.field("backtrace") ?: stack
                    row.field("vm-op")?.attr("fmt")?.let { frames += SymbolEntry(VIRTUAL_MEMORY_ADDR, it) }
                    for (entry in trace.childNodes.asSequence()) {
                        if (entry.nodeName != "frame") continue
                        val frame = resolve(entry)
                        val image = frame.field("binary")?.library(pid)
                        frames += SymbolEntry(frame.address("addr") ?: ULong.MAX_VALUE, frame.attr("name") ?: "<unknown>", image)
                        image?.let(libraries::add)
                    }
                }
                val description =
                    ThreadDescription(
                        thread.attr("fmt") ?: "<unknown>",
                        thread.field("tid")?.textContent?.toIntOrNull() ?: -1,
                        pid,
                    )
                val time = row.field(timeTag)?.milliseconds() ?: error("Missing $timeTag in $schema row")
                samples += InstrumentsSample(description, time, row.field("weight")?.milliseconds() ?: 0.0, frames)
            }
        }
        return InstrumentsTraceData(samples, libraries.sortedBy { it.loadAddress })
    }

    private fun Node.library(pid: Int): Library? {
        val path = attr("path") ?: return null
        val uuid = attr("UUID") ?: return null
        val address = address("load-addr") ?: return null
        val arch = attr("arch") ?: return null
        return Library(path, uuid, address, arch, pid)
    }

    fun getInstrumentsSettings(
        input: Path,
        runNum: Int = 1,
    ): InstrumentsSettings {
        val run =
            queryXCTraceTOC(input)
                .getElementsByTagName("run")
                .asSequence()
                .firstOrNull { it.attr("number") == runNum.toString() } as? Element
                ?: error("Cannot find run $runNum in table of contents")
        val tables = run.getElementsByTagName("table").asSequence().groupBy { it.attr("schema") }

        fun enabled(option: String) = tables[TIME_PROFILE_SCHEMA].orEmpty().any { it.attr(option) == "1" }
        return InstrumentsSettings(
            enabled("high-frequency-sampling"),
            enabled("record-waiting-threads"),
            enabled("context-switch-sampling"),
            enabled("needs-kernel-callstack"),
            THREAD_STATE_SCHEMA in tables,
            VIRTUAL_MEMORY_SCHEMA in tables,
            SYSCALL_SCHEMA in tables,
        )
    }

    private fun Node.child(name: String): Node? = childNodes.asSequence().firstOrNull { it.nodeName == name }

    private fun Node.attr(name: String): String? = attributes?.getNamedItem(name)?.nodeValue

    private fun Node.address(name: String): ULong? = attr(name)?.removePrefix("0x")?.toULongOrNull(16)

    private fun Node.milliseconds(): Double? = textContent.toDoubleOrNull()?.let { it / 1000.0 / 1000.0 }

    private fun NodeList.asSequence(): Sequence<Node> {
        var index = 0
        return generateSequence { item(index++) }
    }

    /**
     * Run a xpath query against a xctrace file and return an XML Document
     */
    private fun queryXCTrace(
        input: Path,
        xpath: String,
    ): Document = processXCTraceOutput(exportXCTraceXml(input, "--xpath", xpath))

    /**
     * Get the Table of Contents
     *
     * Note: It doesn't seem possible to use `--xpath` to query the TOC
     */
    private fun queryXCTraceTOC(input: Path): Document = processXCTraceOutput(exportXCTraceXml(input, "--toc"))

    internal fun exportXCTraceXml(
        input: Path,
        selector: String,
        selectorValue: String? = null,
        shell: Shell = ShellExecutor(),
        temporaryFile: () -> Path = { Files.createTempFile("mperf-xctrace-export-", ".xml") },
    ): String {
        require(
            (selector == "--toc" && selectorValue == null) ||
                (selector == "--xpath" && selectorValue != null),
        ) { "xctrace export requires --toc or --xpath with an expression" }

        val output = temporaryFile()
        return try {
            withRetry(
                delayMillis = XCTRACE_RETRY_DELAY_MS,
                shouldRetry = { (it as? ShellCommandException)?.exitCode == SIGSEGV_EXIT_CODE },
            ) {
                Files.deleteIfExists(output)
                val command =
                    buildList {
                        addAll(listOf("xcrun", "xctrace", "export", "--input", input.toString(), selector))
                        selectorValue?.let(::add)
                        addAll(listOf("--output", output.toString()))
                    }.joinToString(" ") { shellQuote(it) }
                shell.runCommand(
                    command,
                    redirectOutput = ProcessBuilder.Redirect.PIPE,
                    redirectError = ProcessBuilder.Redirect.PIPE,
                    shell = true,
                )
            }
            require(Files.isRegularFile(output)) { "xctrace did not create XML output at $output" }
            Files.readString(output)
        } finally {
            Files.deleteIfExists(output)
        }
    }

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
