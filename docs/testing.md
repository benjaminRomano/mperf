# Testing mperf

Run `scripts/test.sh host` for host checks. The ordinary CI build always runs. Device jobs use the PR merge tree
or the full push diff. Shared code, unfamiliar paths and unavailable base commits trigger both platforms.
The release workflow checks the exact main commit and runs any skipped device jobs before publishing.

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
