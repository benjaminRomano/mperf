package com.bromano.mobile.perf.faults

import java.nio.file.Files
import java.nio.file.Path

/** Reverse only unambiguous class and method identities. Fault offsets supply no inline line number. */
internal class R8Mapping(
    path: Path,
    private val packageName: String,
) {
    private val classes = mutableMapOf<String, String>()
    private val members = mutableMapOf<String, String>()
    private var mapId: String? = null

    init {
        // Method prototypes can mention classes declared later in the file.
        val renamed = mutableMapOf<String, String>()
        Files.newBufferedReader(path).useLines { lines ->
            for (line in lines) {
                if (line.startsWith("# pg_map_id: ")) mapId = line.substringAfter(": ").trim()
                if (line.startsWith('#') || !line.endsWith(':') || " -> " !in line) continue
                val source = line.substringBefore(" -> ")
                val target = line.substringAfter(" -> ").dropLast(1)
                renamed[source] = target
                classes.record(target, source)
            }
        }
        require(renamed.isNotEmpty()) { "No class mappings in $path" }

        fun descriptor(type: String): String {
            val base = type.substringBefore('[')
            val dimensions = (type.length - base.length) / 2
            return "[".repeat(dimensions) + (primitives[base] ?: "L${(renamed[base] ?: base).replace('.', '/')};")
        }

        var owner = ""
        var pending: MatchResult? = null

        fun emit(residual: String? = null) {
            val match = pending ?: return
            pending = null
            val (returns, method, args, name) = match.destructured
            if ('.' in method) return
            val parameters = args.split(',').filter(String::isNotBlank).joinToString("") { descriptor(it.trim()) }
            val signature = residual ?: "($parameters)${descriptor(returns)}"
            members.record("${descriptor(owner)}->$name$signature", "$owner.$method($args)")
        }
        Files.newBufferedReader(path).useLines { lines ->
            for (line in lines) {
                if (line.trimStart().startsWith('#')) {
                    if ("com.android.tools.r8.residualsignature" in line) {
                        emit(signature.find(line)?.groupValues?.get(1))
                    }
                    continue
                }
                emit()
                if (line.endsWith(':')) {
                    owner = line.substringBefore(" -> ")
                } else if (owner in renamed && '(' in line) {
                    pending = method.matchEntire(line.trim())
                }
            }
            emit()
        }
    }

    private fun MutableMap<String, String>.record(
        key: String,
        value: String,
    ) {
        val previous = put(key, value)
        if (previous != null && previous != value) put(key, "")
    }

    fun owner(name: String): String = classes[name]?.takeIf(String::isNotEmpty) ?: name

    fun method(profile: String): String? = members[profile]?.takeIf(String::isNotEmpty)

    fun forDex(
        remote: String,
        data: ByteArray,
        warnings: MutableList<String>,
    ): R8Mapping? {
        if (!androidAppOwned(remote, packageName)) return null
        val ids = mutableSetOf<String>()
        for (i in 0 until data.size - 5) {
            if (data[i] != 126.toByte() || String(data, i, 5, Charsets.US_ASCII) != "~~R8{") continue
            val marker = String(data, i, minOf(4096, data.size - i), Charsets.US_ASCII).substringBefore('}')
            markerId.find(marker)?.let { ids += it.groupValues[1] }
        }
        if (mapId != null && ids.isNotEmpty()) {
            if (ids.singleOrNull() == mapId) return this
            warnings += "Ignored R8 mapping for $remote because the DEX map ID differs."
            return null
        }
        val warning = "R8 map ID unavailable for $remote. Names use the supplied mapping and exact descriptors."
        if (warning !in warnings) warnings += warning
        return this
    }

    private companion object {
        val method = Regex("""(?:\d+:\d+:)?(\S+) (\S+?)\(([^)]*)\)(?::\d+(?::\d+)?)? -> (\S+)""")
        val signature = Regex(""""signature"\s*:\s*"([^"]+)"""")
        val markerId = Regex(""""pg-map-id"\s*:\s*"([^"]+)"""")
        val primitives =
            mapOf(
                "void" to "V",
                "int" to "I",
                "boolean" to "Z",
                "byte" to "B",
                "short" to "S",
                "char" to "C",
                "float" to "F",
                "double" to "D",
                "long" to "J",
            )
    }
}
