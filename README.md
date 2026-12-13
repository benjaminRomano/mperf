# mperf — Mobile Performance CLI

Use `mperf` to record Android and iOS profiles, inspect startup page faults and compare app builds.
It collects Perfetto timelines and CPU samples, Android Runtime method traces, Simpleperf profiles
and Instruments recordings. View recordings in Perfetto, Firefox Profiler or Instruments.

[Check device readiness](docs/device-readiness.md) · [Investigate startup I/O](docs/startup.md) · [CLI reference](docs/cli.md) · [Testing](docs/testing.md)

## Requirements

- Java 21+ on macOS or Linux
- `curl`, Python 3 and either `sha256sum` or `shasum` for the installer
- Android SDK Platform Tools with `adb` on PATH for Android
- Full Xcode with an active developer directory on macOS for iOS

Simpleperf conversion for Firefox and the optional trace server also use Python 3.
The fault commands run without Python.

## Install

The installer adds `mperf`, `aperf` and `iperf` to `~/.local/bin` by default. Include that directory on PATH.

```bash
curl -fsSL https://raw.githubusercontent.com/benjaminromano/mperf/refs/heads/main/scripts/install.sh | bash
```

Use the companion script to remove the CLI and launcher aliases.

```bash
curl -fsSL https://raw.githubusercontent.com/benjaminromano/mperf/refs/heads/main/scripts/uninstall.sh | bash
```

### Manual Installation

Download the latest JAR from [GitHub Releases](https://github.com/benjaminromano/mperf/releases).
Add these aliases to your shell profile, such as `~/.zshrc` or `~/.bashrc`. Set `MPERF_JAR` to the download path.

```bash
# mperf CLI manual installation
MPERF_JAR="$HOME/tools/mperf/mperf-<version>-all.jar"

if [ -f "$MPERF_JAR" ]; then
  alias mperf="java -jar \"$MPERF_JAR\""
  alias aperf='mperf android'
  alias iperf='mperf ios'
fi
```

Reload your shell (`source ~/.zshrc`, `source ~/.bashrc`, etc.) and run `mperf --help` to verify.

## Quickstart

### Record an app or a benchmark

`aperf` runs `mperf android`. Use a profileable or debuggable app. Press Enter to stop an interactive
recording and open Perfetto. Add `--ui none` to keep the trace local without opening a viewer.

```bash
aperf start -p com.example.app
aperf collect -p com.example.app -t com.example.benchmark.StartupBenchmark#warmStartup
```

For Macrobenchmark, install the benchmark APK alongside the app. The CLI prompts for missing device
and runner choices. Use `--heap-dump` to collect a local heap dump during profiling and `--timing`
to measure a separate, unprofiled run first.

`iperf` runs `mperf ios`. On a Mac with Xcode, record an installed app in Instruments.

```bash
iperf start -b com.example.app --template "Time Profiler" --ui instruments
```

### Investigate startup

Record several launches on a dedicated rooted Android device or a booted iOS Simulator. The Android
collector drops the device page cache. The Simulator example leaves the Mac's cache untouched.

```bash
mperf startup --platform android -p com.example.app --runs 5 --compilation as-is -o session
mperf startup --platform ios --app build/Example.app --runs 5 --cache-policy none -o ios-session
```

Open `session/summary/index.html` or `ios-session/summary/index.html` to find recurring jumps between
code pages. Inspect an individual launch in `run-01/report.html`. The [startup guide](docs/startup.md)
covers the `io`, `cpu` and `memory` presets, offline comparisons with `mperf analyze`, suggested
Startup Profile rules and linker orders, and safe cleanup with `mperf prune`.
Run the [Android layout and overhead experiments](docs/experiments.md) on demand to check a rebuilt APK or estimate sampling cost.

For one detailed recording, use `mperf faults android` or `mperf faults ios`. Add `--cpu-samples`
to capture CPU stacks alongside faults. See the [CLI reference](docs/cli.md) for all options.

## Usage

### Startup Page Faults

`mperf faults` opens **Startup layout** in a self-contained HTML report. Start with the app's files or search
all mapped files by path or symbol. Each row represents one backing file. Its map uses byte offsets within that
file and the captured page size. The right edge is the end of observed coverage. The map separates faulted pages,
pages containing code, Android major faults or iOS file page-ins, and Android cache insertions when available.

**Code locality** compares consecutive first touches of code-containing pages within the same file. It groups
adjacent touched code pages, then ranks transitions between groups by shortest elapsed time, breaking ties by
largest offset distance. Select either page to see its contents and inspect the original fault and stack.
Use repeated launches and CPU samples to check which methods execute. The [startup guide](docs/startup.md)
shows how to evaluate candidates for a new code layout.

Android distinguishes DEX headers and metadata from instruction ranges, compiled ODEX methods and sized native
ELF functions. iOS uses UUID-matched file segments and symbol starts for the main image and loaded libraries.
A page-aligned Instruments address only identifies candidate names on that page. Missing or ambiguous mappings
remain visible in **Event explorer**, along with stacks, individual faults and supporting capture evidence.

Reports are written to `artifacts/faults/` by default. The first run extracts a
versioned analysis engine into `~/.mperf/cache/faults-engine/`. Capture orchestration, trace preprocessing, VDEX/DEX
validation, Instruments XML parsing, and report generation run in Kotlin. No Python or `uv` runtime is needed for
either fault command. Android and iOS use the same offline viewer and bundled Plotly assets.
Android preprocessing downloads the host's pinned Perfetto v58.2 native trace processor on first use, verifies its
size and SHA-256, and reuses the verified cache afterward. That first download requires network access.

In **Event explorer**, sources, plots, and the collapsible selected-fault dock scroll
independently. Stack charts start with all matching faults visible, with callers at the top and faulting frames below.
Use pinch or Ctrl+wheel to zoom, WASD to pan without changing selection and Escape to reset the viewport.
Each event has one row. Click a blue frame name to inspect its complete captured stack.
Android's all-source view excludes anonymous/unattributed pages from the analysis panels while retaining raw capture
totals. File-page coordinates are available only for an individual source. The Files axis compares separate files.

#### Android fault capture

The collector uses kernel `perf_event_open` page-fault events and `PERF_RECORD_MMAP2` mappings. It
attributes each fault to the mapped file and file offset, including APK entries and whole ODEX/VDEX files when pulled
artifacts are available. Android 10 and modern sectioned VDEX files are supported. Original `classes*.dex` boundaries
are labeled only when every ART-stored DEX location checksum matches the corresponding APK entry.

Android fault analysis ends at the first main-thread `reportFullyDrawn*` marker in the captured app process when
available, otherwise at Perfetto's first-frame timestamp. The marker's start timestamp is an exclusive cutoff shared
by faults, page-cache events, DWARF matching, and I/O context. `capture_metadata.json` records `startup.end_marker`
and `startup.first_frame_ts_end` so the selected window can be audited. Collection continues for `--settle-ms`
(default 750 ms) after initial display and state capture. Increase it for apps that report fully drawn later, for
example `--settle-ms 3000`. A marker outside the recorded trace cannot be selected.

Each row corresponds to a userspace fault delivered by the perf subsystem. The fault count can be lower
than the process-level `min_flt` and `maj_flt` counters in `/proc/<pid>/stat`. A separate tracepoint
records page-cache insertions by the app and background workers acting on the app's exact device and inode
pairs. These insertions count separately. Their timestamps cannot establish which insertion caused a fault.

Collection requires an emulator or device where the collector can run as root. A `userdebug` or `eng` build is
recommended. The command reads the exact online CPU list from sysfs, drops page cache through the privileged shell,
verifies app-file residency with `mincore` immediately before launch, and fails a strict cold-cache run when the
configured residency limit is exceeded. The default limit is zero. Some Android 16 emulator images keep a small,
repeatable set of APK pages resident even after global cache drop and file-scoped eviction. Such runs fail the default check.
Allow a small `--max-resident-pages` tolerance only if that residual state is acceptable.
The report shows the measured page count, threshold, per-phase residency, and warnings.
`--reboot-before-collect` waits for a new boot ID and completed boot before preparation. If another process retains
read-only installed APK mappings, `--reclaim-mapped-apks` opts into bounded page-out advice on those exact mappings.
This can affect other processes. The residency check still applies. It covers app-file pages at the time
of the check. Other processes may refill them, and the host, storage controller and system libraries
have separate cache state.
Reprocess a saved capture with `--skip-collect` (the package identity is read from the capture), or compare captures
with `--compare`.

```bash
mperf faults android \
  --package com.example.app \
  --device emulator-5554 \
  --reboot-before-collect \
  --native-stacks
```

`--native-stacks` adds frame-pointer instruction-pointer callchains to the same perf record as each exact fault
address, timestamp, PID/TID, and major/minor classification. Because the system-wide collector is ready before the
app is created, these callchains include the beginning of startup. The report maps user frames to the file and offset
active at that timestamp. Available ELF symbols enrich native names. Managed/JIT/interpreter frames and native code
built without usable frame pointers may be incomplete. Lost, throttled, overflowed, or malformed records invalidate
the capture rather than silently producing a clean report.
On Linux kernels that predate `PERF_FORMAT_LOST`, mperf records that only
ring-delivered loss records were available. The report calls out that weaker
completeness guarantee instead of claiming counter-backed zero loss.

#### Android stack attribution

For DWARF/ART stacks alongside exact fault addresses, use the optional system-wide companion recorder.

```bash
mperf faults android -p com.example.app --native-stacks --dwarf-stacks --reboot-before-collect
```

Both recorders start before launch. Simpleperf does not expose the fault address through its current CLI, so mperf
retains the native address/mapping stream. It enriches a native major fault only when the companion has a unique,
exact match on PID, TID, nanosecond timestamp, instruction address, and CPU, with verified clock, boot, capture hashes,
and zero loss. No nearest-time or ordinal stitching is performed. Invalid/unbound companions are omitted with an
explicit warning, without invalidating usable native data. A valid independent stack stream is not relabeled as exact
page attribution when native matches are unavailable. DWARF recording is intrusive and may lose samples on large apps.

With `--dwarf-stacks`, Simpleperf defaults to a 64 MiB kernel ring per CPU (16,384 pages on a 4 KiB kernel,
4,096 pages on a 16 KiB kernel) and a 256 MiB userspace buffer. Tune these independently with
`--dwarf-kernel-pages` (power of two, 64–16384) and `--dwarf-user-buffer-mb` (16–2048). Kernel-ring loss calls for
kernel headroom. Increasing only the userspace buffer cannot repair it. Larger buffers consume target RAM and can
change the workload. Keep capture period one and zero-loss validation and compare buffer settings alongside results.
Rejected Simpleperf recordings retain their data, log, and loss diagnostics for inspection, but never supply attribution.

#### Android capture health and I/O

The **Capture health** tab summarizes cache verification, loss, stack coverage, symbol resolution, and I/O availability.
Failed capture/processing attempts also write `capture-health.html` when owned capture evidence is available. The CLI
still fails, and the health-only report contains no fault plots. Raw evidence remains intact.
The **I/O context** tab aligns faults, app-file cache insertions, ART advice, app blocking, and available system block
events on the startup clock. It shows the whole capture, independently of the fault source/thread filters.
Apply the selected zoom range to the fault views to inspect the same interval. Matching timestamps alone
cannot establish whether a block request caused a fault.
Missing streams do not mean zero I/O, and unfinished intervals have no invented completion time.

A page fault is a memory exception. Captured kernel frames appear when available. A major fault count
cannot tell you how many storage reads occurred. Readahead, explicit reads and ART advice can populate
many pages before later minor faults. Whole-file VDEX views include all metadata. Some modern VDEX files
contain no DEX payload because the original code remains in APK DEX entries.

The Android report's **Open in Perfetto** button opens the selected run's `faults.pftrace`, including startup
context collected in that session. Keep the capture directories alongside comparison reports and serve them
over HTTP for one-click loading. Trace bytes pass directly between browser windows, without uploading them.
For local `file://` reports, open the trace manually. The HTML itself remains usable without the trace file.
Drag the divider above **Selected fault** to resize its callstack panel. When the divider is focused,
Arrow Up/Down resize it and Home/End select the minimum/maximum height. Collapsing preserves the chosen height.

#### Android compilation and symbols

Android captures default to `--compilation speed-profile`. mperf verifies the actual ART filter for each
code-bearing installed APK using the target instruction set. If needed it requests profile-guided compilation
and checks the resulting filter. If no usable device profile produces `speed-profile`, mperf extracts
the APK's `assets/dexopt/baseline.prof` and `.profm` as evidence and asks the app's AndroidX ProfileInstaller receiver
to install/transcode its embedded baseline. The app is force-stopped again before recompilation and cache eviction.
The capture fails if the receiver is absent/unsuccessful or ART still reports another filter. There is no full
`speed` fallback. See [Android's baseline installation workflow](https://developer.android.com/topic/performance/baselineprofiles/manually-create-measure#sideload-baseline).
This preparation can start the app process via a broadcast, before eviction, and retains app data and existing profiles.
For deliberate reset/full-AOT comparisons use `--compilation as-is`. Replaying saved captures never changes device state.
Raw ART compilation dumps and profile-source evidence are retained before eviction and after recording.

Compiled ODEX code is resolved with the device's `oatdump`, matching every DEX location checksum and the
captured APK/ODEX/VDEX hashes. Selected faults show the DEX and compiled method containing the exact address,
separately from other methods sharing that page and from the captured caller stack. Shared-code aliases stay
ambiguous. Use `--mapping` with the exact build's R8 file to recover source names. Unsupported/malformed OAT
metadata leaves attribution unavailable without discarding the trace.

Add `--io-evidence` to record available block/scheduler events in the same Perfetto session and export ART advice,
system-wide guest block events, and app thread states as CSVs. These streams measure different layers. Do not
equate page faults, advised bytes, read requests, or stall time. The native collector supplies exact fault addresses.
Perfetto supplies startup and scheduling context, and Simpleperf supplies optional DWARF stacks.

#### iOS fault capture

On iOS, Instruments Virtual Memory Trace supplies a chronological view of symbolicated fault stacks.
Simulator reports filter to the app PID, but the storage behavior reflects the Mac host. The report groups
file-backed page-ins as “major” and cache hits, zero-fill, copy-on-write and decompression as “minor”.
These terms are mperf's shorthand for Instruments operations. Darwin uses different kernel fault labels.

The recorder is started first and the app is not launched until `xctrace` emits its explicit
`--notify-tracing-started` notification. A bounded readiness timeout aborts and reaps the recorder on failure. The
capture records host-monotonic recorder-ready and launch timestamps so this ordering can be audited after the fact.
Every retained row is filtered by the numeric launch PID and process identity, guarding against PID reuse. The
report attributes frames to the installed application bundle root, including bundled frameworks and `.appex`
extensions. The layout view determines app ownership from the mapped file. The reader can be in a different
image entirely. Replay can use a local `--app` bundle when the original installation path is unavailable.

On Simulator the app can inherit the PID of `xpcproxy_sim`. When a separate thread takes over in dyld
and the launcher thread never resumes, the report counts the discarded prefix in
`page_fault_stats.json` under `excluded_launcher_events`. Instruments may omit image load and unload
times. Even with matching UUIDs, addresses reused by temporary mappings can make ownership uncertain.

Simulator cache verification inventories app-bundle files and checks their residency with `mincore` immediately before
launch. `auto` first attempts the host `purge` utility and can use bounded memory pressure when
`--allow-host-pressure` is supplied. `--require-cold-cache` rejects a run unless eviction is confirmed. iOS does not
provide a supported global page-cache drop on physical devices. Physical-device runs can reboot or use the included
best-effort signed pressure helper, but cannot provide the same strict cache guarantee as a rooted Android target or
Simulator residency check.

```bash
mperf faults ios \
  --app path/to/MyApp.app \
  --device booted \
  --cache-policy auto \
  --allow-host-pressure \
  --require-cold-cache
```

On iOS, the mapped Mach-O image and its UUID determine the section, such as `__TEXT` or `__DATA`.
Use `--dsym` to supply a matching app or library symbol bundle.

### Perfetto (Default)

```bash
# Ad-hoc session
aperf start -p com.example.app

# Save a protobuf trace locally without uploading or opening a browser
aperf start -p com.example.app -o capture.perfetto-trace --ui none

# Single test iteration
aperf collect -p com.example.app -t com.example.benchmark.SomeBenchmark#case
```

On Android 13+ (API 33+), `start` and `collect` request CPU clock samples at 100 Hz alongside the
Perfetto timeline. AndroidX can also sample context switches, so the total may exceed 100 samples per
second. Use `--no-sampling` for a timeline alone. Older devices retain timeline capture. For `start`,
a binary `--configPb` replaces the generated configuration.

For `collect`, a fully qualified `package.Class#method` skips test discovery. A method name lets you
choose among matching cases. Each run pulls from a separate output directory. For AndroidX 1.5 archives,
mperf extracts a single protobuf and preserves multi-stream ZIPs for Perfetto.

**Trace health** runs automatically for the standard Perfetto commands when the pinned Trace Processor
is cached. Otherwise mperf warns that health went unchecked. It reports missing target processes,
missing stacks when sampling, unnamed frames, timeline errors and device-wide CPU record loss.
The loss count cannot be assigned to a specific app.

Add `--require-samples` to download and cache Trace Processor if needed and require a usable timeline
with target call stacks before opening or uploading. Verification failure returns a nonzero status and
keeps the trace. A cold start may miss stacks before the process takes its app name. Try a warm benchmark
or launch the app before interactive recording. A passing check establishes that some stacks were present.

### One-shot Macrobenchmark with a heap dump

```bash
mperf android collect -p com.example.app -i com.example.benchmark/androidx.test.runner.AndroidJUnitRunner \
  -t com.example.benchmark.StartupBenchmark#warmStartup --timing --heap-dump --require-samples -o startup.perfetto-trace --ui none
```

The separate `--timing` run saves AndroidX metrics and iteration traces in `startup.timing/`.
The profiling run saves the sampled trace and a local `startup.hprof` from the first new app process observed during
the test, which can include an unmeasured warmup. Choose a benchmark that launches the target and a device that permits `am dumpheap`.
The dump pauses the app and requests garbage collection. Use the unprofiled run for timing comparisons.
Heap dumps may contain sensitive data. mperf never uploads them and refuses to replace a previous dump.
If the app never starts or the device denies the dump, the command fails and keeps the completed trace.

### Simpleperf

```bash
# Basic sampling, opens in Firefox Profiler
# Defaults to using `-e cpu-clock -f 4000 -g` with noisy frames removed (extraneous RxJava frames, kotlinx coroutines, DEDUPED frames and ART frames)
aperf start -f simpleperf -p com.example.app

# Advanced: off-CPU tracing with 4 kHz sampling, native symbols, R8 mappings, and custom filters.
# Paths are quoted so the command remains safe when a directory contains spaces.
aperf start -f simpleperf -p com.example.app \
  --simpleperfArgs "-e task-clock -g -f 4000 --trace-offcpu" \
  --symfs "$HOME/Android/Symbols" \
  --mapping app/build/outputs/mapping/release/mapping.txt \
  --remove-method "^io\.reactivex.*$" \
  --remove-method "^\[DEDUPED\].*$" \
  --no-show-art-frames

# View sampling profiler data in Perfetto instead
aperf start -f simpleperf -p com.example.app --ui perfetto

# Macrobenchmark collection uses AndroidX stack sampling and emits a Perfetto trace.
# `collect -f simpleperf` therefore opens in Perfetto by default.
aperf collect -f simpleperf -p com.example.app -t com.example.benchmark.SomeBenchmark#case
```

### ART Method Tracing

```bash
aperf start -f method -p com.example.app

# Use Perfetto instead to view ART Method Trace
aperf start -p com.example.app -f method --ui perfetto

# Macrobenchmark runs its configured measurement iterations first, then captures one additional
# profiling iteration with method tracing enabled.
aperf collect -p com.example.app -f method -t com.example.benchmark.SomeBenchmark#case
```

### Instruments (iOS)

```bash
# Time Profiler template, open results in Firefox Profiler
iperf start -b com.example.app --template "Time Profiler" --ui firefox

# Collect with multiple instruments and export to Perfetto
iperf start -b com.example.app --instrument "Time Profiler" --instrument "Core Animation" --ui perfetto
```

Instrument traces can be reviewed directly in Instruments, or converted for analysis in Firefox Profiler or Perfetto via the `--ui` flag.

Only booted simulators are offered by the interactive device picker. Boot a simulator first with Xcode or
`xcrun simctl boot <UDID>`. If multiple Xcode installations are present, select the intended one with
`sudo xcode-select --switch /Applications/Xcode.app`. Only the full Xcode app includes `xctrace`.

On Simulator, `iperf start` finds or launches the requested app with `simctl` and attaches Instruments to its PID on
the selected Simulator. Recording starts after launch. Use `mperf startup` to include launch faults. That workflow
starts a system-wide VM trace before launching the app and filters the analysis by PID. Keep raw traces private.

Choose a fresh output path for each recording. A failed recording may leave a partial trace for diagnosis.
The CLI preserves existing traces and does not replay the workload automatically.

Use `iperf convert` to convert a saved Instruments trace into a Gecko profile for Firefox Profiler.

```bash
iperf convert --input MyTrace.trace --output my-trace.gecko.json --app MyApp
```

See the [CLI reference](docs/cli.md) for additional options, such as targeting a specific run or choosing a viewer.

The simulator integration test builds and installs its own minimal fixture app, exercises both launch and attach
collection, validates the trace table of contents, and converts the Time Profiler trace.

```bash
./gradlew test -Dmperf.integration.ios.enabled=true \
  --tests com.bromano.mobile.perf.integration.IosProfilerIntegrationTest
```

Pass `-Dmperf.integration.ios.device=<SIMULATOR_UDID>` to select a particular available simulator. The test restores
the simulator's original boot state and removes its fixture app when it finishes.

## Configuration

On first run, mperf creates `~/.mperf/config.yml`. All settings are optional and unset by default.

| Field | Purpose |
| --- | --- |
| `android.package` | Default app ID when `--package` is omitted |
| `android.instrumentationRunner` | Default Macrobenchmark runner when `--instrumentation` is omitted |
| `ios.bundleIdentifier` | Default bundle ID when `--bundle` is omitted |
| `ios.deviceId` | Default device or Simulator UDID when `--device` is omitted |
| `traceHostUrl` | Upload and download endpoint for shareable traces |
| `perfettoUrl` | Optional self-hosted Perfetto UI |

```yaml
android:
  package: com.example.app
  instrumentationRunner: com.example.macrobenchmark/androidx.test.runner.AndroidJUnitRunner
ios:
  bundleIdentifier: com.example.app
traceHostUrl: https://myserver.com/trace
perfettoUrl: https://perfetto.example.com
```

### Trace Hosting

Set `traceHostUrl` to share supported profiles through a remote host. The CLI sends a multipart `POST`
and uses the returned `id` to print a shareable URL for Firefox Profiler or Perfetto. Leave it unset to
open local files. Use `--ui none` for local-only profile collection even when a host is configured.
Startup sessions and heap dumps stay local.

Run the reference FastAPI server for local development.

```bash
pip install --upgrade fastapi uvicorn
python3 scripts/trace_server.py
```

The server stores uploads in `/tmp/mperf` and supports two endpoints.

- `POST /trace` with a multipart `file` field storing the bytes and returning `{"id":"<id>"}` (the download path lives at the `Location` header).
- `GET /trace/<id>` streaming the file back with permissive CORS headers so Firefox Profiler can fetch it directly.

Point `traceHostUrl` to `http://127.0.0.1:8080/trace` to test trace uploading locally.

#### Sharing Perfetto Traces

Since Perfetto v54, the official UI can open public HTTPS trace URLs directly. The host must allow unauthenticated
GET requests and CORS from `https://ui.perfetto.dev`. See
[Perfetto deep linking](https://perfetto.dev/docs/visualization/deep-linking-to-perfetto-ui).
Local files still use a short-lived loopback server on port 9001, which the official UI permits. Allow the browser's
local-network permission when prompted. Fault reports use
Perfetto's `postMessage` handoff so they can serve their associated trace from any local report port. Neither local
path uploads traces. `perfettoUrl` remains available for teams using their own viewer.

## Development

Kotlin sources live under `src/main/kotlin/com/bromano/mobile/perf`. Look in `profilers/` for recording,
`faults/` for capture and attribution, `gecko/` for conversion and `utils/` for device access and configuration.
Native collectors and offline report assets live in `src/main/resources/faults-engine/`.

Android 10+ uses the device's Perfetto service. Older devices use pinned tracebox v58.2. Simpleperf CPU
and DWARF fault collection share the pinned NDK prebuilt. mperf verifies downloads and cached device binaries
by SHA-256. Update tool revisions and checksums in `tools/`.

| Task | Command |
| --- | --- |
| Build or test | `./gradlew build` or `./gradlew test` |
| Check or format Kotlin | `./gradlew ktlintCheck` or `./gradlew ktlintFormat` |
| Run locally | `./gradlew run --args "android start -p com.example.app"` |
| Refresh `docs/cli.md` | `./gradlew generateDocs` |
| Compile benchmarks | `./gradlew jmhClasses` |
| Benchmark Instruments conversion on macOS with Xcode | `./gradlew jmh` |

See [AGENTS.md](AGENTS.md) for contributor guidance.

The Instruments benchmark uses the checked-in saved trace and reports average conversion time. On the same machine,
JDK, Xcode, trace, and JMH configuration, consolidating table exports and overlapping the table-of-contents query reduced
the measured average from 3,912.775 ms/op to 2,005.120 ms/op (48.8%). Treat local results as comparative measurements.
`xctrace`, Xcode, host load, and hardware materially affect absolute timings.

### Test suites

Run `scripts/test.sh host` for JVM, JavaScript, Python, installer and lint checks. Use a dedicated booted emulator
for Android. The runner verifies the serial and installs both fixture APKs. Set `IOS_SIMULATOR_UDID` to
select an available iPhone simulator or let the iOS fixture choose one. Live tests run on every invocation.

```bash
export ANDROID_SERIAL=emulator-5554
scripts/test.sh all                  # host, replay, Android profilers and iOS (requires macOS and Xcode)
scripts/test.sh replay               # packaged CLI, synthetic Android and iOS captures, performance budgets
scripts/test.sh replay.android
scripts/test.sh replay.ios
scripts/test.sh android              # discovery, start and collect
scripts/test.sh android.discovery
scripts/test.sh android.start        # all ad hoc profilers
scripts/test.sh android.collect.perfetto
scripts/test.sh android.collect.heap  # trace, CPU samples and HPROF together
scripts/test.sh android.faults       # rooted startup capture and window checks
scripts/test.sh android.compatibility # profiler and rooted fault suites together
scripts/test.sh ios                  # live capture and saved trace conversion
scripts/test.sh ios.capture
scripts/test.sh ios.convert
scripts/test.sh ios.faults           # opt-in VM trace and sparse dylib layout
```

Both `android.start` and `android.collect` accept `.perfetto`, `.method` or `.simpleperf`.
Rooted compatibility testing stays opt-in via `scripts/test.sh android.faults` and requires the NDK as described below.
The iOS fault suite skips cache purge. It runs separately because the raw Instruments VM trace covers the entire
host. Temporary recordings are removed unless `MPERF_INTEGRATION_ARTIFACTS` is set. With either generated fixture
report open in Playwright, use `playwright-cli run-code "$(cat scripts/check_fault_report_layout.js)"` to check
the layout and its link to the original event.
Use `./gradlew test --tests '*ClassName.methodName'` to narrow individual JVM tests.

### CI compatibility and failure evidence

Ready PRs and main pushes run host checks, including offline replay. Device jobs run after a successful
main build and include affected platforms since the last green main push. Run CI manually for both devices.
Shared or unfamiliar changes run Android 17 (API 37) and the newest available iPhone Simulator. On an HTTP
429, CI retries the Android fixture build once with [Google's Maven Central mirror](https://docs.cloud.google.com/docs/buildpacks/java#google_cloud_hosted_maven_central_mirror)
before installing the APKs.

Run **Actions → Device compatibility** on demand for older Android APIs, multiple installed iOS runtimes,
rooted fault collection or dedicated Android hardware. See [Testing mperf](docs/testing.md) for the matrix,
offline budgets, physical iPhone readiness checks and local commands. No compatibility tests run on a schedule.

The Android runner checks the API, `getconf PAGE_SIZE` and `/proc/self/smaps` before installing fixtures.
The hosted x86_64 matrix uses 4 KiB kernels. Android's `google_apis_ps16k` x86_64 image
[simulates 16 KiB userspace on a 4 KiB kernel](https://android-developers.googleblog.com/2024/08/adding-16-kb-page-size-to-android.html).
Testing kernel page indices and perf rings at 16 KiB requires an
[ARM64 target with a 16 KiB kernel](https://source.android.com/docs/core/architecture/16kb-page-size/16kb)
and matching userspace pages. Confirm coverage from the actual run and artifacts.

The optional Android `faults` and `compatibility` suites require root and the NDK. CI pins NDK
29.0.14206865. `AndroidFaultCaptureIntegrationTest` checks zero-resident-page cache state, as-is
compilation, mapped APK reclaim, I/O evidence and exact DWARF coverage for startup major faults.
Missing capabilities fail the test.

Use dedicated test devices without personal apps or accounts. Standard CI retains failure reports and
fixture outputs for seven days. The iOS job preserves partial output and logs from the original attempt.
Raw traces can contain system activity. The manual iOS VM and physical Android workflows keep raw captures
off artifact storage.

Run `scripts/test-physical.sh` only when you want a local hardware test.
See [manual Android and iPhone validation](docs/device-readiness.md#validate-a-physical-device-on-demand).
The separate manual Actions dispatch for Android requires a trusted self-hosted runner.

Before enabling that runner, restrict an ephemeral Linux x64 runner labeled `mperf-rooted-android`
to this repository's `.github/workflows/compatibility.yml` on `refs/heads/main`. Provision the Android SDK
and a dedicated device. Protect `rooted-device-compatibility` with required reviewers and a main-only
deployment policy. Set `MPERF_ANDROID_SERIAL` in that environment and enable `MPERF_PHYSICAL_CI_ENABLED=true`
only after these controls are in place. Dispatch `physical` on `main` with the device's actual API and page size.
The `profilers` suite works without root. Rooted suites may restart adb and require root configured in advance.

## Releasing

- Releases are created by pushing a SemVer Git tag such as `v1.2.3` or `v1.2.3-rc.1`.
- Use the repository's `$release-mperf` skill in [`.codex/skills/release-mperf`](.codex/skills/release-mperf/SKILL.md) to run the preflight, publish the tag, and verify the result.
- The workflow checks the exact tagged main commit and runs any device jobs skipped by change-aware CI.
  It validates the wrapper and tag, builds and tests on Linux, checks generated docs and tests the staged
  upgrade, launchers and offline startup reports before publishing.
- Each release includes `mperf-<version>-all.jar` with `Implementation-Version` in the manifest, a matching
  `.sha256` file and an artifact provenance attestation. A prerelease suffix marks the release as a prerelease.

Run the local preflight when needed.

```bash
.codex/skills/release-mperf/scripts/preflight.sh 1.2.3
```

Publishing requires `gh` authentication with tag-push access. The workflow uses the repository-provided
`GITHUB_TOKEN` with `contents`, `id-token` and `attestations` write permissions.

Find downloads on [GitHub Releases](https://github.com/benjaminromano/mperf/releases)
