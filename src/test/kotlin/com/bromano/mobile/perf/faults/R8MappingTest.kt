package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class R8MappingTest {
    @TempDir lateinit var output: Path

    private fun mapping(): R8Mapping {
        val file = output.resolve("mapping.txt")
        Files.writeString(
            file,
            """
            # pg_map_id: abc
            example.Launch -> a:
                1:2:void preload(example.Item[]):11:12 -> b
                2:3:int warmup(int):15 -> b
                1:2:void merged():2:3 -> c
                3:3:void alias():4 -> c
                4:4:void renamed(java.lang.String):1:1 -> d
                # {"id":"com.android.tools.r8.residualsignature","signature":"(I)V"}
            example.Item -> e:
            """.trimIndent(),
        )
        return R8Mapping(file, "demo")
    }

    @Test fun `resolve overloads by packaged descriptor including arrays and rewritten signatures`() {
        val mapping = mapping()
        assertEquals("example.Item", mapping.owner("e"))
        assertEquals("example.Launch.preload(example.Item[])", mapping.method("La;->b([Le;)V"))
        assertEquals("example.Launch.warmup(int)", mapping.method("La;->b(I)I"))
        assertEquals("example.Launch.renamed(java.lang.String)", mapping.method("La;->d(I)V"))
        assertNull(mapping.method("La;->d(Ljava/lang/String;)V"))
        assertNull(mapping.method("La;->c()V"))
        assertNull(mapping.method("La;->b(I)V"))
    }

    @Test fun `reject a different R8 build and skip unrelated app binaries`() {
        val mapping = mapping()
        val marker = """~~R8{"pg-map-id":"abc"}""".toByteArray()
        val warnings = mutableListOf<String>()
        val app = "/data/app/demo-x/base.apk"
        val match = mapping.forDex(app, marker, warnings)
        assertEquals("Lexample/Launch;->preload([Lexample/Item;)V", match.sourceProfile("La;->b([Le;)V"))
        assertEquals("Lexample/Launch;->renamed(Ljava/lang/String;)V", match.sourceProfile("La;->d(I)V"))
        assertEquals("", match.sourceProfile("La;->c()V"))
        assertEquals("", match.sourceProfile("La;->unknown()V"))
        assertNull(mapping.forDex("/data/app/other-x/base.apk", marker, warnings).names)
        assertTrue(warnings.isEmpty())
        val wrong = mapping.forDex(app, """~~R8{"pg-map-id":"xyz"}""".toByteArray(), warnings)
        assertNull(wrong.names)
        assertEquals("", wrong.sourceProfile("La;->b(I)I"))
        assertTrue("differs" in warnings.single())
        assertEquals("", mapping.forDex(app, byteArrayOf(), warnings).sourceProfile("La;->b(I)I"))
    }
}
