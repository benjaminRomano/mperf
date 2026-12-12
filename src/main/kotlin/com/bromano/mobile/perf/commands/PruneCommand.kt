package com.bromano.mobile.perf.commands

import com.bromano.mobile.perf.faults.Json
import com.fasterxml.jackson.databind.DeserializationFeature
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.validate
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

class PruneCommand : CliktCommand("prune") {
    override fun help(context: Context) = "Preview expired startup sessions. Only --apply removes files."

    private val root by option("--root", help = "Parent directory of managed sessions")
        .path(canBeFile = false)
        .default(Path.of("artifacts", "startup"))
    private val days by option("--older-than-days", help = "Keep sessions created in the last N days")
        .int()
        .required()
        .validate { require(it > 0) { "must be at least 1" } }
    private val apply by option("--apply", help = "Delete the listed sessions").flag()

    override fun run() {
        val paths = pruneSessions(root, days, apply)
        if (paths.isEmpty()) echo("No eligible sessions.")
        paths.forEach { echo(if (apply) "Removed $it" else "Would remove $it") }
    }
}

fun pruneSessions(
    root: Path,
    olderThanDays: Int,
    apply: Boolean = false,
    now: Instant = Instant.now(),
): List<Path> {
    require(olderThanDays > 0) { "Retention must be at least one day" }
    if (hasLinkedParent(root) || !Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
    val cutoff = now.minus(olderThanDays.toLong(), ChronoUnit.DAYS)
    return Files.newDirectoryStream(root).use { children ->
        children.sorted().filter { session ->
            val paths =
                try {
                    verifiedSession(session, cutoff)
                } catch (_: IOException) {
                    null
                } catch (_: UncheckedIOException) {
                    null
                } catch (_: DateTimeParseException) {
                    null
                } ?: return@filter false
            // Never recursively delete a directory or resolve paths supplied by the manifest.
            if (apply) paths.asReversed().forEach(Files::delete)
            true
        }
    }
}

private fun hasLinkedParent(root: Path): Boolean =
    generateSequence(root.toAbsolutePath().parent) { it.parent }.any { part ->
        // macOS exposes the temporary directories /var and /tmp through system links into /private.
        Files.isSymbolicLink(part) &&
            !(part.nameCount == 1 && Files.readSymbolicLink(part) == Path.of("private").resolve(part.fileName))
    }

private val sessionReader =
    Json.mapper
        .reader()
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

private fun verifiedSession(
    session: Path,
    cutoff: Instant,
): List<Path>? {
    if (!Files.isDirectory(session, NOFOLLOW_LINKS)) return null
    val manifest = session.resolve("session.json")
    if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS)) return null
    val written = Files.getLastModifiedTime(manifest, NOFOLLOW_LINKS)
    val metadata = Files.newInputStream(manifest, NOFOLLOW_LINKS).use { sessionReader.readTree(it) } ?: return null
    val version = metadata.path("version")
    val runs = metadata.path("runs")
    val files = metadata.path("files")
    if (metadata.path("format").textValue() != "mperf-session" ||
        !version.isInt ||
        version.intValue() != 1 ||
        metadata.path("platform").textValue() !in setOf("android", "ios") ||
        metadata.path("preset").textValue() !in setOf("startup", "cpu", "io", "memory") ||
        metadata.path("target").textValue().isNullOrBlank() ||
        !runs.isInt ||
        runs.intValue() < 1 ||
        !files.isObject ||
        files.isEmpty
    ) {
        return null
    }
    val created = Instant.parse(metadata.path("createdAt").textValue() ?: return null)
    if (!created.isBefore(cutoff)) return null

    val paths = mutableListOf(session, manifest)
    var matched = 0
    Files.walk(session).use { entries ->
        for (entry in entries) {
            if (entry == session || entry == manifest) continue
            val relative = session.relativize(entry)
            if (relative.nameCount == 1 && !isManagedFolder(relative.toString(), runs.intValue())) return null
            val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isDirectory) {
                if (relative.nameCount < 2 || !attrs.isRegularFile || attrs.lastModifiedTime() > written) return null
                val size = files.path(relative.joinToString("/"))
                if (!size.isIntegralNumber || !size.canConvertToLong() || size.longValue() != attrs.size()) return null
                matched++
            }
            paths.add(entry)
        }
    }
    return paths.takeIf { matched == files.size() }
}

private fun isManagedFolder(
    folder: String,
    runs: Int,
): Boolean {
    if (folder == "summary") return true
    val run = folder.removePrefix("run-").toIntOrNull() ?: return false
    return run in 1..runs && folder == "run-${run.toString().padStart(2, '0')}"
}
