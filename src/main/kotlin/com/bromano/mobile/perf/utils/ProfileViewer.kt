package com.bromano.mobile.perf.utils

/**
 * Supported formats for files to be opened in
 *
 * Some files can be opened in different viewers.
 */
enum class ProfileViewer {
    /**
     * Perfetto UI
     */
    PERFETTO,

    /**
     * Firefox Profiler UI
     */
    FIREFOX,

    /**
     * iOS Instruments app
     */
    INSTRUMENTS,

    /** Save locally without opening a viewer or uploading. */
    NONE,
}
