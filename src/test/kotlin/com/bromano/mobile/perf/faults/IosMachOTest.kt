package com.bromano.mobile.perf.faults

import com.bromano.mobile.perf.profilers.instruments.InstrumentsXml.Binary
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosMachOTest {
    @TempDir
    lateinit var output: Path

    @Test
    fun `parses code and constants without treating all TEXT as code`() {
        val image = IosMachO.parse(machoFixture(), "arm64")!!
        assertEquals(TEST_UUID, image.uuid)
        assertEquals(listOf("__TEXT,__text", "__TEXT,__const"), image.sections.map { it.name })
        assertTrue(image.sections.first().code)
        assertFalse(image.sections.last().code)
        assertEquals(512L, image.sections.first().offset)
    }

    @Test
    fun `rejects truncated malformed and wrong architecture images`() {
        assertNull(IosMachO.parse(machoFixture().copyOf(200), "arm64"))
        assertNull(IosMachO.parse(machoFixture(), "x86_64"))
        val malformed = machoFixture()
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(60, Int.MAX_VALUE)
        assertNull(IosMachO.parse(malformed, "arm64"))
    }

    @Test
    fun `requires UUID and recorded load address and resolves actual read address`() {
        val file = output.resolve("Example")
        Files.write(file, machoFixture())
        val binary = Binary("Example", file.toString(), TEST_UUID, "arm64", "0x200000000")
        val resolver = IosMachO.Resolver(listOf(binary, binary), 16384)
        val result = resolver.resolve(0x200000210UL)
        assertEquals(file.toString(), result["read_file"])
        assertEquals(528L, result["read_file_offset"])
        assertEquals("__TEXT,__text", result["read_section"])
        assertTrue(IosMachO.Resolver(listOf(binary.copy(uuid = "wrong")), 16384).resolve(0x200000210UL).isEmpty())
        assertTrue(IosMachO.Resolver(listOf(binary.copy(loadAddress = "")), 16384).resolve(0x200000210UL).isEmpty())
        val relative = Path.of("").toAbsolutePath().relativize(file)
        assertTrue(IosMachO.Resolver(listOf(binary.copy(path = relative.toString())), 16384).resolve(0x200000210UL).isEmpty())
        assertTrue(resolver.resolve(0x300000210UL).isEmpty())
        assertTrue(resolver.resolve(ULong.MAX_VALUE).isEmpty())
    }

    @Test
    fun `sample names must be unambiguous in the whole image even on pages without faults`() {
        val file = output.resolve("Example")
        val binary = Binary("Example", file.toString(), TEST_UUID, "arm64", "0x200000000")

        fun resolver(secondStart: Long): IosMachO.Resolver {
            val bytes = machoFixture()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(816, 2) // "launch" and "_launch" share one Instruments spelling.
            b.put(821, 1) // __text
            b.putLong(824, secondStart)
            Files.write(file, bytes)
            return IosMachO.Resolver(listOf(binary), 64, output.toString())
        }

        val duplicated = resolver(0x100000250)
        assertNull(duplicated.sampleFile(0x200000214UL, binary.path, TEST_UUID, "launch"))
        val aliased = resolver(0x100000210)
        assertEquals("Example", aliased.sampleFile(0x200000214UL, binary.path, TEST_UUID, "launch"))
        assertNull(aliased.sampleFile(0x200000214UL, binary.path, "wrong", "launch"))
        assertNull(aliased.sampleFile(0x300000214UL, binary.path, TEST_UUID, "launch"))
        assertNull(aliased.sampleFile(0x200000214UL, binary.path, TEST_UUID, "<unknown>"))
    }

    @Test
    fun `header and precise addresses distinguish functions from code sharing a page`() {
        val file = Files.write(output.resolve("Startup.dylib"), machoFixture())
        val binary = Binary("Startup", file.toString(), TEST_UUID, "arm64", "0x200000000")
        val resolver = IosMachO.Resolver(listOf(binary), 16384)
        val header = resolver.resolve(0x200000000UL)
        assertEquals(0L, header["read_file_offset"])
        assertEquals("__TEXT", header["read_segment"])
        assertEquals("", header["read_section"])
        assertEquals(false, header["read_section_is_code"])
        assertEquals(true, header["read_page_has_code"])
        assertEquals("[]", header["read_code_json"])
        assertEquals("""["_launch"]""", header["read_page_code_json"])
        assertEquals("""["_launch"]""", resolver.resolve(0x200000210UL)["read_code_json"])
        assertEquals("[]", resolver.resolve(0x200000214UL)["read_code_json"])
        assertTrue(resolver.resolve(0x200000400UL).isEmpty())
    }

    @Test
    fun `a stripped image retains code coverage and zero fill has no file bytes`() {
        val data = machoFixture()
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(16, 2)
        b.putInt(20, 256)
        b.putInt(272, 1)
        val file = Files.write(output.resolve("Startup.dylib"), data)
        val binary = Binary("Startup", file.toString(), TEST_UUID, "arm64", "0x200000000")
        val resolver = IosMachO.Resolver(listOf(binary), 16384)
        val code = resolver.resolve(0x200000210UL)
        assertEquals(true, code["read_section_is_code"])
        assertEquals("[]", code["read_page_code_json"])
        val zeroFill = resolver.resolve(0x200000290UL)
        assertEquals(file.toString(), zeroFill["read_file"])
        assertNull(zeroFill["read_file_offset"])
        assertEquals(false, zeroFill["read_page_has_code"])
    }

    @Test
    fun `dSYM must match the UUID and the installed image supplies file coordinates`() {
        val image = IosMachO.parse(machoFixture(), "arm64")!!.copy(code = java.util.TreeMap())
        val debug = machoFixture()
        val b = ByteBuffer.wrap(debug).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(12, 10)
        b.putLong(104, 0)
        assertNull(IosMachO.parse(debug, "arm64"))
        assertEquals(listOf("_launch"), IosMachO.parse(debug, "arm64", image)?.code?.get(528L))
        assertNull(IosMachO.parse(debug, "x86_64", image))
        b.putLong(40, 0)
        assertNull(IosMachO.parse(debug, "arm64", image))
    }

    @Test
    fun `rejects symbol records outside the slice`() {
        val data = machoFixture()
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(300, Int.MAX_VALUE)
        assertNull(IosMachO.parse(data, "arm64"))
    }

    @Test
    fun `ambiguous overlapping images remain unattributed`() {
        val one = output.resolve("One")
        val two = output.resolve("Two")
        Files.write(one, machoFixture())
        Files.write(two, machoFixture())
        val binaries = listOf(one, two).map { Binary("Example", it.toString(), TEST_UUID, "arm64", "0x200000000") }
        assertTrue(IosMachO.Resolver(binaries, 16384).resolve(0x200000210UL).isEmpty())
    }

    @Test
    fun `fat image offsets refer to the whole file and duplicate architecture is rejected`() {
        val thin = machoFixture()
        val fat = ByteArray(512 + thin.size)
        val b = ByteBuffer.wrap(fat).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0, 0xcafebabe.toInt())
        b.putInt(4, 1)
        b.putInt(8, 0x100000c)
        b.putInt(16, 512)
        b.putInt(20, thin.size)
        thin.copyInto(fat, 512)
        val image = IosMachO.parse(fat, "arm64")!!
        assertEquals(1024L, image.sections.first().offset)
        assertEquals(listOf("_launch"), image.code[1040L])
        b.putInt(4, 2)
        b.putInt(28, 0x100000c)
        assertNull(IosMachO.parse(fat, "arm64"))
    }

    companion object {
        const val TEST_UUID = "12345678-1234-5678-9ABC-DEF012345678"

        fun machoFixture(): ByteArray {
            val bytes = ByteArray(1024)
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(0, 0xfeedfacf.toInt())
            b.putInt(4, 0x100000c)
            b.putInt(16, 3)
            b.putInt(20, 280)
            b.putInt(32, 0x1b)
            b.putInt(36, 24)
            val uuid = UUID.fromString(TEST_UUID)
            ByteBuffer
                .wrap(bytes)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(40, uuid.mostSignificantBits)
                .putLong(48, uuid.leastSignificantBits)
            b.putInt(56, 0x19)
            b.putInt(60, 232)

            fun name(
                offset: Int,
                value: String,
            ) {
                value.toByteArray().copyInto(bytes, offset)
            }
            name(64, "__TEXT")
            b.putLong(80, 0x100000000)
            b.putLong(88, 1024)
            b.putLong(96, 0)
            b.putLong(104, 1024)
            b.putInt(120, 2)
            repeat(2) { index ->
                val s = 128 + index * 80
                name(s, if (index == 0) "__text" else "__const")
                name(s + 16, "__TEXT")
                b.putLong(s + 32, 0x100000200 + index * 128)
                b.putLong(s + 40, 128)
                b.putInt(s + 48, 512 + index * 128)
                b.putInt(s + 64, if (index == 0) 0x80000400.toInt() else 0)
            }
            b.putInt(288, 2) // LC_SYMTAB
            b.putInt(292, 24)
            b.putInt(296, 800)
            b.putInt(300, 3)
            b.putInt(304, 848)
            b.putInt(308, 40)
            name(849, "_launch")
            name(857, "_constant")
            name(867, "_debug")
            listOf(1, 9, 19).forEachIndexed { index, string ->
                val entry = 800 + index * 16
                b.putInt(entry, string)
                b.put(entry + 4, if (index == 2) 0xee.toByte() else 0x0f)
                b.put(entry + 5, if (index == 1) 2 else 1)
                b.putLong(entry + 8, if (index == 1) 0x100000290 else 0x100000210)
            }
            return bytes
        }
    }
}
