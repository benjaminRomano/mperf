package com.bromano.mobile.perf

import com.bromano.mobile.perf.commands.DoctorCommand
import com.bromano.mobile.perf.commands.PruneCommand
import com.bromano.mobile.perf.commands.StartupCommand
import com.bromano.mobile.perf.commands.android.AndroidCollectCommand
import com.bromano.mobile.perf.commands.android.AndroidCommand
import com.bromano.mobile.perf.commands.android.AndroidStartCommand
import com.bromano.mobile.perf.commands.faults.AnalyzeCommand
import com.bromano.mobile.perf.commands.faults.AndroidFaultsCommand
import com.bromano.mobile.perf.commands.faults.FaultsCommand
import com.bromano.mobile.perf.commands.faults.IosFaultsCommand
import com.bromano.mobile.perf.commands.ios.ConvertCommand
import com.bromano.mobile.perf.commands.ios.IosCommand
import com.bromano.mobile.perf.commands.ios.IosStartCommand
import com.bromano.mobile.perf.faults.BundledFaultEngine
import com.bromano.mobile.perf.faults.FaultEngine
import com.bromano.mobile.perf.profilers.ProfilerExecutor
import com.bromano.mobile.perf.profilers.ProfilerExecutorImpl
import com.bromano.mobile.perf.profilers.instruments.InstrumentsProfiler
import com.bromano.mobile.perf.profilers.instruments.InstrumentsProfilerOptions
import com.bromano.mobile.perf.profilers.method.MethodProfiler
import com.bromano.mobile.perf.profilers.perfetto.PerfettoProfiler
import com.bromano.mobile.perf.profilers.simpleperf.SimpleperfProfiler
import com.bromano.mobile.perf.utils.Adb
import com.bromano.mobile.perf.utils.ProfileOpener
import com.bromano.mobile.perf.utils.Shell
import com.bromano.mobile.perf.utils.ShellExecutor
import com.bromano.mobile.perf.utils.XcodeUtils
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands

class MobilePerfCommand : CliktCommand() {
    override fun help(context: Context) = "A CLI for mobile performance testing"

    override fun run() = Unit
}

fun main(args: Array<String>) {
    val config = readConfig()
    val shell = ShellExecutor()
    val profileOpener = ProfileOpener(shell, config.traceHostUrl, config.perfettoUrl)
    val profilerExecutor =
        ProfilerExecutorImpl(
            mapOf(
                ProfilerFormat.PERFETTO to { shell, device, options ->
                    (options as PerfettoOptions).let {
                        PerfettoProfiler(
                            Adb(device, shell),
                            it.configPb,
                            it.sampleStacks,
                            it.requireSamples,
                        )
                    }
                },
                ProfilerFormat.SIMPLEPERF to { shell, device, options ->
                    SimpleperfProfiler(shell, Adb(device, shell), options as SimpleperfOptions)
                },
                ProfilerFormat.METHOD to { shell, device, _ -> MethodProfiler(Adb(device, shell)) },
                ProfilerFormat.INSTRUMENTS to { shell, device, options ->
                    (options as InstrumentsOptions).let {
                        InstrumentsProfiler(
                            XcodeUtils(device, shell),
                            InstrumentsProfilerOptions(
                                it.template,
                                it.instruments,
                                it.timeLimit,
                            ),
                        )
                    }
                },
            ),
            profileOpener,
        )

    createRootCommand(shell, config, profilerExecutor, profileOpener).main(args)
}

fun createRootCommand(
    shell: Shell,
    config: Config,
    profilerExecutor: ProfilerExecutor,
    profileOpener: ProfileOpener,
    faultEngine: FaultEngine = BundledFaultEngine(),
) = MobilePerfCommand()
    .subcommands(
        StartupCommand(shell, config, profilerExecutor, profileOpener, faultEngine),
        AnalyzeCommand(),
        PruneCommand(),
        DoctorCommand(shell, config),
        FaultsCommand().subcommands(
            AndroidFaultsCommand(shell, config, faultEngine),
            IosFaultsCommand(shell, config, faultEngine),
        ),
        IosCommand().subcommands(
            IosStartCommand(shell, config, profilerExecutor),
            ConvertCommand(profileOpener),
        ),
        AndroidCommand().subcommands(
            AndroidStartCommand(shell, config, profilerExecutor),
            AndroidCollectCommand(shell, config, profileOpener),
        ),
    )
