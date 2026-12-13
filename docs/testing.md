# Testing mperf

Run `scripts/test.sh host` for local checks. Ready PRs run host checks. After the main build passes,
CI checks affected device platforms against the last successful main push. This covers changes from
superseded runs. Shared code, unfamiliar paths and unavailable base commits trigger both platforms.
Use **CI - Build → Run workflow** to test both platforms on a branch before merging.
The release workflow checks the exact main commit and runs any skipped device jobs before publishing.

## Physical device checks

[Check readiness and run the physical suite](device-readiness.md) on a selected Android device or
iPhone from a local checkout. These commands require explicit device details and run outside normal CI.
They are excluded from `scripts/test.sh all`.

## Manual compatibility checks

Use **Actions → Device compatibility → Run workflow**. No schedule runs these tests.
Select `android`, `ios`, `both` or `physical`. The last option uses dedicated Android hardware.

| Target | Coverage |
| --- | --- |
| Android emulator | Select API 29, 33, 35, 36 or 37, or `matrix` for all five. Each emulator uses 4 KiB kernel pages. |
| iOS Simulator | Select the oldest, newest or both available iPhone runtimes supporting iOS 17+. A runner with only one runtime exercises it once. |
| Android hardware | Choose the actual API and kernel page size. A genuine 16 KiB run requires ARM64 and matching userspace and kernel page sizes. |

Android `profilers` tests discovery, ad hoc captures, and Macrobenchmark, including a heap dump. The `faults` suite
needs the NDK and root access. `compatibility` combines both. The workflow checks the expected API and page size
before installing fixtures. For local runs, use an explicit serial and a dedicated emulator or test device.

```bash
scripts/run-android-integration.sh "$ANDROID_SERIAL" 37 4096 emulator profilers
scripts/run-android-integration.sh "$ANDROID_SERIAL" 35 16384 physical compatibility
```

The physical workflow only runs from main when `MPERF_PHYSICAL_CI_ENABLED=true` and the
`rooted-device-compatibility` environment grants access to a runner labelled `mperf-rooted-android`.
Set `MPERF_ANDROID_SERIAL` to its dedicated device. Configure any needed root access in advance.
The runner never changes its kernel page size. Keep physical captures on the trusted host.

For iOS, use `scripts/test.sh ios` for launch, attach and conversion. Set `IOS_SIMULATOR_UDID` to choose
a runtime. `scripts/select-ios-simulators.sh both` prints one UDID per selected runtime.
Explicitly select `ios_faults` or run `scripts/test.sh ios.faults` for startup analysis. The raw Instruments VM trace
includes other host processes. The manual workflow keeps these captures off artifact storage.

Before profiling a physical iPhone, run `scripts/check-ios-device.sh "$IOS_DEVICE_UDID" "$BUNDLE_ID"` on a Mac
with Xcode and jq. It checks that Instruments lists the paired device and that devicectl can find the installed app.
It does not install an app, change device settings or start a recording.

## Offline startup analysis and performance budgets

Run `scripts/test.sh replay`, `scripts/test.sh replay.android` or `scripts/test.sh replay.ios` on macOS or Linux
with JDK 21, Python 3.9+ and SQLite. Android uses the pinned native Perfetto processor, downloaded on first use.
No device or Xcode is needed. To check an installed launcher, run
`python3 scripts/test-replay.py /path/to/mperf --benchmark`.

The inputs in `src/test/resources/golden` are synthetic. They contain no device recordings or user paths.

* Android pairs a Perfetto-readable systrace startup span with 4 KiB mapping data and timestamped faults.
  The APK stores the 512-byte DEX from `AndroidParityTest.dex()` followed by 16 KiB of zero-filled resources.
  A fault at offset 377 is in `example.Startup.start`. The report must exclude another PID and a fault at
  the first frame cutoff.
* iOS uses Instruments VM XML with repeated references and a 1 KiB Mach-O image from `IosMachOTest.machoFixture()`.
  The code and constant share a 16 KiB page. Only the code offset should receive an exact symbol.
  Neither fixture binary is a runnable app.

The first replay checks the report and primes the native tool cache. CI then replays 3,072 events per platform.
Each packaged invocation must finish in 12 seconds with at most 640 MiB peak RSS and a 10 MiB HTML report.
Wall time includes JVM startup and report generation. Peak RSS is the process high-water mark reported by
`wait4`. These limits catch large regressions on shared hosts. Compare multiple local runs for smaller changes.

## Validate a release candidate locally

Build a versioned JAR and checksum, then run the same installation and replay check as the release workflow.
These commands create local files only.

```bash
./gradlew -PreleaseVersion=0.0.1-rc.1 shadowJar
jar=build/libs/mperf-0.0.1-rc.1-all.jar
shasum -a 256 "$jar" > "$jar.sha256"
scripts/test-install.sh "$jar"
```

The check installs a synthetic previous version in a temporary directory, rejects a broken upgrade, installs
the exact candidate through the versioned installer, checks both platform aliases and processes both golden
captures using the installed launcher. It uninstalls the temporary artifacts before returning.
