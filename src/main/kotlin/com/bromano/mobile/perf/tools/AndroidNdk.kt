package com.bromano.mobile.perf.tools

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name

internal object AndroidNdk {
    fun find(): Path {
        listOfNotNull(System.getenv("ANDROID_NDK_HOME"), System.getenv("ANDROID_NDK_ROOT"))
            .map { Path.of(it) }
            .firstOrNull(Path::isDirectory)
            ?.let { return it }
        val sdk =
            listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
                .firstOrNull()
                ?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), "Library", "Android", "sdk")
        val root = sdk.resolve("ndk")
        require(root.isDirectory()) { "Android NDK not found; install one or set ANDROID_NDK_HOME" }
        return Files.list(root).use { paths ->
            paths
                .filter { it.isDirectory() }
                .max { left, right -> compareVersions(versionKey(left.name), versionKey(right.name)) }
                .orElseThrow { IllegalStateException("No Android NDK installed under $root") }
        }
    }

    private fun versionKey(value: String): List<Int> = Regex("\\d+").findAll(value).map { it.value.toInt() }.toList()

    private fun compareVersions(
        left: List<Int>,
        right: List<Int>,
    ): Int {
        repeat(maxOf(left.size, right.size)) { index ->
            val comparison = (left.getOrElse(index) { 0 }).compareTo(right.getOrElse(index) { 0 })
            if (comparison != 0) return comparison
        }
        return 0
    }

    fun compiler(
        ndk: Path,
        abi: String,
        sdk: Int,
    ): Path {
        val host =
            when {
                System.getProperty("os.name").startsWith("Mac") -> "darwin"
                System.getProperty("os.name").startsWith("Windows") -> "windows"
                else -> "linux"
            }
        val prebuilt =
            Files.list(ndk.resolve("toolchains/llvm/prebuilt")).use { paths ->
                paths.filter { it.fileName.toString().startsWith(host) }.findFirst().orElseThrow()
            }
        val prefix =
            mapOf(
                "arm64-v8a" to "aarch64-linux-android",
                "armeabi-v7a" to "armv7a-linux-androideabi",
                "x86_64" to "x86_64-linux-android",
                "x86" to "i686-linux-android",
            )[abi] ?: error("Unsupported Android ABI: $abi")
        val exact = prebuilt.resolve("bin/$prefix${maxOf(21, sdk)}-clang")
        if (Files.exists(exact)) return exact
        return Files.list(prebuilt.resolve("bin")).use { paths ->
            paths
                .filter { it.fileName.toString().matches(Regex("$prefix\\d+-clang")) }
                .max(Comparator.comparingInt { Regex("(\\d+)-clang$").find(it.name)!!.groupValues[1].toInt() })
                .orElseThrow { IllegalStateException("No $prefix compiler in $prebuilt") }
        }
    }
}
