package com.bromano.mobile.perf.profilers

import com.bromano.mobile.perf.utils.shellQuote
import java.io.RandomAccessFile
import java.nio.file.Path

// Macrobenchmark stops the target before instrumentation returns. Watch on-device to avoid
// an adb round trip per poll, and never dump an app that was already running before the test.
internal fun withHeapDump(
    command: String,
    target: String,
    remote: String,
): String =
    $$"""
    pkg=$${shellQuote(target)}
    old=$(pidof -s "$pkg")
    $$command </dev/null &
    runner=$!
    while kill -0 "$runner" 2>/dev/null; do
        pid=$(pidof -s "$pkg")
        if [ -n "$pid" ] && [ "$pid" != "$old" ]; then
            # pidof can see the process before Activity Manager has attached the app.
            for attempt in 1 2 3 4 5; do
                if message=$(am dumpheap -g "$pid" $${shellQuote(remote)} 2>&1); then
                    echo MPERF_HEAP_OK >&2
                    break 2
                fi
                echo "$message" >&2
                case "$message" in *"Unknown process"*) ;; *) break ;; esac
                sleep 0.1
                [ "$(pidof -s "$pkg")" = "$pid" ] || break
            done
            break
        fi
        sleep 0.05
    done
    wait "$runner"
    """.trimIndent()

internal fun validateHeapDump(path: Path) {
    RandomAccessFile(path.toFile(), "r").use { file ->
        val header = ByteArray(19)
        file.readFully(header)
        check(header.decodeToString() == "JAVA PROFILE 1.0.3\u0000") { "Invalid Android HPROF header" }
        // ART terminates a segmented dump with a nine-byte HEAP_DUMP_END record.
        file.seek(file.length() - 9)
        check(file.read() == 0x2c && file.skipBytes(4) == 4 && file.readInt() == 0) { "Incomplete Android heap dump" }
    }
}
