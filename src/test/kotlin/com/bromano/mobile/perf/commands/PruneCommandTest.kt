package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.faults.Json
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.temporal.ChronoUnit.DAYS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PruneCommandTest {
    @TempDir
    lateinit var root: Path
    private val now = Instant.parse("2025-06-01T00:00:00Z")
    private val expired = now.minus(8, DAYS)
    private val trace = "run-01/launch.trace/data"

    private fun session(
        name: String,
        created: Instant = expired,
        vararg overrides: Pair<String, Any>,
    ): Path {
        val path = root.resolve(name)
        Files.createDirectories(path.resolve("run-01/launch.trace/shared_data/1.run"))
        Files.writeString(path.resolve(trace), "abc")
        Files.createDirectories(path.resolve("summary"))
        Files.writeString(path.resolve("summary/index.html"), "report")
        Json.write(
            path.resolve("session.json"),
            mapOf(
                "format" to "mperf-session",
                "version" to 1,
                "platform" to "ios",
                "preset" to "startup",
                "target" to "example.app",
                "runs" to 1,
                "createdAt" to created.toString(),
                "files" to mapOf(trace to 3, "summary/index.html" to 6),
            ) + overrides,
        )
        return path
    }

    @Test
    fun `only direct sessions strictly older than the cutoff qualify`() {
        val old = session("ios")
        val android = session("android", expired, "platform" to "android", "preset" to "cpu")
        val boundary = session("boundary", now.minus(7, DAYS))
        val nested = session("user/old")
        val expected = listOf(android, old)
        assertEquals(expected, pruneSessions(root, 7, now = now))
        expected.forEach { assertTrue(Files.exists(it.resolve(trace))) }
        assertEquals(expected, pruneSessions(root, 7, apply = true, now))
        expected.forEach { assertFalse(Files.exists(it)) }
        assertTrue(Files.exists(boundary.resolve(trace)))
        assertTrue(Files.exists(nested.resolve(trace)))
        assertTrue(pruneSessions(root.resolve("missing"), 7, apply = true).isEmpty())
    }

    @Test
    fun `rejects incomplete changed and unrelated content`() {
        Files.writeString(session("extra").resolve("run-01/notes.txt"), "keep")
        Files.delete(session("missing").resolve(trace))
        Files.writeString(session("changed").resolve(trace), "different")
        Files.setLastModifiedTime(session("newer").resolve(trace), FileTime.from(Instant.now().plus(1, DAYS)))
        Files.createDirectory(session("unmanaged").resolve("personal"))
        val outside = session("listed", expired, "files" to mapOf(trace to 3, "notes.txt" to 6))
        Files.move(outside.resolve("summary/index.html"), outside.resolve("notes.txt"))
        assertTrue(pruneSessions(root, 7, apply = true, now).isEmpty())
        assertEquals("keep", Files.readString(root.resolve("extra/run-01/notes.txt")))
        assertEquals("report", Files.readString(outside.resolve("notes.txt")))
    }

    @Test
    fun `malformed manifests and invented paths do not authorize deletion`() {
        session("owner", expired, "format" to "other")
        session("version", expired, "version" to 2)
        session("date", expired, "createdAt" to "unknown")
        session("runs", expired, "runs" to 0)
        session("empty", expired, "files" to emptyMap<String, Long>())
        session("forged", expired, "files" to mapOf(trace to 3, "../personal" to 6))
        Files.writeString(session("broken").resolve("session.json"), "{")
        Files.writeString(session("blank").resolve("session.json"), "")
        assertTrue(pruneSessions(root, 7, apply = true, now).isEmpty())
        assertTrue(Files.exists(root.resolve("forged/summary/index.html")))
    }

    @Test
    fun `links to valid sessions manifests directories and files are skipped`() {
        val target = session("outside/old")
        Files.createSymbolicLink(root.resolve("linked-session"), target)
        val linkedRoot = Files.createSymbolicLink(root.resolve("linked-root"), target.parent)
        val ancestor = Files.createSymbolicLink(root.resolve("ancestor"), root)
        for (relative in listOf("session.json", "run-01", trace)) {
            val victim = session("links-${relative.substringAfterLast('/')}")
            val entry = victim.resolve(relative)
            Files.move(entry, root.resolve(entry.fileName))
            Files.createSymbolicLink(entry, target.resolve(relative))
        }
        assertTrue(pruneSessions(ancestor.resolve("outside"), 7, apply = true, now).isEmpty())
        assertTrue(pruneSessions(linkedRoot, 7, apply = true, now).isEmpty())
        assertTrue(pruneSessions(root, 7, apply = true, now).isEmpty())
        assertEquals("abc", Files.readString(target.resolve(trace)))
    }

    @Test
    fun `command requires a positive age and explicit apply`() {
        val old = session("old", Instant.EPOCH)
        val args = listOf("--root", root.toString(), "--older-than-days")
        for (days in listOf("0", "-1")) {
            assertFailsWith<UsageError> { PruneCommand().parse(args + days + "--apply") }
        }
        assertFailsWith<UsageError> { PruneCommand().parse(listOf("--apply")) }
        assertFailsWith<IllegalArgumentException> { pruneSessions(root, 0, apply = true) }
        PruneCommand().parse(args + "7")
        assertTrue(Files.exists(old))
        PruneCommand().parse(args + "7" + "--apply")
        assertFalse(Files.exists(old))
    }
}
