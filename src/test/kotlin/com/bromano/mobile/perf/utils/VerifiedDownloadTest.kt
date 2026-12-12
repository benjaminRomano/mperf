package com.bromano.mobile.perf.utils

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VerifiedDownloadTest {
    @Test
    fun `retries service outage but fails immediately for a missing artifact`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val attempts = AtomicInteger()
        server.createContext("/") { request ->
            request.use {
                val status =
                    when (attempts.incrementAndGet()) {
                        1 -> 503
                        2 -> 200
                        else -> 404
                    }
                it.sendResponseHeaders(status, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/artifact"
            openDownload(url).close()
            assertEquals(2, attempts.get())
            assertFailsWith<IOException> { openDownload(url) }
            assertEquals(3, attempts.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `downloadVerified writes content when checksum matches`() {
        val source = createTempFile("download-source", ".bin")
        val target = createTempFile("download-target", ".bin")
        val content = "verified".encodeToByteArray()
        Files.write(source, content)

        downloadVerified(source.toUri().toString(), target, sha256(content))

        assertEquals("verified", Files.readString(target))
    }

    @Test
    fun `downloadVerified throws when checksum does not match`() {
        val source = createTempFile("download-source", ".bin")
        val target = createTempFile("download-target", ".bin")
        Files.writeString(source, "tampered")

        assertFailsWith<IllegalArgumentException> {
            downloadVerified(source.toUri().toString(), target, "deadbeef")
        }
    }
}
