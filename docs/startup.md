# Investigate startup I/O

Use `mperf startup` to find code that the app touches together during launch but stores on distant pages.
Start with several launches of one build. Measure startup time separately to check whether a layout change helps.

## Record a session

Use a dedicated rooted Android emulator or device with the app installed. The fault collector stops the app,
drops the device page cache and checks app-file residency before launch. This example keeps the existing
ART compilation state. Omit `--compilation as-is` to request and verify the default `speed-profile` filter.

```bash
mperf startup --platform android -p com.example.app --runs 5 --compilation as-is -o session
```

The default limit is zero resident pages. Shared APK mappings can leave some pages resident on later
launches. On a dedicated Android test target, `--reboot-before-collect` reboots before **each** recording and still verifies residency. Use `--max-resident-pages N` only if partially warm captures are acceptable. Check the
residency range and warnings under **Measurements and I/O context** before comparing runs.

Reports group launches by measured pre-launch residency. Cold means zero pages, partially warm means
one or more, and unverified means there was no reliable count. The cache selector switches the entire
report, including medians and recommendations. Comparisons require a common group, even when using
`--allow-incomparable`. The first available common group in that order is the default export. Use
`--cache-state cold`, `--cache-state warm` or `--cache-state unknown` to select explicitly. Select a group
when supplying separate timing files for sessions with mixed cache states.

For iOS, build an app for the selected Simulator and boot it in Xcode. This example installs the app and
leaves the Mac's cache untouched. Storage activity reflects the host and the raw trace can include other
processes. The default `auto` policy attempts a host-wide cache purge on Simulator.

```bash
mperf startup --platform ios --app build/Example.app --runs 5 --cache-policy none -o ios-session
```

Use `--device` to select a serial or UDID. Each session needs a new directory. Without `-o`, mperf creates
one under `artifacts/startup/`. `--runs` accepts 1 to 20 and defaults to one. Select a recording type
with `--preset`, for example `--preset io`.

| Preset | Android | iOS |
| --- | --- | --- |
| `startup` (default) | Page faults, file mappings and Perfetto | Virtual Memory Trace and Time Profiler |
| `io` | Startup plus available block I/O and scheduler events | Same recording as `startup` |
| `cpu` | Interactive Perfetto recording or a Macrobenchmark with `-t` | Time Profiler |
| `memory` | Macrobenchmark trace and a local HPROF heap dump | Allocations |

The `startup` and `io` presets request CPU samples by default. Android stack sampling requires API 33+.
Use `--no-cpu-samples` for a fault-only investigation. For iOS CPU and memory recordings, use `-b` with
the installed app's bundle ID and `--time-limit` in seconds.

For an Android memory session, install the benchmark APK and choose a test that starts the app. This
[Macrobenchmark](../README.md#one-shot-macrobenchmark-with-a-heap-dump) runs once without profiling
for timing, then again to collect the sampled trace and heap dump.

```bash
mperf startup --platform android -p com.example.app --preset memory --timing \
  -t com.example.benchmark.StartupBenchmark#warmStartup -o memory-session
```

## Read the reports

Open `session/summary/index.html` for the `startup` or `io` summary. Look for jumps between groups of
code pages in the same file that recur across launches. Check how soon the app touches the second page.
For example, first touches of pages 6 and 1 on a 16 KiB device are 80 KiB apart. That distance describes
file layout. It tells you neither how many bytes the device read nor how long the app waited.

In **File layout**, each strip spans page zero through the highest page observed for that file across
the displayed builds. Darker segments show the largest launch count for any page in that segment.
Orange marks main-thread major faults on Android or main-thread file-backed page-ins on iOS. Select
a segment to see its page offsets and code. Android scheduler I/O wait covers the whole startup
window. On iOS the page duration measures time spent in the VM operation.

Amber page tags indicate that matched methods cover less than a quarter of a page. The ideal fit
rounds the union of measured method bytes up to whole pages separately for each file. It excludes
unmatched code and unknown sizes, including Mach-O symbols with only a start address. Use this
estimate to pick files to investigate. It cannot predict how many reads or milliseconds you can save.

Open `session/run-01/report.html` to inspect the original faults, their stacks and the code sharing each
page. Each `run-XX/` has its own report and portable `capture.json`. Check capture health and cache state
before acting on a pattern. A CPU sample matched to a method in the same launch supports investigating it.
Sampling can miss short calls, and other code on the page may never execute. Ambiguous names are excluded
from suggestions. A sample alone cannot identify which instruction caused a fault.

Expand **First observed by phase** to see when each method first appeared in a stack. On Android
the report uses main-thread activity start, first frame and fully drawn markers when present. iOS uses
the recorded launch intervals. A method can appear in different groups across launches. Counts cover
the whole startup window for that launch. Later Android worker counts cover only the recorded time
after the cutoff and never enter the profile.

For minified Android builds, supply the exact build's `--mapping path/to/mapping.txt` when recording.
Check the R8 map ID and source descriptors before using any rules. For native code, supply unstripped
Android libraries with `--native-symbols` or matching iOS symbol bundles with `--dsym`. Repeat either
option for multiple images. See [fault attribution and cache policies](../README.md#startup-page-faults).

## Compare builds and export suggestions

`mperf analyze` works offline on `startup` or `io` sessions, fault directories or `capture.json` files.
It writes `index.html` and `analysis.json` to a new directory. Comparisons and exports run only on request.

```bash
mperf analyze session --export -o suggestions
```

Review `startup-prof.txt` for Android Startup Profile rules. On iOS, each eligible image gets its own
linker order file, `order-1.txt`, `order-2.txt` and so on. The `exports` field in `analysis.json` maps each
image to its file. A rule must match code on a touched page in at least two independent launches.
Use `--export --include-singletons` for exploratory exports from one launch. The `rules` in
`analysis.json` list the image, pages and per-launch sample counts and times, including excluded candidates.
Methods that cross a page boundary count once per launch. Expand **Startup Profile suggestions** or
**Linker order suggestions** to check each rule, its sample times and its matching pages. Page links
show the byte offset of the start of the page in its file.

For a repeatable exercise on the Android fixture, run the [optional rebuild experiment](experiments.md).
The separate overhead experiment alternates sampled and unsampled launches.

Apply a small set of reviewed changes, rebuild and install the candidate. Repeat the original capture
with `-o candidate` on the same device. Keep the app, kernel page size, cache policy and compilation
settings consistent. Use separate, unprofiled measurements for each build.

```bash
mperf analyze session --compare candidate --timings before.json --compare-timings after.json \
  --export -o comparison
```

Use `--timings` for the baseline and `--compare-timings` for the candidate. Each file can be a JSON
array of positive milliseconds such as `[381, 392, 389]` or an AndroidX
benchmark report with exactly one benchmark reporting time to initial display (TTID) in
`metrics.timeToInitialDisplayMs.runs`. On Android, `aperf collect --timing` runs the measurement before
profiling and saves the report in a separate `.timing` directory. Timing samples form independent groups.

With `--compare`, exports include only the candidate build. Changes are candidate medians minus baseline
medians. Check that recurring jumps and file-backed page-ins decline, then verify the timing improvement
across repeated measurements. Use `--allow-incomparable` only to explore differing capture settings.

## Clean up old sessions

Sessions are kept by default. Preview the eligible directories before applying a cleanup.

```bash
mperf prune --older-than-days 30
mperf prune --older-than-days 30 --apply
```

The default parent is `artifacts/startup/`. Use `--root` to select a different parent.
Pruning checks direct children against `session.json`. It skips links, extra or missing files, file size
changes and files newer than the manifest. Keep new analyses outside a managed session.

To clean up after a successful recording, add `--retain-days 30` to `mperf startup` using its default
output location. Automatic cleanup is unavailable with `--out`.
