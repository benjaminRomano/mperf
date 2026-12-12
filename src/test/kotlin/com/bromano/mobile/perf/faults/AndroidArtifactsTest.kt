package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class AndroidArtifactsTest {
    @TempDir
    lateinit var directory: Path

    private fun elfFixture(): ByteArray {
        val data = ByteArray(768)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.put(byteArrayOf(127, 69, 76, 70, 2, 1))
        b.putShort(16, 3)
        b.putLong(40, 64)
        b.putShort(58, 64)
        b.putShort(60, 5)
        b.putShort(62, 3)
        val names = "\u0000.text\u0000.rodata\u0000start\u0000bad\u0000"
        names.toByteArray().copyInto(data, 480)
        // ELF virtual address 0x1000 maps to file offset 400. The same physical page includes data.
        b
            .position(128)
            .putInt(1)
            .putInt(1)
            .putLong(6)
            .putLong(0x1000)
            .putLong(400)
            .putLong(32)
        b
            .position(192)
            .putInt(7)
            .putInt(1)
            .putLong(2)
            .putLong(0x1020)
            .putLong(432)
            .putLong(32)
        b.putInt(260, 3).putLong(280, 480).putLong(288, names.length.toLong())
        b
            .putInt(324, 11)
            .putLong(344, 560)
            .putLong(352, 24 * 6L)
            .putInt(360, 3)
            .putLong(376, 24)

        fun symbol(
            index: Int,
            section: Short,
            value: Long,
            size: Long,
        ) {
            val at = 560 + index * 24
            b.putInt(at, names.indexOf(if (index == 1) "start" else "bad"))
            b
                .put(at + 4, 2)
                .putShort(at + 6, section)
                .putLong(at + 8, value)
                .putLong(at + 16, size)
        }
        symbol(1, 1, 0x1004, 8)
        symbol(2, 1, 0x100c, 0)
        symbol(3, 0, 0x1000, 4)
        symbol(4, 2, 0x1020, 8)
        symbol(5, 1, 0x101c, 8)

        return data
    }

    @Test
    fun `only sized ELF functions in executable sections name the faulted bytes`() {
        val data = elfFixture()
        for (base in listOf(0L, 16_384L)) {
            val remote = if (base == 0L) "libapp.so" else "base.apk"
            val local = Files.write(directory.resolve(remote), ByteArray(base.toInt()) + data)
            val entry = ArchiveEntry("lib/arm64-v8a/libapp.so", 0, base, base + data.size, 768, 768, "stored", 0)
            val entries = if (base == 0L) emptyMap() else mapOf(remote to listOf(entry))
            val rows =
                listOf(403, 404, 411, 412, 432).mapIndexed { sequence, at ->
                    mapOf("sequence" to sequence, "file_name" to remote, "offset" to base + at)
                }
            AndroidBinary.enrich(directory, mapOf(remote to local), entries, rows, 16_384)
            val details = Json.mapper.readTree(directory.resolve("fault_details.json").toFile())
            val label = if (base == 0L) "start" else "${entry.name}: start"
            assertEquals(rows.size, details.size())
            for ((i, detail) in details.withIndex()) {
                assertEquals(listOf(label), detail.path("page_methods").map { it.asText() })
                assertEquals(if (i in 1..2) listOf(label) else emptyList(), detail.path("methods").map { it.asText() })
                assertEquals(i < 4, detail.path("is_code").asBoolean())
            }
        }
    }

    @Test
    fun `stripped libraries require matching build ID and ABI and keep installed file offsets`() {
        val debug = elfFixture().copyOf(832)
        ByteBuffer.wrap(debug).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(18, 183)
            putLong(32, 704)
            putShort(54, 56)
            putShort(56, 1)
            putInt(704, 4) // PT_NOTE
            putLong(712, 760)
            putLong(736, 20)
            putInt(760, 4)
            putInt(764, 4)
            putInt(768, 3)
            putInt(772, 0x00554e47)
            putInt(776, 42)
        }
        val file = Files.write(directory.resolve("unstripped.so"), debug)
        val symbols = AndroidNativeSymbols(listOf(file))
        val stripped = debug.copyOf()
        val header = ByteBuffer.wrap(stripped).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(324, 0)
        header.putLong(152, 384)
        val entry = ArchiveEntry("lib/arm64-v8a/libapp.so", 0, 4096, 4928, 832, 832, "stored", 0)
        val apk = Files.write(directory.resolve("base.apk"), ByteArray(4096) + stripped)
        val row = mapOf("sequence" to 1, "file_name" to "base.apk", "offset" to 4484L)
        AndroidBinary.enrich(directory, mapOf("base.apk" to apk), mapOf("base.apk" to listOf(entry)), listOf(row), 4096, symbols = symbols)
        val range =
            Json.mapper
                .readTree(directory.resolve("fault_details.json").toFile())
                .single()
                .path("page_ranges")
                .single()
        assertEquals(4484, range.path("start").asInt())
        assertEquals(4492, range.path("end").asInt())
        assertEquals("${entry.name}: start", range.path("name").asText())
        assertEquals(listOf("unstripped.so"), symbols.matches)
        header.putInt(776, 43)
        assertNull(symbols.file(AndroidBinary.elf(stripped)))
        header.putInt(776, 42)
        header.putShort(18, 62)
        assertNull(symbols.file(AndroidBinary.elf(stripped)))
        header.putInt(764, Int.MAX_VALUE)
        assertNull(AndroidBinary.elf(stripped).identity)
    }

    @Test
    fun `android 10 dex identities require the complete checksum list`() {
        val checksums = listOf(0x12345678L, 0x9abcdef0L)
        val analysis =
            parse(
                android10Vdex(checksums),
                listOf("classes.dex" to checksums[0], "classes2.dex" to checksums[1]),
            )!!

        assertTrue(analysis.identitiesVerified)
        assertEquals(listOf("classes.dex", "classes2.dex"), analysis.dexRanges.map { it.name })
    }

    @Test
    fun `one mismatch suppresses every dex identity`() {
        val checksums = listOf(0x12345678L, 0x9abcdef0L)
        for (bytes in listOf(android10Vdex(checksums), sectionedVdex(checksums))) {
            val analysis = parse(bytes, listOf("classes.dex" to checksums[0], "classes2.dex" to 7L))!!
            assertFalse(analysis.identitiesVerified)
            assertTrue(analysis.dexRanges.all { "identity unverified" in it.name })
            assertTrue(analysis.dexRanges.none { it.name.startsWith("classes") })
        }
    }

    @Test
    fun `modern sectioned vdex supports embedded dex payloads`() {
        val checksum = 0xaabbccddL
        val analysis = parse(sectionedVdex(listOf(checksum)), listOf("classes.dex" to checksum))!!

        assertEquals("027", analysis.version)
        assertTrue(analysis.identitiesVerified)
        assertEquals("classes.dex", analysis.dexRanges.single().name)
        assertEquals(64L, analysis.dexRanges.single().dataOffset)
    }

    @Test
    fun `modern sectioned vdex without dex payload still verifies identity`() {
        val checksum = 0xaabbccddL
        val analysis =
            parse(
                sectionedVdex(listOf(checksum), includeDex = false),
                listOf("classes.dex" to checksum),
            )!!

        assertTrue(analysis.identitiesVerified)
        assertTrue(analysis.dexRanges.isEmpty())
    }

    @Test
    fun `unknown versions and overlapping sections are rejected`() {
        assertNull(parse("vdex999\u0000".toByteArray() + ByteArray(128), null))
        val malformed = sectionedVdex(listOf(0xaabbccddL))
        val checksumOffset = malformed.u32(16)
        malformed.putU32(28, checksumOffset)
        assertNull(parse(malformed, listOf("classes.dex" to 0xaabbccddL)))
    }

    @Test
    fun `vdex identity uses only its matching installed apk`() {
        val artifacts =
            listOf(
                "/data/app/random/base.apk",
                "/data/app/random/split_feature.apk",
                "/data/app/other/split_feature.apk",
            )

        assertEquals(
            "/data/app/random/split_feature.apk",
            matchingApkForVdex("/data/app/random/oat/arm64/split_feature.vdex", artifacts),
        )
        assertNull(matchingApkForVdex("/data/app/random/oat/arm64/missing.vdex", artifacts))
        assertNull(
            matchingApkForVdex(
                "/data/app/random/oat/arm64/split_feature.vdex",
                artifacts + "/data/app/random/split_feature.APK",
            ),
        )
    }

    private fun parse(
        bytes: ByteArray,
        identities: List<Pair<String, Long>>?,
    ): VdexAnalysis? {
        val path = directory.resolve("base.vdex")
        Files.write(path, bytes)
        return Vdex.read(path, identities)
    }

    private fun android10Vdex(checksums: List<Long>): ByteArray {
        val dexPayloads =
            checksums.fold(ByteArray(0)) { bytes, _ ->
                bytes +
                    ByteBuffer
                        .allocate(4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(0)
                        .array() + fakeDex()
            }
        return "vdex021\u0000002\u0000".toByteArray() +
            littleEndian(checksums.size.toLong(), 0, 0, 0) +
            littleEndian(*checksums.toLongArray()) +
            littleEndian(dexPayloads.size.toLong(), 0, 0) +
            dexPayloads
    }

    private fun sectionedVdex(
        checksums: List<Long>,
        includeDex: Boolean = true,
    ): ByteArray {
        val sectionCount = 4
        val tableEnd = 12 + sectionCount * 12
        val checksumBytes = littleEndian(*checksums.toLongArray())
        val dexBytes =
            if (includeDex) {
                checksums.fold(ByteArray(0)) { bytes, _ -> bytes + fakeDex() }
            } else {
                ByteArray(0)
            }
        val checksumOffset = tableEnd
        val dexOffset = checksumOffset + checksumBytes.size
        val verifierOffset = dexOffset + dexBytes.size
        return "vdex027\u0000".toByteArray() +
            littleEndian(sectionCount.toLong()) +
            littleEndian(
                0,
                checksumOffset.toLong(),
                checksumBytes.size.toLong(),
                1,
                if (dexBytes.isEmpty()) 0 else dexOffset.toLong(),
                dexBytes.size.toLong(),
                2,
                verifierOffset.toLong(),
                0,
                3,
                verifierOffset.toLong(),
                0,
            ) +
            checksumBytes +
            dexBytes
    }

    private fun fakeDex(): ByteArray =
        ByteArray(112).also {
            "dex\n035\u0000".toByteArray().copyInto(it)
            it.putU32(32, it.size.toLong())
        }

    private fun littleEndian(vararg values: Long): ByteArray =
        ByteBuffer
            .allocate(values.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .also { buffer -> values.forEach { buffer.putInt(it.toInt()) } }
            .array()

    private fun ByteArray.u32(offset: Int): Long =
        ByteBuffer
            .wrap(this, offset, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
            .toLong() and 0xffffffffL

    private fun ByteArray.putU32(
        offset: Int,
        value: Long,
    ) {
        ByteBuffer
            .wrap(this, offset, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(value.toInt())
    }
}
