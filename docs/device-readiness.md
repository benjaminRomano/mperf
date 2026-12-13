# Check a profiling device

Run `mperf doctor` before recording. Start with the host tools or supply an explicit Android serial or
iOS UDID to inspect one target. Without `--device`, doctor checks only the host, even with a configured
device. It never records, requests root, installs software, starts an app or changes cache state.

```bash
mperf doctor --platform android
mperf doctor --platform android --device "$ANDROID_SERIAL" --package com.example.app
mperf doctor --platform ios
mperf doctor --platform ios --device "$IOS_DEVICE_UDID" --bundle com.example.app
```

With a device selected, the app ID defaults to the matching entry in `~/.mperf/config.yml`.
An unavailable device, missing required tool or failed app lookup exits nonzero. An optional capability
can be unavailable while other profilers still work. Check the line for the recording you need.

## Android

* Authorize USB debugging and wait for boot to finish. Check the API, ABI and shell UID.
* Perfetto CPU sampling needs Android 13+ and a profileable or debuggable app. Older devices can
  record timelines. Use `--require-samples` on an actual Perfetto capture to verify app stacks.
* An instrumentation runner count only indicates what is installed. Install your benchmark APK
  and verify that the app permits heap dumps before using the memory preset.
* Startup and I/O fault recording needs root, an Android NDK compiler for the target ABI and matching
  kernel and userspace page sizes. Set `ANDROID_NDK_HOME` if the NDK is outside the SDK.
  Doctor checks the current shell and leaves `adb root` and `su` untouched. A non-root UID can
  therefore appear on a device that supports elevated recording. Kernel policy and cold-cache
  verification are checked during capture.

## iOS

Select full Xcode and check that it lists Time Profiler, Allocations and Virtual Memory Trace.
Boot the Simulator in Xcode. For an iPhone, unlock and pair it, enable Developer Mode and pass its
hardware UDID. The phone must appear in Instruments and `devicectl` must be able to find the app.

Simulator VM recordings can include other processes on the Mac. Stock physical devices cannot
confirm a cold app-file cache. Keep raw traces private. See the [startup guide](startup.md) for
capture settings and the [test suites](testing.md) for local fixture checks.

## Validate a physical device on demand

Use a dedicated test device. These local commands start apps and keep sensitive traces on the host.
They are separate from the normal test suites. Run them from a source checkout with JDK 21.

### Android

Supply the device's actual API level and kernel page size in bytes. The runner checks the device type,
ABI and both page sizes before installing the fixture and benchmark APKs.

```bash
scripts/test-physical.sh android "$ANDROID_SERIAL" 37 4096 profilers
```

The `profilers` suite checks trace markers, target stacks on supported devices, method tracing, Simpleperf
and a heap dump. It keeps traces under `build/integration-artifacts/android-run.*/` and discards the heap
dump after validation. For a dedicated rooted device with the NDK installed on the host, select `faults`
to check app-file eviction, I/O evidence and startup attribution. This may restart adb and drops the page
cache on the device. Choose `compatibility` for both suites.

### iPhone

Use a paired iPhone with a development build installed. You need Xcode, jq and Python 3 on the Mac.
Pass the exact bundle ID and executable name from the app's Info.plist. Close the app before starting.

```bash
scripts/test-physical.sh ios "$IOS_DEVICE_UDID" com.example.demo Demo cpu
scripts/test-physical.sh ios "$IOS_DEVICE_UDID" com.example.demo Demo faults build/Demo.app
```

The default `cpu` check records six seconds of Time Profiler, converts the trace, then checks the
recording's table of contents and sample stacks for the launched PID. The optional `faults` check
terminates and relaunches the app to collect device-wide VM and CPU activity without cache changes.
Supply the exact installed build's local `.app` for offline UUID matching. This step leaves the installed
app in place. It requires app CPU samples, attributed pages and a generated report. If those signals
are absent or the phone restricts recording, inspect the evidence under `artifacts/physical/`.
