package com.bromano.mobile.perf.utils

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal fun openDownload(url: String): InputStream {
    val source = URI(url).toURL()
    var retries = 0
    while (true) {
        val connection =
            source.openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 60_000
            }
        if (connection !is HttpURLConnection || retries == 2 || connection.responseCode !in setOf(429, 502, 503, 504)) {
            return connection.getInputStream()
        }
        connection.disconnect()
        retries++
        Thread.sleep(retries * 1_000L)
    }
}

fun downloadVerified(
    url: String,
    output: Path,
    expectedSha256: String,
    transform: (InputStream) -> ByteArray = { it.readAllBytes() },
) {
    val bytes = openDownload(url).use(transform)

    val actualSha256 = sha256(bytes)
    require(actualSha256.equals(expectedSha256, ignoreCase = true)) {
        "Checksum verification failed for $url: expected $expectedSha256, got $actualSha256"
    }

    Files.write(output, bytes)
}
