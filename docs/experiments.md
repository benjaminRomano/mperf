# Android startup experiments

Run these checks on demand on a dedicated Android 13+ emulator. They replace the fixture and its
benchmark APK and leave the last build installed. Use JDK 21, Python 3.9+, the Android SDK with API 37,
and an explicit emulator serial in `ANDROID_SERIAL`. Choose a new output directory each time.
Neither experiment runs in CI.

## Check a Startup Profile against a rebuilt APK

Use a rootable emulator with the NDK configured as for [Android fault tests](testing.md).
The command drops the device page cache and asks the kernel to reclaim shared read-only APK mappings.
The optional `--reboot-before-collect` also reboots the selected emulator before each fault capture.
Use it when Android keeps APK pages resident across launches.

```bash
python3 scripts/android-experiment.py layout --device "$ANDROID_SERIAL" \
  --runs 3 --reboot-before-collect --out artifacts/layout
```

1. Both builds use R8 with shrinking, obfuscation and optimization disabled to preserve the input code.
   The baseline has no Startup Profile. Normal fixture builds keep their existing settings.
2. `mperf startup` collects independent cold launches with CPU stacks. Each must verify zero resident
   pages and the installed APK must match the build. `mperf analyze --export` writes the original
   suggestions under `suggestions/`. The rebuild uses only recurring methods of `FixtureActivity`,
   excluding compiler-generated lambdas and dependencies. Inspect `profile/startup-prof.txt`.
3. The script checks the APK's DEX checksums against R8's app bundle metadata. Inspect
   `baseline/dex.json` and `candidate/dex.json`. At least one candidate DEX must have `"startup": true`.
4. Each build gets separate AndroidX cold-start Macrobenchmark measurements with profiling disabled.
   Raw reports and traces live in `timing-*/` under each build. `ttid.json` contains time to initial
   display in milliseconds. The benchmark controls process state and compilation independently of
   the fault collector. Its runs do not repeat the collector's cache eviction.

Open `comparison/index.html` for page layout and candidate-minus-baseline medians. Compare
`baseline/locations.json` and `candidate/locations.json` for faulted pages covering each selected
method. An empty entry means the captures had no matching page. A page fault alone cannot establish
which method ran, and a smaller startup DEX alone does not establish a speedup.

If a capture fails, check its `capture-health.html` and `cache_residency.csv`. If few launches have
stacks, inspect the warnings and increase `--runs`. The script accepts 2–20 launches per build.
Use `--jar path/to/mperf-all.jar` to test a prebuilt CLI.

## Measure CPU sampling overhead separately

This experiment keeps one APK installed and runs the same cold-start Macrobenchmark twice per pair.
It alternates which runs first, profiling disabled or 100 Hz stack sampling. Both arms retain the
standard AndroidX timing trace. No layout change or page-fault collector participates.

```bash
python3 scripts/android-experiment.py overhead --device "$ANDROID_SERIAL" \
  --runs 5 --trace-processor /path/to/trace_processor_shell --out artifacts/overhead
```

Use a local Perfetto Trace Processor binary, including the pinned executable under
`~/.mperf/cache/trace-processor/` after a layout run. Omit `--trace-processor` if
`trace_processor_shell` is on PATH. Inspect `pairs.json` for every timing, target stack count and
device-wide loss count. A clean recording with target CPU samples invalidates the experiment.
Sampled runs with no target stacks or reported losses are excluded. At least two valid pairs are
required. `overhead.json` reports the median of the paired sampled-minus-clean times in milliseconds.
Use emulator results to validate the workflow. Small timing differences can reflect host load.

Run host checks without a device using `python3 -B -m unittest discover -s src/test/python`.
