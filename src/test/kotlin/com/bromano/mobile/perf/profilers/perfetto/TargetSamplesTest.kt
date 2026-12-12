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
        reportTargetSamples(path, "app", "stacks,lost\n449,2625\n")
        verify(terminal).println(TextColors.yellow("Perfetto lost 2625 CPU profiling records device-wide. Loss per process is unknown."))
        verify(terminal).println("Target samples with call stacks: 449")
    }

    @Test fun `no device loss reports only the target stack count`() {
        reportTargetSamples(path, "app", "12,0\n")
        verify(terminal).println("Target samples with call stacks: 12")
        verifyNoMoreInteractions(terminal)
    }

    @Test fun `lost records cannot satisfy the target stack requirement`() {
        val failure = assertFailsWith<PrintMessage> { reportTargetSamples(path, "app", "0,10\n") }
        assertEquals(1, failure.statusCode)
        assertContains(failure.message.orEmpty(), "No sampled stacks for app")
    }
}
