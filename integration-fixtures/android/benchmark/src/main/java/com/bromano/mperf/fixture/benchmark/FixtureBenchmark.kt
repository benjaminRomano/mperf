package com.bromano.mperf.fixture.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FixtureBenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startup() = measure(StartupMode.COLD)

    @Test
    fun warmStartup() = measure(StartupMode.WARM)

    private fun measure(mode: StartupMode) =
        benchmarkRule.measureRepeated(
            packageName = "com.bromano.mperf.fixture",
            metrics = listOf(StartupTimingMetric()),
            compilationMode = CompilationMode.None(),
            startupMode = mode,
            iterations = 1,
            setupBlock = { pressHome() },
            measureBlock = {
                startActivityAndWait()
                check(device.wait(Until.hasObject(By.desc("mperf fixture ready")), 10_000)) {
                    "Fixture did not finish its fully drawn frame"
                }
            },
        )
}
