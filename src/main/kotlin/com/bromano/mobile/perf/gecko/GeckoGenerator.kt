package com.bromano.mobile.perf.gecko

// The multiplier used for estimating whether the thread is idle instead of preempted or blocked
const val THREAD_IDLE_MULTIPLIER = 5

/**
 * Generate a Gecko File
 */
object GeckoGenerator {
    fun getLibraryPathForSymbol(
        libraryList: List<Library>,
        symbol: SymbolEntry,
    ): String? {
        if (symbol.address == ULong.MAX_VALUE) return null
        val position = libraryList.binarySearchBy(symbol.address) { it.loadAddress }
        // A negative result encodes the insertion point. The previous image owns this range.
        return libraryList.getOrNull(if (position >= 0) position else -position - 2)?.path
    }

    fun createGeckoProfile(
        app: String?,
        samples: List<InstrumentsSample>,
        symbolsInfo: List<Library>,
        timeProfilerSettings: InstrumentsSettings,
    ): GeckoProfile {
        val interval = if (timeProfilerSettings.highFrequency) 1.0 else 5.0

        val symbolsByProcess = symbolsInfo.groupBy { it.pid }
        val threads =
            samples
                .groupBy {
                    it.thread.pid to it.thread.tid
                }.map { (processAndThreadId, samples) ->
                    val (processId, threadId) = processAndThreadId
                    val processSymbols = symbolsByProcess[processId].orEmpty()
                    val frameTable = mutableListOf<GeckoFrame>()
                    val stackTable = mutableListOf<GeckoStack>()
                    val stringTable = mutableListOf<String>()

                    val frameMap = mutableMapOf<String, Long>()
                    // Stored as (stackPrefixId, frameId)
                    val stackMap = mutableMapOf<Pair<Long?, Long>, Long>()

                    var priorSample: InstrumentsSample? = null

                    val geckoSamples =
                        samples.sortedBy { it.sampleTime }.flatMap {
                            // Intern Frame
                            val frameIds =
                                it.backtrace.map { frame ->
                                    frameMap.getOrPut(frame.name) {
                                        val frameId = frameTable.size.toLong()
                                        stringTable.add(frame.name)
                                        frameTable.add(
                                            GeckoFrame(
                                                stringId = frameId,
                                                category =
                                                    getLibraryCategory(
                                                        app,
                                                        frame,
                                                        getLibraryPathForSymbol(processSymbols, frame),
                                                    ),
                                            ),
                                        )
                                        frameId
                                    }
                                }

                            // Intern Stacks
                            var prefixId: Long? = null
                            frameIds.reversed().forEach { frameId ->
                                prefixId =
                                    stackMap.getOrPut(Pair(prefixId, frameId)) {
                                        val stackId = stackTable.size.toLong()
                                        stackTable.add(
                                            GeckoStack(
                                                prefixId,
                                                frameId,
                                            ),
                                        )
                                        stackId
                                    }
                            }

                            val geckoSample =
                                GeckoSample(
                                    stackId = prefixId,
                                    timeMs = it.sampleTime,
                                )

                            if (timeProfilerSettings.hasThreadStates) {
                                return@flatMap listOf(geckoSample)
                            }

                            // Without idle thread states, we cannot differentiate idle vs. pre-emprted, runnable or blocked states.
                            // Thus, we will over-represent the last callstack's weight when the thread transitions to idle.
                            // To mitigate this, we use a heuristic that if we haven't received a sample in a while, thre thread is
                            // likely idle, and we will automatically insert an idle sample.
                            val newGeckoSamples =
                                priorSample?.let { prior ->
                                    val priorSampleEndTime = prior.sampleTime + prior.weightMs
                                    val delta = it.sampleTime - priorSampleEndTime
                                    if (delta > interval * THREAD_IDLE_MULTIPLIER) {
                                        listOf(
                                            GeckoSample(
                                                stackId = null,
                                                timeMs = priorSampleEndTime,
                                            ),
                                            geckoSample,
                                        )
                                    } else {
                                        null
                                    }
                                } ?: listOf(geckoSample)

                            priorSample = it
                            newGeckoSamples
                        }

                    GeckoThread(
                        name = samples.firstOrNull()?.thread?.threadName ?: "<unknown>",
                        tid = threadId,
                        pid = processId.toLong(),
                        samples = GeckoSamples(data = geckoSamples.map { it.toData() }),
                        stringTable = stringTable,
                        frameTable = GeckoFrameTable(data = frameTable.map { it.toData() }),
                        stackTable = GeckoStackTable(data = stackTable.map { it.toData() }),
                    )
                }

        val traceStartTime = samples.minOfOrNull { it.sampleTime } ?: 0.0

        return GeckoProfile(
            meta = GeckoMeta(startTime = traceStartTime),
            threads = threads,
        )
    }

    private fun getLibraryCategory(
        app: String?,
        frame: SymbolEntry,
        library: String?,
    ): Int {
        if (frame.address == VIRTUAL_MEMORY_ADDR) {
            return VIRTUAL_MEMORY_CATEGORY
        } else if (library == null) {
            return OTHER_CATEGORY
        }
        return when {
            app != null && library.contains(app) -> USER_CATEGORY
            library.contains("/System/Library/") -> FRAMEWORK_CATEGORY
            library.contains("/Symbols/usr/") -> LIBRARY_CATEGORY
            library.startsWith("/usr") -> LIBRARY_CATEGORY
            else -> OTHER_CATEGORY
        }
    }
}
