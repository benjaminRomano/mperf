package com.bromano.mobile.perf.faults

import java.nio.file.Files
import java.nio.file.Path

/** Debug files contribute symbol addresses only. The installed image defines the actual file coordinates. */
internal class AndroidNativeSymbols(
    roots: List<Path>,
) {
    private val files =
        roots
            .flatMap { root ->
                if (Files.isRegularFile(root)) {
                    listOf(root)
                } else {
                    Files.walk(root).use { paths ->
                        paths.filter { it.toString().endsWith(".so") && Files.isRegularFile(it) }.sorted().toList()
                    }
                }
            }.distinct()
    private val indexed =
        files
            .mapNotNull { path ->
                if (Files.size(path) > 512L * 1024 * 1024) return@mapNotNull null
                AndroidBinary.elf(Files.readAllBytes(path)).identity?.let { it to path }
            }.groupBy({ it.first }, { it.second })

    private val matched = mutableSetOf<Path>()
    val matches get() = matched.map { it.fileName.toString() }
    val warnings get() =
        if (rootsSupplied &&
            matched.isEmpty()
        ) {
            listOf("No unique native symbol file matched a captured ELF build ID.")
        } else {
            emptyList()
        }
    private val rootsSupplied = roots.isNotEmpty()

    fun file(image: AndroidBinary.Elf): Path? = indexed[image.identity]?.singleOrNull()?.also { matched.add(it) }

    fun index(
        image: AndroidBinary.Elf,
        onFunction: (AndroidBinary.Region) -> Unit,
    ) {
        val symbols = file(image) ?: return
        val bytes = Files.readAllBytes(symbols)
        if (AndroidBinary.elf(bytes).identity != image.identity) return
        val regions = image.sections.filter { it.executable }.ifEmpty { image.segments.filter { it.executable } }
        AndroidBinary.elf(bytes) { function ->
            val size = function.end - function.start
            val target =
                regions.singleOrNull {
                    val delta = function.address - it.address
                    delta >= 0 && delta <= it.end - it.start - size
                } ?: return@elf
            val offset = target.start + (function.address - target.address)
            onFunction(function.copy(start = offset, end = offset + size))
        }
    }
}
