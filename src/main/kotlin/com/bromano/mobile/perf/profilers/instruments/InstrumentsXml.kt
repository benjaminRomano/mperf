package com.bromano.mobile.perf.profilers.instruments

import java.nio.file.Files
import java.nio.file.Path
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/** Decode rows as they arrive. A later table can reuse IDs from any earlier row in the export. */
internal object InstrumentsXml {
    data class Binary(
        val name: String = "",
        val path: String = "",
        val uuid: String = "",
        val arch: String = "",
        val loadAddress: String = "",
    )

    class Source(
        val path: String = "",
        val line: Int = 0,
    )

    class Frame(
        val name: String,
        val address: String,
        val binary: Binary,
        val source: Source,
    )

    class Stack(
        val label: String = "",
        val frames: List<Frame> = emptyList(),
    )

    class ProcessInfo(
        val name: String,
        val pid: Long?,
    )

    data class ThreadInfo(
        val name: String,
        val tid: Long?,
        val process: ProcessInfo,
    )

    class Row(
        schema: String?,
        fields: Map<String, Any>,
    ) {
        val thread = fields["thread"] as? ThreadInfo
        val process = fields["process"] as? ProcessInfo ?: thread?.process
        val stack = (fields["tagged-backtrace"] ?: fields["backtrace"]) as? Stack
        val threadState = fields["thread-state"] as? String
        val sampleTimeNs = fields["sample-time"] as? Long
        val weightNs = fields["weight"] as? Long ?: 0L
        val startNs = fields["start-time"] as? Long
        val durationNs = fields["duration"] as? Long
        val appPeriod = fields["app-period"] as? String
        val vmOperation = fields["vm-op"] as? String
        val address = fields["address"] as? ULong
        val sizeBytes = fields["size-in-bytes"] as? Long

        // Xcode 27 can omit the schema on subsequent tables in a union export.
        val schema =
            schema ?: when {
                sampleTimeNs != null -> "time-profile"
                threadState != null && stack == null -> "thread-state"
                else -> null
            }
    }

    fun read(
        path: Path,
        consume: (Row) -> Unit,
    ) {
        val factory = XMLInputFactory.newFactory()
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        Files.newInputStream(path).use { input ->
            val xml = factory.createXMLStreamReader(input)
            try {
                Decoder(xml).read(consume)
            } finally {
                xml.close()
            }
        }
    }

    private class Decoder(
        private val xml: XMLStreamReader,
    ) {
        private val ids = mutableMapOf<String, MutableMap<String, Any?>>()

        private fun attr(name: String) = xml.getAttributeValue(null, name)

        fun read(consume: (Row) -> Unit) {
            var schema: String? = null
            while (xml.hasNext()) {
                when (xml.next()) {
                    XMLStreamConstants.DTD -> error("Document types are not supported in Instruments XML")
                    XMLStreamConstants.START_ELEMENT ->
                        when (xml.localName) {
                            "node" -> schema = null
                            "schema" -> {
                                schema = attr("name")
                                skip()
                            }
                            "row" -> consume(Row(schema, fields()))
                            "trace-query-result" -> Unit
                            else -> value(xml.localName)
                        }
                }
            }
        }

        private fun fields(): Map<String, Any> =
            buildMap {
                children { tag, value -> putIfAbsent(tag, value) }
            }

        private fun children(add: (String, Any) -> Unit) {
            while (xml.nextTag() == XMLStreamConstants.START_ELEMENT) {
                val tag = xml.localName
                value(tag)?.let { add(tag, it) }
            }
        }

        private fun value(tag: String): Any? {
            attr("ref")?.let { ref ->
                skip()
                val definitions = ids[tag]
                require(definitions != null && ref in definitions) { "Missing $tag reference $ref in xctrace XML" }
                return definitions[ref]
            }
            val id = attr("id")
            val value = decode(tag)
            if (id != null) ids.getOrPut(tag) { mutableMapOf() }[id] = value
            return value
        }

        private fun decode(tag: String): Any? {
            val label = attr("fmt").orEmpty()
            return when (tag) {
                "sample-time", "start-time", "duration", "weight", "size-in-bytes", "tid", "pid" ->
                    xml.elementText.trim().toLongOrNull()
                "address" -> xml.elementText.trim().toULongOrNull()
                "vm-op", "path", "app-period", "thread-state" -> {
                    val text = xml.elementText
                    label.ifEmpty { text }
                }
                "process" -> ProcessInfo(label, fields()["pid"] as? Long)
                "thread" -> {
                    val fields = fields()
                    ThreadInfo(label, fields["tid"] as? Long, fields["process"] as? ProcessInfo ?: ProcessInfo("", null))
                }
                "binary" -> {
                    val image =
                        Binary(
                            attr("name").orEmpty(),
                            Path.of(attr("path").orEmpty()).normalize().toString(),
                            attr("UUID").orEmpty(),
                            attr("arch").orEmpty(),
                            attr("load-addr").orEmpty(),
                        )
                    skip()
                    image
                }
                "source" -> {
                    val line = attr("line")?.toIntOrNull() ?: 0
                    Source(fields()["path"] as? String ?: "", line)
                }
                "frame" -> {
                    val name = attr("name").orEmpty()
                    val address = attr("addr").orEmpty()
                    val fields = fields()
                    Frame(name, address, fields["binary"] as? Binary ?: Binary(), fields["source"] as? Source ?: Source())
                }
                "backtrace", "tagged-backtrace" -> {
                    val frames = mutableListOf<Frame>()
                    children { _, child ->
                        when (child) {
                            is Stack -> frames.addAll(child.frames)
                            is Frame -> frames.add(child)
                        }
                    }
                    Stack(label, frames)
                }
                else -> {
                    skip()
                    null
                }
            }
        }

        private fun skip() {
            var depth = 1
            while (depth > 0) {
                when (xml.next()) {
                    XMLStreamConstants.START_ELEMENT -> depth++
                    XMLStreamConstants.END_ELEMENT -> depth--
                }
            }
        }
    }
}
