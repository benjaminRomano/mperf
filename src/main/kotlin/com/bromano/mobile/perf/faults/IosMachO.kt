package com.bromano.mobile.perf.faults

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.NavigableMap
import java.util.TreeMap
import java.util.UUID

/** Attribution requires the recorded UUID and load address, never just a matching file name. */
internal object IosMachO {
    const val SYSTEM_PAGE_SYMBOL_LIMIT = 32

    data class Section(
        val name: String,
        val address: Long,
        val size: Long,
        val offset: Long?,
        val code: Boolean,
    )

    data class Segment(
        val name: String,
        val address: Long,
        val size: Long,
        val offset: Long,
        val fileSize: Long,
    )

    data class Image(
        val uuid: String,
        val base: Long,
        val sections: List<Section>,
        val segments: List<Segment>,
        val code: NavigableMap<Long, out List<String>>,
    ) {
        // Local symbols can repeat outside the faulted pages. Aliases at one start are unambiguous.
        val ambiguousNames by lazy {
            val starts = mutableMapOf<String, Long>()
            buildSet {
                for ((offset, names) in code) {
                    for (name in names) {
                        val key = name.removePrefix("_")
                        val previous = starts.putIfAbsent(key, offset)
                        if (previous != null && previous != offset) add(key)
                    }
                }
            }
        }
    }

    data class Binary(
        val name: String = "",
        val path: String = "",
        val uuid: String = "",
        val arch: String = "",
        val loadAddress: String = "",
    )

    fun parse(
        data: ByteArray,
        arch: String,
        symbolsFor: Image? = null,
    ): Image? =
        try {
            parseChecked(data, arch, symbolsFor)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }

    private fun parseChecked(
        data: ByteArray,
        arch: String,
        symbolsFor: Image?,
    ): Image? {
        val cpu =
            when (arch) {
                "arm64", "arm64e" -> 0x100000c
                "x86_64" -> 0x1000007
                else -> return null
            }
        if (data.size < 32) return null
        val big = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        var start = 0
        var end = data.size
        if (big.getInt(0) in setOf(0xcafebabe.toInt(), 0xcafebabf.toInt())) {
            val wide = big.getInt(0) == 0xcafebabf.toInt()
            val count = big.getInt(4)
            val width = if (wide) 32 else 20
            require(count in 1..64 && 8 + count * width <= data.size)
            val candidates = (0 until count).filter { big.getInt(8 + it * width) == cpu }
            require(candidates.size == 1)
            val cursor = 8 + candidates.single() * width
            val offset = if (wide) big.getLong(cursor + 8) else big.getInt(cursor + 8).toLong() and 0xffffffffL
            val size = if (wide) big.getLong(cursor + 16) else big.getInt(cursor + 12).toLong() and 0xffffffffL
            require(offset >= 8 + count * width && size >= 32 && offset <= data.size && size <= data.size - offset)
            start = offset.toInt()
            end = (offset + size).toInt()
        }
        val b = ByteBuffer.wrap(data).limit(end).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(start) == 0xfeedfacf.toInt() && b.getInt(start + 4) == cpu)
        require((b.getInt(start + 12) == 0xa) == (symbolsFor != null)) // MH_DSYM
        val count = b.getInt(start + 16)
        val commandSize = b.getInt(start + 20)
        require(count in 0..10000 && commandSize >= 0 && commandSize <= end - start - 32)
        var cursor = start + 32
        val commandEnd = cursor + commandSize
        var uuid: String? = null
        var base: Long? = null
        val sections = mutableListOf<Section>()
        val segments = mutableListOf<Segment>()
        var symtab: Int? = null

        fun name(offset: Int): String =
            data
                .copyOfRange(offset, offset + 16)
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)

        repeat(count) {
            require(cursor <= commandEnd - 8)
            val command = b.getInt(cursor)
            val size = b.getInt(cursor + 4)
            require(size >= 8 && size % 8 == 0 && size <= commandEnd - cursor)
            if (command == 0x1b) {
                require(size == 24 && uuid == null)
                uuid = UUID(big.getLong(cursor + 8), big.getLong(cursor + 16)).toString().uppercase()
            }
            if (command == 0x2) { // LC_SYMTAB
                require(size == 24 && symtab == null)
                symtab = cursor
            }
            if (command == 0x19 && symbolsFor == null) {
                require(size >= 72)
                val segment = name(cursor + 8)
                val address = b.getLong(cursor + 24)
                val vmSize = b.getLong(cursor + 32)
                val offset = b.getLong(cursor + 40)
                val fileSize = b.getLong(cursor + 48)
                val sectionCount = b.getInt(cursor + 64)
                require(fits(address, vmSize, Long.MAX_VALUE) && fileSize <= vmSize && fits(offset, fileSize, (end - start).toLong()))
                if (fileSize > 0) segments += Segment(segment, address, vmSize, start + offset, fileSize)
                if (offset == 0L && fileSize > 0) {
                    require(base == null)
                    base = address
                }
                require(sectionCount in 0..10000 && sectionCount <= (size - 72) / 80)
                repeat(sectionCount) { index ->
                    val s = cursor + 72 + index * 80
                    val sectionName = name(s)
                    val sectionSegment = name(s + 16)
                    val sectionAddress = b.getLong(s + 32)
                    val sectionSize = b.getLong(s + 40)
                    val sectionOffset = b.getInt(s + 48).toLong() and 0xffffffffL
                    val flags = b.getInt(s + 64)
                    val zeroFill = flags and 0xff in setOf(1, 0xc, 0x12)
                    require(sectionSegment == segment && sectionAddress >= address && fits(sectionAddress - address, sectionSize, vmSize))
                    require(
                        zeroFill ||
                            (sectionOffset - offset == sectionAddress - address && fits(sectionOffset - offset, sectionSize, fileSize)),
                    )
                    sections +=
                        Section(
                            "$segment,$sectionName",
                            sectionAddress,
                            sectionSize,
                            if (zeroFill) null else start + sectionOffset,
                            flags and 0x80000400.toInt() != 0,
                        )
                }
            }
            cursor += size
        }
        require(cursor == commandEnd)
        if (symbolsFor != null) {
            // A dSYM carries unslid nlist addresses, but only the loaded binary defines file bytes.
            if (uuid != symbolsFor.uuid) return null
            val extra = codeSymbols(b, start, symtab ?: return null, symbolsFor.sections)
            if (extra.isEmpty()) return null
            val combined = TreeMap<Long, List<String>>(symbolsFor.code)
            extra.forEach { (offset, names) -> combined[offset] = (combined[offset].orEmpty() + names).distinct() }
            return symbolsFor.copy(code = combined)
        }
        val code = symtab?.let { codeSymbols(b, start, it, sections) } ?: TreeMap()
        return Image(uuid ?: return null, base ?: return null, sections, segments, code)
    }

    private fun fits(
        offset: Long,
        size: Long,
        limit: Long,
    ): Boolean = offset >= 0 && size >= 0 && offset <= limit && size <= limit - offset

    private fun codeSymbols(
        b: ByteBuffer,
        start: Int,
        table: Int,
        sections: List<Section>,
    ): NavigableMap<Long, out List<String>> {
        val data = b.array()
        val code = TreeMap<Long, MutableList<String>>()
        val symbolOffset = b.getInt(table + 8)
        val symbolCount = b.getInt(table + 12)
        val strings = b.getInt(table + 16)
        val stringBytes = b.getInt(table + 20)
        val limit = (b.limit() - start).toLong()
        require(fits(symbolOffset.toLong(), symbolCount * 16L, limit))
        require(fits(strings.toLong(), stringBytes.toLong(), limit))
        // nlist_64 provides starts, not sizes. Never extend the nearest symbol into anonymous code.
        repeat(symbolCount) { index ->
            val entry = start + symbolOffset + index * 16
            val type = b.get(entry + 4).toInt()
            if (type and 0xee != 0x0e) return@repeat // N_SECT, excluding debug records
            val section = sections.getOrNull((b.get(entry + 5).toInt() and 0xff) - 1) ?: return@repeat
            if (!section.code || section.offset == null) return@repeat
            val address = b.getLong(entry + 8)
            if (address < section.address || address - section.address >= section.size) return@repeat
            val str = b.getInt(entry)
            if (str !in 1 until stringBytes) return@repeat
            val from = start + strings + str
            var until = from
            while (until < start + strings + stringBytes && data[until] != 0.toByte()) until++
            if (until == from || until == start + strings + stringBytes) return@repeat
            val offset = section.offset + (address - section.address)
            code.getOrPut(offset) { mutableListOf() }.add(String(data, from, until - from, Charsets.UTF_8))
        }
        return code
    }

    /** Index each verified process image once. A loader can fault a page before its first app frame. */
    class Resolver(
        binaries: Iterable<Binary>,
        private val pageSize: Long,
        private val bundleRoot: String = "",
        private val localApp: Path? = null,
        dsyms: List<Path> = emptyList(),
    ) {
        private data class Mapping(
            val file: String,
            val image: Image,
            val segment: Segment,
            val start: Long,
        )

        private val debugFiles =
            dsyms.flatMap { path ->
                if (Files.isRegularFile(path)) {
                    listOf(path)
                } else {
                    val dwarf = path.resolve("Contents/Resources/DWARF")
                    require(Files.isDirectory(dwarf)) { "Expected a dSYM bundle or DWARF file: $path" }
                    Files.list(dwarf).use { files -> files.filter(Files::isRegularFile).sorted().toList() }
                }
            }
        val imageUuids = sortedMapOf<String, String>()
        val matchedDsyms = mutableSetOf<Path>()
        val unmatchedDsyms get() = debugFiles.filterNot(matchedDsyms::contains).map { it.fileName.toString() }
        val boundaries = linkedMapOf<String, List<Map<String, Any?>>>()
        private val mappings =
            buildList {
                binaries.distinctBy { Triple(it.path, it.uuid, it.loadAddress) }.forEach { binary ->
                    if (!binary.path.startsWith('/') || binary.uuid.isBlank()) return@forEach
                    val load =
                        binary.loadAddress.let { if (it.startsWith("0x")) it.drop(2).toLongOrNull(16) else it.toLongOrNull() }
                            ?: return@forEach
                    if (load < 0) return@forEach
                    var image = loadImage(binary) ?: return@forEach
                    if (bundleRoot.isNotBlank() && binary.path.startsWith("$bundleRoot/")) {
                        imageUuids[binary.path.removePrefix("$bundleRoot/")] = image.uuid
                        for (debug in debugFiles) {
                            if (Files.size(debug) > 512L * 1024 * 1024) continue
                            image = parse(Files.readAllBytes(debug), binary.arch, image) ?: continue
                            matchedDsyms.add(debug)
                            break
                        }
                    }
                    val slide = load - image.base
                    for (segment in image.segments) {
                        val mapped = segment.address + slide
                        if (mapped >= 0 && mapped <= Long.MAX_VALUE - segment.size) {
                            add(Mapping(binary.path, image, segment, mapped))
                        }
                    }
                    boundaries[binary.path] =
                        image.sections.filter { it.offset != null }.map {
                            mapOf("offset" to it.offset, "name" to it.name)
                        }
                }
            }

        private fun loadImage(binary: Binary): Image? {
            // Physical-device paths and old Simulator install paths may not exist on this host.
            val path =
                try {
                    if (localApp != null && bundleRoot.isNotBlank() && binary.path.startsWith("$bundleRoot/")) {
                        val candidate = localApp.resolve(binary.path.removePrefix("$bundleRoot/")).normalize()
                        if (!candidate.startsWith(localApp)) return null
                        candidate
                    } else {
                        Path.of(binary.path)
                    }
                } catch (_: IllegalArgumentException) {
                    return null
                }
            return try {
                if (!Files.isRegularFile(path) || Files.size(path) > 512L * 1024 * 1024) return null
                parse(Files.readAllBytes(path), binary.arch)?.takeIf { it.uuid.equals(binary.uuid, ignoreCase = true) }
            } catch (_: java.io.IOException) {
                null
            }
        }

        private fun mapping(vm: Long): Mapping? = mappings.singleOrNull { vm >= it.start && vm - it.start < it.segment.size }

        fun sampleFile(
            address: ULong,
            path: String,
            uuid: String,
            name: String,
        ): String? {
            if (bundleRoot.isBlank() || !path.startsWith("$bundleRoot/")) return null
            val owner = mapping(address.toLong()) ?: return null
            if (owner.file != path || !owner.image.uuid.equals(uuid, ignoreCase = true)) return null
            if (name.isBlank() || name == "<unknown>" || name in owner.image.ambiguousNames) return null
            return path.removePrefix("$bundleRoot/")
        }

        fun resolve(address: ULong): Map<String, Any?> {
            val vm = address.toLong()
            val (file, image, segment, start) = mapping(vm) ?: return emptyMap()
            val delta = vm - start
            val unslid = segment.address + delta
            val section = image.sections.singleOrNull { unslid >= it.address && unslid - it.address < it.size }
            val offset = (segment.offset + delta).takeIf { delta < segment.fileSize && (section == null || section.offset != null) }
            val page = offset?.let { it - it % pageSize }
            val code = if (offset != null && vm % pageSize != 0L) image.code[offset].orEmpty() else emptyList()
            val names =
                if (page == null) {
                    emptyList()
                } else {
                    image.code
                        .subMap(page, page + pageSize)
                        .values
                        .flatten()
                        .distinct()
                }
            val hasCode =
                page != null &&
                    image.sections.any {
                        it.code && it.offset != null && it.offset < page + pageSize && it.offset + it.size > page
                    }
            val appOwned = bundleRoot.isNotBlank() && file.startsWith("$bundleRoot/")
            val pageNames = if (appOwned) names else names.take(SYSTEM_PAGE_SYMBOL_LIMIT)
            val ranges =
                if (appOwned && page != null) {
                    image.code.subMap(page, page + pageSize).flatMap { (start, labels) ->
                        labels.map { mapOf("name" to it, "start" to start) }
                    }
                } else {
                    emptyList()
                }
            return mapOf(
                "read_page_ranges_json" to Json.mapper.writeValueAsString(ranges),
                "read_file" to file,
                "read_file_offset" to offset,
                "read_segment" to segment.name,
                "read_section" to section?.name.orEmpty(),
                "read_section_is_code" to (section?.code == true),
                "read_page_has_code" to hasCode,
                "read_code_json" to Json.mapper.writeValueAsString(code),
                "read_page_code_json" to Json.mapper.writeValueAsString(pageNames),
                "read_page_code_count" to names.size,
            )
        }
    }
}
