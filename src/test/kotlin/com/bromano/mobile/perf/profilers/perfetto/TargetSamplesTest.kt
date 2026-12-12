package com.bromano.mobile.perf.profilers.perfetto

import com.bromano.mobile.perf.utils.Logger
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.terminal.Terminal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TargetSamplesTest {
    private val previous = Logger.term
    private val terminal = mock<Terminal>().also { Logger.term = it }
    private val path = Path.of("capture.perfetto-trace")

    @AfterEach fun restoreTerminal() {
        Logger.term = previous
    }

    @Test fun `device-wide loss warns without rejecting valid target stacks`() {
        reportTargetSamples(path, "app", "stacks,lost,named,targets,problems,timeline\n449,2625,449,1,0,1\n")
        verify(terminal).println(TextColors.yellow("Perfetto lost 2625 CPU profiling records device-wide. Loss per process is unknown."))
        verify(terminal).println("Target samples with call stacks: 449")
    }

    @Test fun `no device loss reports only the target stack count`() {
        reportTargetSamples(path, "app", "12,0,12,1,0,1\n")
        verify(terminal).println("Target samples with call stacks: 12")
        verifyNoMoreInteractions(terminal)
    }

    @Test fun `lost records cannot satisfy the target stack requirement`() {
        val failure = assertFailsWith<PrintMessage> { reportTargetSamples(path, "app", "0,10,0,1,0,1\n") }
        assertEquals(1, failure.statusCode)
        assertContains(failure.message.orEmpty(), "No sampled stacks for app")
    }

    @Test fun `default checks distinguish a missing target from missing symbols and data loss`() {
        reportTargetSamples(path, "wrong.app", "0,0,0,0,0,1", requireSamples = false)
        verify(terminal).println(TextColors.yellow("No process named wrong.app in the trace. Check the package and device."))
        reportTargetSamples(path, "app", "5,0,2,1,3,1", requireSamples = false)
        verify(terminal).println(TextColors.yellow("Trace Processor reported errors or data loss. The timeline may be incomplete."))
        verify(terminal).println(TextColors.yellow("3 of 5 target samples have an unnamed leaf frame."))
    }

    @Test fun `timeline-only traces do not need samples`() {
        reportTargetSamples(path, "app", "0,0,0,1,0,1", requireSamples = false, sampling = false)
        verifyNoMoreInteractions(terminal)
    }

    @Test fun `invalid or empty trace warns by default and fails strict checks`() {
        for (csv in listOf("malformed", "0,0,0,0,0,0")) {
            assertFailsWith<PrintMessage> { reportTargetSamples(path, "app", csv) }
        }
        reportTargetSamples(path, "app", "malformed", requireSamples = false)
        verify(terminal).println(TextColors.yellow("No usable Perfetto timeline. Kept $path"))
    }
}
