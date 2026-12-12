package com.bromano.mobile.perf.profilers.method

import com.bromano.mobile.perf.utils.Adb
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.nio.file.Files
import java.nio.file.Path

class MethodProfilerTest {
    @Test
    fun `execute starts and stops tracing when app running`() {
        val pkg = "com.example.app"
        val out: Path = Files.createTempFile("method", ".trace")

        val adb =
            mock<Adb> {
                on { isRunning(eq(pkg)) } doReturn true
                // Wall-clock method tracing is supported starting with Android 15 (API 35).
                on { sdkVersion } doReturn 35
                on { shell(eq("stat -c %s \"/data/local/tmp/method.trace\""), eq(true), any()) } doReturn "128"
            }

        val profiler = MethodProfiler(adb, awaitStop = { /* end immediately */ })

        profiler.execute(pkg, out)

        // start tracing with streaming and clock type on SDK 34+
        verify(adb).shell(eq("am profile start --streaming --clock-type wall $pkg /data/local/tmp/method.trace"), any(), any())
        // stop via am profile stop <pkg>
        verify(adb).shell(eq("am profile stop $pkg"), any(), any())
        // pulled the trace
        verify(adb).pull(eq("/data/local/tmp/method.trace"), eq(out.toString()))
    }

    @Test
    fun `execute cold start uses start-profiler and stop-profiler`() {
        val pkg = "com.example.app"
        val component = "$pkg/.MainActivity"
        val out: Path = Files.createTempFile("method2", ".trace")

        val adb =
            mock<Adb> {
                on { isRunning(eq(pkg)) } doReturn false
                on { resolveLaunchableActivity(eq(pkg)) } doReturn component
                on { shell(eq("stat -c %s \"/data/local/tmp/method.trace\""), eq(true), any()) } doReturn "128"
            }

        val profiler = MethodProfiler(adb, awaitStop = { /* end immediately */ })

        profiler.execute(pkg, out)

        verify(adb).shell(eq("am start --start-profiler /data/local/tmp/method.trace --streaming \"$component\""), any(), any())
        verify(adb).shell(eq("am profile stop $pkg"), any(), any())
        verify(adb).pull(eq("/data/local/tmp/method.trace"), eq(out.toString()))
    }
}
