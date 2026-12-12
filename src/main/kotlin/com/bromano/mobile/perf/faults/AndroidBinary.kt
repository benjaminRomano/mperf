package com.bromano.mobile.perf.faults

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import java.util.SortedSet
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal object AndroidBinary {
    /** Native hex and processed signed/unsigned decimal encode the same 64-bit address. */
    fun unsignedAddress(value: String): ULong =
        when {
            value.startsWith("0x") -> value.substring(2).toULong(16)
            value.startsWith("-") -> value.toLong().toULong()
            else -> value.toULong()
        }

    data class Region(
        val start: Long,
        val end: Long,
        val name: String,
        val address: Long = 0,
        val executable: Boolean = false,
        val profile: String? = null,
        val sourceProfile: String? = null,
    ) {
        fun range(): Map<String, Any> =
            buildMap {
                put("start", start)
                put("end", end)
                put("name", name)
                if (profile != null) put("profile", profile)
                if (sourceProfile != null) put("sourceProfile", sourceProfile)
            }
    }

    data class Elf(
        val segments: List<Region> = emptyList(),
        val sections: List<Region> = emptyList(),
        val identity: String? = null,
    )

    private class Bytes(
        val data: ByteArray,
    ) {
        private val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        fun bounds(
            at: Long,
            length: Long,
        ) {
            require(at >= 0 && length >= 0 && at <= data.size.toLong() - length) { "Binary range outside file" }
        }

        fun u16(at: Long): Int {
            bounds(at, 2)
            return buffer.getShort(at.toInt()).toInt() and 65535
        }

        fun u32(at: Long): Long {
            bounds(at, 4)
            return buffer.getInt(at.toInt()).toLong() and 0xffffffffL
        }

        fun u64(at: Long): Long {
            bounds(at, 8)
            return buffer.getLong(at.toInt()).also { require(it >= 0) }
        }
    }

    fun elf(
        data: ByteArray,
        onFunction: ((Region) -> Unit)? = null,
    ): Elf =
        runCatching {
            if (data.size < 64 || !data.copyOfRange(0, 4).contentEquals(byteArrayOf(127, 69, 76, 70)) || data[5] != 1.toByte()) return Elf()
            val b = Bytes(data)
            val wide = data[4] == 2.toByte()
            require(wide || data[4] == 1.toByte())
            val ph = if (wide) b.u64(32) else b.u32(28)
            val sh = if (wide) b.u64(40) else b.u32(32)
            val sizes = if (wide) 54L else 42L
            val phSize = b.u16(sizes)
            val phCount = b.u16(sizes + 2)
            val shSize = b.u16(sizes + 4)
            val shCount = b.u16(sizes + 6)
            val namesIndex = b.u16(sizes + 8)
            require(phCount == 0 || phSize >= if (wide) 56 else 32)
            require(shCount == 0 || shSize >= if (wide) 64 else 40)
            b.bounds(ph, phCount.toLong() * phSize)
            b.bounds(sh, shCount.toLong() * shSize)
            val ids = mutableSetOf<String>()

            fun notes(
                offset: Long,
                size: Long,
            ) {
                var at = offset
                val end = offset + size
                while (at <= end - 12) {
                    val nameSize = b.u32(at)
                    val length = b.u32(at + 4)
                    val payload = at + 12 + ((nameSize + 3) and -4L)
                    if (payload > end - length) return
                    if (nameSize == 4L && b.u32(at + 8) == 3L && b.u32(at + 12) == 0x00554e47L && length in 1..128) {
                        val id = HexFormat.of().formatHex(data, payload.toInt(), (payload + length).toInt())
                        ids += "${data[4]}:${b.u16(18)}:$id"
                    }
                    at = payload + ((length + 3) and -4L)
                }
            }

            val segments =
                (0 until phCount).mapNotNull { i ->
                    val at = ph + i * phSize
                    val offset = if (wide) b.u64(at + 8) else b.u32(at + 4)
                    val address = if (wide) b.u64(at + 16) else b.u32(at + 8)
                    val size = if (wide) b.u64(at + 32) else b.u32(at + 16)
                    if (size == 0L || offset > data.size.toLong() - size) return@mapNotNull null
                    if (b.u32(at) == 4L) notes(offset, size)
                    if (b.u32(at) != 1L) return@mapNotNull null
                    val flags = b.u32(at + if (wide) 4 else 24)
                    Region(offset, offset + size, "PT_LOAD", address, executable = flags and 1L != 0L)
                }
            if (shCount == 0 || namesIndex >= shCount) return Elf(segments, identity = ids.singleOrNull())

            fun field(
                at: Long,
                index: Int,
            ): Long =
                if (index < 2) {
                    b.u32(at + index * 4)
                } else if (wide) {
                    b.u64(at + 8 + (index - 2) * 8)
                } else {
                    b.u32(at + index * 4)
                }

            fun name(
                table: Long,
                size: Long,
                index: Long,
            ): String? {
                if (index >= size || table > data.size - size) return null
                val start = (table + index).toInt()
                val end = (start until (table + size).toInt()).firstOrNull { data[it] == 0.toByte() } ?: return null
                return String(data, start, end - start, Charsets.UTF_8)
            }
            val namesHeader = sh + namesIndex * shSize
            val namesAt = field(namesHeader, 4)
            val namesSize = field(namesHeader, 5)
            b.bounds(namesAt, namesSize)
            val sections =
                (0 until shCount).map { i ->
                    val at = sh + i * shSize
                    val nameIndex = field(at, 0)
                    val kind = field(at, 1)
                    val flags = field(at, 2)
                    val address = field(at, 3)
                    val offset = field(at, 4)
                    val size = field(at, 5)
                    if ((flags and 2) == 0L ||
                        kind == 8L ||
                        size == 0L ||
                        offset > data.size.toLong() - size
                    ) {
                        return@map null
                    }
                    if (kind == 7L) notes(offset, size)
                    val label = name(namesAt, namesSize, nameIndex) ?: return@map null
                    Region(offset, offset + size, label, address, flags and 4L != 0L)
                }
            val elf = Elf(segments, sections.filterNotNull(), ids.singleOrNull())
            if (onFunction == null || b.u16(16) !in 2..3) return elf

            // Symbol values in ET_EXEC and ET_DYN are virtual addresses. Only sized STT_FUNC
            // records contained in their own executable section can identify stored instructions.
            val arm = b.u16(18) == 40
            val width = if (wide) 24L else 16L
            for (i in sections.indices) {
                val header = sh + i * shSize
                val kind = field(header, 1)
                if (kind != 2L && kind != 11L) continue // SHT_SYMTAB and SHT_DYNSYM
                val entrySize = if (wide) b.u64(header + 56) else b.u32(header + 36)
                val start = field(header, 4)
                val size = field(header, 5)
                val link = b.u32(header + if (wide) 40 else 24)
                if (entrySize != width || link >= shCount || size % width != 0L || start > data.size - size) continue
                val strings = sh + link * shSize
                if (field(strings, 1) != 3L) continue
                val names = field(strings, 4)
                val length = field(strings, 5)
                for (at in start until start + size step width) {
                    val info = data[at.toInt() + if (wide) 4 else 12].toInt()
                    if (info and 15 != 2) continue
                    val index = b.u16(at + if (wide) 6 else 14)
                    val section = sections.getOrNull(index)?.takeIf { it.executable } ?: continue
                    val value = if (wide) b.u64(at + 8) else b.u32(at + 4)
                    val bytes = if (wide) b.u64(at + 16) else b.u32(at + 8)
                    val address = if (arm) value and -2L else value
                    val delta = address - section.address
                    if (bytes == 0L || delta < 0 || delta > section.end - section.start - bytes) continue
                    val label = name(names, length, b.u32(at))?.takeIf { it.isNotBlank() } ?: continue
                    val offset = section.start + delta
                    onFunction(Region(offset, offset + bytes, label, address, executable = true))
                }
            }
            elf
        }.getOrDefault(Elf())

    private data class Dex(
        val methods: List<Region> = emptyList(),
        val sections: List<Region> = emptyList(),
        val references: Map<Long, String> = emptyMap(),
        val profiles: Map<Int, String> = emptyMap(),
    )

    fun dexMethods(data: ByteArray): List<Region> = dex(data).methods

    fun dexProfiles(
        data: ByteArray,
        indices: Set<Int>,
    ): Map<Int, String> = dex(data, requested = indices).profiles

    private fun dex(
        data: ByteArray,
        offsets: SortedSet<Long> = sortedSetOf(),
        requested: Set<Int>? = null,
        mapping: R8Mapping.Match? = null,
    ): Dex =
        runCatching {
            require(
                data.size >= 112 &&
                    String(data, 0, 4, Charsets.US_ASCII) == "dex\n" &&
                    String(data, 4, 4, Charsets.US_ASCII) in listOf("035\u0000", "037\u0000", "038\u0000", "039\u0000", "040\u0000"),
            )
            val b = Bytes(data)
            require(b.u32(32) == data.size.toLong() && b.u32(36) == 112L && b.u32(40) == 0x12345678L)
            val dataSize = b.u32(104)
            val dataStart = b.u32(108)
            val dataEnd = dataStart + dataSize
            require(dataSize > 0 && dataStart >= 112 && dataStart % 4 == 0L && dataEnd <= data.size)
            val tables = mutableListOf<Pair<Long, Long>>()

            fun table(
                at: Long,
                width: Int,
            ): Pair<Long, Long> {
                val count = b.u32(at)
                val offset = b.u32(at + 4)
                if (count == 0L) {
                    require(offset == 0L)
                    return 0L to 0L
                }
                val end = offset + count * width
                require(
                    count <= 2_000_000 &&
                        offset >= 112 &&
                        offset % 4 == 0L &&
                        end <= dataStart &&
                        tables.none { offset < it.second && it.first < end },
                ) { "Invalid DEX table" }
                tables += offset to end
                return count to offset
            }

            fun uleb(at: Long): Pair<Long, Long> {
                require(at in dataStart until dataEnd)
                var cursor = at
                var value = 0L
                for (shift in 0..28 step 7) {
                    require(cursor < dataEnd)
                    val byte = data[cursor++.toInt()].toInt() and 255
                    require(shift != 28 || byte <= 15)
                    value = value or ((byte and 127).toLong() shl shift)
                    if ((byte and 128) == 0) return value to cursor
                }
                error("Invalid ULEB128")
            }
            val (stringCount, stringsAt) = table(56, 4)
            val (typeCount, typesAt) = table(64, 4)
            val (protoCount, protosAt) = table(72, 12)
            val (fieldCount, fieldsAt) = table(80, 8)
            val (methodCount, methodsAt) = table(88, 8)
            val (classCount, classesAt) = table(96, 32)
            val strings = mutableMapOf<Long, String>()

            fun string(index: Long): String =
                strings.getOrPut(index) {
                    require(index < stringCount)
                    val (length, start) = uleb(b.u32(stringsAt + index * 4))
                    var cursor = start.toInt()
                    val chars = StringBuilder()

                    fun next(): Int {
                        require(cursor < dataEnd)
                        return data[cursor++].toInt() and 255
                    }
                    while (true) {
                        val first = next()
                        if (first == 0) break
                        val unit =
                            when {
                                first in 1..127 -> first
                                first in 192..223 -> {
                                    val second = next()
                                    require((second and 192) == 128)
                                    val value = ((first and 31) shl 6) or (second and 63)
                                    require(value == 0 || value >= 128)
                                    value
                                }
                                first in 224..239 -> {
                                    val second = next()
                                    val third = next()
                                    require((second and 192) == 128 && (third and 192) == 128)
                                    val value = ((first and 15) shl 12) or ((second and 63) shl 6) or (third and 63)
                                    require(value >= 2048)
                                    value
                                }
                                else -> error("Invalid modified UTF-8")
                            }
                        chars.append(unit.toChar())
                    }
                    require(chars.length.toLong() == length)
                    chars.toString()
                }

            fun descriptor(index: Long): String {
                require(index in 0 until typeCount)
                return string(b.u32(typesAt + index * 4))
            }

            fun type(index: Long): String {
                val name = descriptor(index).removeSurrounding("L", ";").replace('/', '.')
                return mapping?.names?.owner(name) ?: name
            }

            val prototypes = mutableMapOf<Int, String>()

            fun profile(at: Long): String {
                val index = b.u16(at + 2)
                val prototype =
                    prototypes.getOrPut(index) {
                        require(index < protoCount)
                        val proto = protosAt + index * 12
                        val parameters = b.u32(proto + 8)
                        buildString {
                            append('(')
                            if (parameters != 0L) {
                                require(parameters in dataStart until dataEnd && parameters % 4 == 0L)
                                val count = b.u32(parameters)
                                require(count <= 65535 && parameters + 4 + count * 2 <= dataEnd)
                                for (i in 0 until count) append(descriptor(b.u16(parameters + 4 + i * 2).toLong()))
                            }
                            append(')')
                            append(descriptor(b.u32(proto + 4)))
                        }
                    }
                return descriptor(b.u16(at).toLong()) + "->" + string(b.u32(at + 4)) + prototype
            }

            if (requested != null) {
                return@runCatching Dex(
                    profiles =
                        requested.associateWith {
                            require(it in 0 until methodCount)
                            profile(methodsAt + it * 8L)
                        },
                )
            }

            fun member(at: Long): String {
                if (mapping?.names != null && at in methodsAt until methodsAt + 8 * methodCount) {
                    mapping.names.method(profile(at))?.let { return it }
                }
                return type(b.u16(at).toLong()) + "." + string(b.u32(at + 4))
            }

            // Resolve only the records touched by these faults. A referenced method may have no body here.
            val references = mutableMapOf<Long, String>()
            for (offset in offsets) {
                val name =
                    when (offset) {
                        in typesAt until typesAt + 4 * typeCount -> type((offset - typesAt) / 4)
                        in fieldsAt until fieldsAt + 8 * fieldCount -> member(fieldsAt + (offset - fieldsAt) / 8 * 8)
                        in methodsAt until methodsAt + 8 * methodCount -> member(methodsAt + (offset - methodsAt) / 8 * 8)
                        in classesAt until classesAt + 32 * classCount -> type(b.u32(classesAt + (offset - classesAt) / 32 * 32))
                        else -> continue
                    }
                references[offset] = name
            }
            val result = mutableListOf<Region>()
            for (i in 0 until classCount) {
                val owner = b.u32(classesAt + i * 32)
                require(owner < typeCount)
                val classData = b.u32(classesAt + i * 32 + 24)
                if (classData == 0L) continue
                var cursor = classData

                fun read(): Long {
                    val pair = uleb(cursor)
                    cursor = pair.second
                    return pair.first
                }
                val counts = List(4) { read() }
                require(counts.sum() <= data.size)
                for (count in counts.take(2)) {
                    var field = 0L
                    for (ordinal in 0 until count) {
                        val delta = read()
                        field += delta
                        read()
                        require(field < fieldCount && (ordinal == 0L || delta > 0) && b.u16(fieldsAt + field * 8).toLong() == owner)
                    }
                }
                for (count in counts.drop(2)) {
                    var method = 0L
                    for (ordinal in 0 until count) {
                        val delta = read()
                        method += delta
                        read()
                        val code = read()
                        require(method < methodCount && (ordinal == 0L || delta > 0))
                        val at = methodsAt + method * 8
                        val klass = b.u16(at).toLong()
                        val proto = b.u16(at + 2).toLong()
                        val name = b.u32(at + 4)
                        require(klass == owner && proto < protoCount && name < stringCount)
                        if (code == 0L) continue
                        val instructions = code + 16
                        require(code >= dataStart && instructions <= dataEnd && code % 4 == 0L)
                        val end = instructions + 2 * b.u32(code + 12)
                        require(end <= dataEnd)
                        if (end > instructions) {
                            val runtime = profile(at)
                            result +=
                                Region(instructions, end, member(at), profile = runtime, sourceProfile = mapping?.sourceProfile(runtime))
                        }
                    }
                }
                for (offset in offsets.subSet(classData, cursor)) references[offset] = type(owner)
            }
            Dex(result, dexSections(b, data.size.toLong()), references)
        }.getOrDefault(Dex())

    // The DEX map locates groups of items. Only a parsed instruction range identifies a method body.
    private fun dexSections(
        b: Bytes,
        fileSize: Long,
    ): List<Region> {
        val at = b.u32(52)
        if (at == 0L) return emptyList()
        val count = b.u32(at)
        require(count in 1..128 && at + 4 + count * 12 <= fileSize)
        val entries = List(count.toInt()) { at + 4 + it * 12 }
        return entries.mapIndexedNotNull { index, item ->
            val start = b.u32(item + 8)
            val end = entries.getOrNull(index + 1)?.let { b.u32(it + 8) } ?: fileSize
            require(start < end && end <= fileSize)
            val kind =
                when (b.u16(item)) {
                    0 -> "header"
                    1 -> "string IDs"
                    2 -> "type IDs"
                    3 -> "prototypes"
                    4 -> "field IDs"
                    5 -> "method IDs"
                    6 -> "class definitions"
                    0x1000 -> "map"
                    0x1001 -> "type lists"
                    0x1002, 0x1003, 0x2004, 0x2006 -> "annotations"
                    0x2000 -> "class data"
                    0x2001 -> "code items"
                    0x2002 -> "strings"
                    0x2003 -> "debug info"
                    0x2005 -> "encoded arrays"
                    else -> return@mapIndexedNotNull null
                }
            Region(start, end, "DEX $kind")
        }
    }

    fun enrich(
        output: Path,
        artifacts: Map<String, Path>,
        entries: Map<String, List<ArchiveEntry>>,
        faults: List<Map<String, Any?>>,
        pageSize: Long,
        mapping: R8Mapping? = null,
        symbols: AndroidNativeSymbols? = null,
    ): List<String> {
        val warnings = mutableListOf<String>()

        fun nativeImage(
            bytes: ByteArray,
            index: (Region) -> Unit,
        ): Elf = elf(bytes, index).also { symbols?.index(it, index) }
        val oat = AndroidOat.load(output, artifacts, warnings, mapping)
        val details = mutableListOf<Map<String, Any?>>()
        // Reuse the verified VDEX ranges, ZIP directory and mapped events from processing.
        // Release each binary's method index before reading the next binary.
        for ((remote, rows) in faults.groupBy { it["file_name"] as? String }) {
            if (remote == null) continue
            val local = artifacts[remote] ?: continue
            val offsets = rows.mapNotNullTo(sortedSetOf()) { it["offset"] as? Long }
            if (offsets.isEmpty()) continue
            val pages = offsets.mapTo(mutableSetOf()) { it / pageSize }
            val data = Files.readAllBytes(local)
            val sections = mutableListOf<Region>()
            val references = mutableMapOf<Long, String>()
            val methods = mutableMapOf<Long, MutableList<Region>>()
            val headers = mutableMapOf<Long, MutableList<Region>>()

            fun index(
                target: MutableMap<Long, MutableList<Region>>,
                range: Region,
            ) {
                for (page in range.start / pageSize..(range.end - 1) / pageSize) {
                    if (page in pages) target.getOrPut(page, ::mutableListOf).add(range)
                }
            }

            val archive = entries[remote]
            if (archive == null) {
                // OAT code must come from the hash-bound device dump, never generic ELF symbols.
                val art = remote.endsWith(".odex") || remote.endsWith(".oat")
                val binary = if (art) elf(data) else nativeImage(data) { index(methods, it) }
                sections += binary.sections
            } else {
                for (entry in archive) {
                    if (!entry.name.endsWith(".dex") && !entry.name.endsWith(".so")) continue
                    if (entry.compression != "stored" && !entry.compression.endsWith("-standard")) continue
                    if (entry.compressedSize != entry.uncompressedSize || entry.uncompressedSize !in 1..256 * 1024 * 1024L) continue
                    if (entry.dataEnd > data.size ||
                        pages.none { it in entry.dataOffset / pageSize..(entry.dataEnd - 1) / pageSize }
                    ) {
                        continue
                    }
                    val base = entry.dataOffset

                    fun Region.inArchive(label: String = name) = copy(start = start + base, end = end + base, name = label)
                    if (entry.name.endsWith(".dex")) {
                        val relative = offsets.subSet(base, entry.dataEnd).mapTo(sortedSetOf()) { it - base }
                        val bytes = data.copyOfRange(base.toInt(), entry.dataEnd.toInt())
                        val dex = dex(bytes, relative, mapping = mapping?.forDex(remote, bytes, warnings))
                        for ((at, label) in dex.references) references[at + base] = "${entry.name}: $label"
                        sections += dex.sections.map { it.inArchive() }
                        for (method in dex.methods) {
                            val range = method.inArchive("${entry.name}: ${method.name}")
                            index(methods, range)
                            index(headers, Region(range.start - 16, range.start, range.name))
                        }
                    } else if (entry.name.endsWith(".so")) {
                        val library =
                            nativeImage(data.copyOfRange(base.toInt(), entry.dataEnd.toInt())) {
                                index(methods, it.inArchive("${entry.name}: ${it.name}"))
                            }
                        sections += library.sections.map { it.inArchive("${entry.name} ${it.name}") }
                    }
                }
            }

            val ranges = mutableMapOf<Long, List<Map<String, Any>>>()
            for (row in rows) {
                val offset = row["offset"] as? Long ?: continue
                val page = offset / pageSize
                val start = page * pageSize
                val section = sections.singleOrNull { offset in it.start until it.end }
                val payload = (row["zip_entry_name"] as? String)?.takeIf { it.endsWith(".dex") }
                val pageMethods = methods[page].orEmpty()
                val exact = pageMethods.filter { offset in it.start until it.end }
                val header = headers[page].orEmpty().filter { offset in it.start until it.end }
                val compiledPage = AndroidOat.at(oat[remote].orEmpty(), start, start + pageSize)
                val compiled = compiledPage.filter { offset in it.start until it.end }
                val attribution =
                    when {
                        compiled.isNotEmpty() -> "ART compiled code"
                        exact.any { it.executable } -> "ELF function"
                        exact.isNotEmpty() -> "DEX instructions"
                        header.isNotEmpty() -> "DEX code header · " + header.joinToString { it.name }
                        offset in references -> "DEX metadata · " + references.getValue(offset)
                        section?.executable == true -> "ELF executable section"
                        else -> null
                    }
                if (section == null && attribution == null && pageMethods.isEmpty() && compiledPage.isEmpty()) continue
                details +=
                    buildMap {
                        put("sequence", row["sequence"])
                        put("section", section?.name.orEmpty())
                        put("dex", compiled.map { it.dex }.distinct().singleOrNull() ?: payload.orEmpty())
                        put("is_code", section?.executable == true || compiled.isNotEmpty() || exact.isNotEmpty())
                        if (attribution != null) put("attribution", attribution)
                        if (exact.isNotEmpty()) put("methods", exact.map(Region::name).distinct())
                        put("page_methods", pageMethods.map(Region::name).distinct().sorted())
                        put("aot_methods", compiled.map { it.label })
                        put("aot_page_methods", compiledPage.map { it.label })
                        put(
                            "page_ranges",
                            ranges.getOrPut(page) {
                                (pageMethods + compiledPage.map { it.region() }).distinct().map { it.range() }
                            },
                        )
                    }
            }
        }
        Json.write(output.resolve("fault_details.json"), details.sortedBy { it["sequence"] as Int })
        return warnings
    }

    internal fun findSymbolizer(
        preferred: Path?,
        environment: Map<String, String> = System.getenv(),
        userDirectory: Path = Path.of(System.getProperty("user.home")),
    ): Path? {
        preferred?.takeIf(Files::isExecutable)?.let { return it }
        val ndks = mutableListOf<Path>()
        listOf("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT").mapNotNull(environment::get).map(Path::of).forEach(ndks::add)
        val sdks =
            listOfNotNull(environment["ANDROID_HOME"], environment["ANDROID_SDK_ROOT"]).map(Path::of) +
                listOf(userDirectory.resolve("Library/Android/sdk"), userDirectory.resolve("Android/Sdk"))
        for (sdk in sdks.distinct()) {
            val root = sdk.resolve("ndk")
            if (Files.isDirectory(root)) {
                Files.list(root).use { paths ->
                    paths.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).forEach(ndks::add)
                }
            }
        }
        for (ndk in ndks.distinct()) {
            val prebuilt = ndk.resolve("toolchains/llvm/prebuilt")
            if (Files.isDirectory(prebuilt)) {
                Files
                    .list(prebuilt)
                    .use { paths ->
                        paths
                            .map { it.resolve("bin/llvm-symbolizer") }
                            .filter(Files::isExecutable)
                            .findFirst()
                            .orElse(null)
                    }?.let { return it }
            }
        }
        return environment["PATH"]
            .orEmpty()
            .split(java.io.File.pathSeparator)
            .asSequence()
            .filter(String::isNotBlank)
            .map { Path.of(it, "llvm-symbolizer") }
            .firstOrNull(Files::isExecutable)
    }

    fun symbolize(
        output: Path,
        artifacts: Map<String, Path>,
        preferredExecutable: Path?,
        symbols: AndroidNativeSymbols? = null,
    ): List<String> {
        val warnings = mutableListOf<String>()
        val executable = findSymbolizer(preferredExecutable)
        val path = output.resolve("resolved_fault_callchains.csv")
        if (executable == null || !Files.isExecutable(executable) || !Files.exists(path)) return warnings
        val rows = Csv.read(path).map { it.toMutableMap() }
        rows
            .filter { it["frame_kind"] == "user" && it["file_name"] in artifacts && it["file_offset"].orEmpty().isNotBlank() }
            .groupBy { it.getValue("file_name") }
            .forEach { (remote, frames) ->
                try {
                    val local = artifacts.getValue(remote)
                    val binary = elf(Files.readAllBytes(local))
                    val segments = binary.segments
                    val addresses = linkedMapOf<Long, Long>()
                    frames.forEach { row ->
                        val offset = row.getValue("file_offset").toLong()
                        segments.find { offset in it.start until it.end }?.let { addresses[offset] = it.address + offset - it.start }
                    }
                    if (addresses.isEmpty()) return@forEach
                    val process =
                        ProcessBuilder(
                            executable.toString(),
                            "--obj",
                            (symbols?.file(binary) ?: local).toString(),
                            "--output-style=JSON",
                            "--no-inlines",
                            "--demangle",
                        ).start()
                    var stdout = ""
                    var stderr = ""
                    val reader = thread(isDaemon = true) { stdout = process.inputStream.bufferedReader().readText() }
                    val errors = thread(isDaemon = true) { stderr = process.errorStream.bufferedReader().readText() }
                    try {
                        process.outputStream.bufferedWriter().use { writer ->
                            addresses.values.forEach { writer.write("0x${it.toString(16)}\n") }
                        }
                        check(process.waitFor(60, TimeUnit.SECONDS)) { "Symbolizer timed out" }
                        reader.join(5_000)
                        errors.join(5_000)
                        check(process.exitValue() == 0) { "Symbolizer failed: $stderr" }
                        val values =
                            stdout
                                .lineSequence()
                                .filter(String::isNotBlank)
                                .map { Json.mapper.readTree(it) }
                                .toList()
                        require(values.size == addresses.size) { "Symbolizer output count differs from submitted addresses" }
                        val labels =
                            addresses.keys
                                .zip(values)
                                .mapNotNull { (offset, value) ->
                                    value
                                        .path(
                                            "Symbol",
                                        ).firstOrNull()
                                        ?.path("FunctionName")
                                        ?.asText()
                                        ?.takeUnless { it.isBlank() || it == "??" }
                                        ?.let {
                                            offset to
                                                it
                                        }
                                }.toMap()
                        frames.forEach { row -> labels[row.getValue("file_offset").toLong()]?.let { row["label"] = it } }
                    } finally {
                        if (process.isAlive) process.destroyForcibly()
                    }
                } catch (error: Exception) {
                    warnings += "Native symbols unavailable for $remote; retaining file/offset frames: ${error.message}"
                }
            }
        if (rows.isNotEmpty()) Csv.write(path, rows.first().keys.toList(), rows)
        return warnings
    }
}
