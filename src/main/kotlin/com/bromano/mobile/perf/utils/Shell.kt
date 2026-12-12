package com.bromano.mobile.perf.utils

import java.io.InputStream
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Quote one argument for a POSIX-compatible shell command. */
internal fun shellQuote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

class ShellCommandException(
    command: String,
    val exitCode: Int,
    stderr: String,
) : RuntimeException("Command, `$command`, failed with exit code $exitCode: $stderr")

/**
 * Wrapper around operations that interact with shell.
 *
 * This utility class is designed to support testability of shell invocations.
 *
 * TODO: This abstraction is dubious.
 */
interface Shell {
    /** Run an argument vector without host-shell interpretation, retaining status and both streams. */
    fun runArguments(
        command: List<String>,
        check: Boolean = true,
        timeout: Duration = Duration.ofSeconds(30),
    ): CommandResult

    /**
     * Run command with output returned as a string
     *
     * @param ignoreErrors whether to ignore non-zero exit code
     * @return stdout output as string
     */
    fun runCommand(
        command: String,
        ignoreErrors: Boolean = false,
    ): String

    /**
     * Run a given command
     */
    fun runCommand(
        /**
         * Command to run
         */
        command: String,
        /**
         * Whether to ignore non-zero exit codes
         */
        ignoreErrors: Boolean = false,
        /**
         * Whether to run using shell (adds support for piping, env variables)
         */
        shell: Boolean = true,
        /**
         * Whether to print out to stdout or pipe into output
         */
        redirectOutput: ProcessBuilder.Redirect = ProcessBuilder.Redirect.PIPE,
        /**
         * Whether to print out to stderr or pipe into output
         */
        redirectError: ProcessBuilder.Redirect = ProcessBuilder.Redirect.INHERIT,
    ): String

    /**
     * Select choice from a set of options.
     *
     * If an empty list is provided
     * @return returns null if empty list was provided or the option selected
     */
    fun selectChoice(
        choices: List<String>,
        prompt: String? = null,
    ): String?

    /**
     * Open file or URL using user's preferred app
     */
    fun open(url: String)

    /**
     * Get list of connected devices
     */
    fun getConnectedAndroidDevices(): List<String>

    /** Start a shell process for long-running commands and return the Process handle. */
    fun startProcess(command: String): Process

    /** Wait for a process to complete. */
    fun waitFor(process: Process)

    /** Wait for a process to complete with timeout. */
    fun waitFor(
        process: Process,
        timeout: Long,
        unit: TimeUnit,
    ): Boolean

    /**
     * Create a Process Builder
     */
    fun newProcessBuilder(command: String): ProcessBuilder
}

open class ShellExecutor : Shell {
    override fun runArguments(
        command: List<String>,
        check: Boolean,
        timeout: Duration,
    ): CommandResult = Processes.run(command, check = check, timeout = timeout)

    private fun systemShell(): String = System.getenv("SHELL")?.takeIf { it.isNotBlank() } ?: "/bin/bash"

    override fun newProcessBuilder(command: String): ProcessBuilder = ProcessBuilder(listOf(systemShell(), "-c", command))

    override fun startProcess(command: String): Process =
        ProcessBuilder(listOf(systemShell(), "-c", command))
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()

    override fun waitFor(process: Process) {
        process.waitFor()
    }

    override fun waitFor(
        process: Process,
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = process.waitFor(timeout, unit)

    override fun runCommand(
        command: String,
        ignoreErrors: Boolean,
    ): String = runCommand(command, ignoreErrors = ignoreErrors, redirectOutput = ProcessBuilder.Redirect.PIPE)

    /**
     * Run given command with output returned as a string
     */
    private data class CommandStreams(
        val stdout: String,
        val stderr: String,
    )

    private fun stripTrailingLineTerminators(value: String): String = value.trimEnd('\r', '\n')

    private fun executeCommand(
        command: String,
        ignoreErrors: Boolean = false,
        shell: Boolean = true,
        redirectOutput: ProcessBuilder.Redirect = ProcessBuilder.Redirect.INHERIT,
        redirectError: ProcessBuilder.Redirect = ProcessBuilder.Redirect.INHERIT,
    ): CommandStreams {
        val cmds =
            if (shell) {
                arrayOf(systemShell(), "-c", command)
            } else {
                arrayOf(command)
            }

        val proc =
            ProcessBuilder(*cmds)
                .apply {
                    redirectError(redirectError)
                    redirectOutput(redirectOutput)
                }.redirectInput(ProcessBuilder.Redirect.INHERIT)
                .start()

        val stdout =
            if (redirectOutput == ProcessBuilder.Redirect.PIPE) {
                StringBuilder()
            } else {
                null
            }
        val stderr =
            if (redirectError == ProcessBuilder.Redirect.PIPE) {
                StringBuilder()
            } else {
                null
            }

        fun streamReader(
            input: InputStream,
            destination: StringBuilder?,
        ) = thread(start = true, isDaemon = true) {
            input.bufferedReader().use { reader ->
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                var charsRead = reader.read(buffer)
                while (charsRead >= 0) {
                    if (destination != null && charsRead > 0) {
                        destination.append(buffer, 0, charsRead)
                    }
                    charsRead = reader.read(buffer)
                }
            }
        }

        val stdoutReader = streamReader(proc.inputStream, stdout)
        val stderrReader = streamReader(proc.errorStream, stderr)
        val exitCode = proc.waitFor()
        stdoutReader.join()
        stderrReader.join()

        if (exitCode != 0 && !ignoreErrors) {
            throw ShellCommandException(command, exitCode, stripTrailingLineTerminators(stderr?.toString().orEmpty()))
        }

        return CommandStreams(
            stdout = stripTrailingLineTerminators(stdout?.toString().orEmpty()),
            stderr = stripTrailingLineTerminators(stderr?.toString().orEmpty()),
        )
    }

    override fun runCommand(
        command: String,
        ignoreErrors: Boolean,
        shell: Boolean,
        redirectOutput: ProcessBuilder.Redirect,
        redirectError: ProcessBuilder.Redirect,
    ): String {
        val streams = executeCommand(command, ignoreErrors, shell, redirectOutput, redirectError)

        return when {
            redirectOutput == ProcessBuilder.Redirect.PIPE -> streams.stdout
            redirectError == ProcessBuilder.Redirect.PIPE -> streams.stderr
            else -> ""
        }
    }

    override fun open(url: String) {
        val os = System.getProperty("os.name")
        when {
            os.startsWith("Linux") -> runCommand("xdg-open ${shellQuote(url)}")
            else -> runCommand("open ${shellQuote(url)}")
        }
    }

    /**
     * Prompt user to select a choice from list of options
     */
    override fun selectChoice(
        choices: List<String>,
        prompt: String?,
    ): String? {
        if (choices.isEmpty()) {
            return null
        } else if (choices.size == 1) {
            return choices[0]
        }

        var choice = -1
        while (choice <= 0 || choice > choices.size) {
            println(choices.mapIndexed { i, item -> "[${i + 1}] $item" }.joinToString("\n"))
            print(prompt ?: "Select a choice: ")
            choice = (readlnOrNull() ?: return null).toIntOrNull() ?: -1
        }

        return choices[choice - 1]
    }

    override fun getConnectedAndroidDevices(): List<String> {
        val output = runCommand("adb devices")
        return output
            .lines()
            .drop(1)
            .mapNotNull { line ->
                val parts = line.split("\t")
                val serial = parts.firstOrNull()?.trim().orEmpty()
                val state = parts.getOrNull(1)?.trim().orEmpty()
                serial.takeIf { it.isNotBlank() && state == "device" }
            }
    }
}
