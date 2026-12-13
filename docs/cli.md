# mperf
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --help, -h |  | Show this message and exit |

**Commands**

| Name | Description |
|---|---|
| startup | Record repeated launches or profiling sessions and keep the artifacts together |
| analyze | Summarize saved launches or compare two builds offline |
| prune | Preview expired startup sessions. Only --apply removes files. |
| doctor | Check profiling tools and an optional device without recording or requesting root |
| faults | Analyze startup page-fault patterns on Android or iOS |
| ios |  |
| android |  |

## startup
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --platform | (android\|ios) | Target platform |
| --preset | (startup\|cpu\|memory\|io) | Recording type |
| --runs | int | Number of recordings |
| --retain-days | int | Clean up older managed sessions under the default directory |
| --out, -o | path | New session directory |
| --device, -d | text | Device serial or simulator UDID |
| --package, -p | text | Android package |
| --bundle, -b | text | iOS bundle identifier |
| --cpu-samples, --no-cpu-samples |  | Include CPU stacks in startup and I/O recordings by default |
| --activity | text | Android launch activity |
| --compilation | (speed-profile\|as-is) | Android compilation mode |
| --settle-ms | text | Android recording time after display in milliseconds |
| --max-resident-pages | text | Android resident page limit before launch |
| --reboot-before-collect |  | Reboot the selected Android target before each fault recording |
| --reclaim-mapped-apks |  | Request eviction of shared read-only APK mappings |
| --mapping | text | R8 or ProGuard mapping |
| --native-symbols | text | Unstripped Android ELF or directory. Repeat as needed |
| --instrumentation, -i | text | Android Macrobenchmark runner |
| --test, -t | text | Android Macrobenchmark test |
| --timing |  | Run a separate unprofiled Macrobenchmark before profiling |
| --app | text | iOS .app to install for startup or I/O capture |
| --dsym | text | iOS symbol bundle or DWARF file. Repeat as needed |
| --cache-policy | text | iOS startup cache policy |
| --settle-seconds | text | iOS startup window in seconds |
| --time-limit | text | iOS recording duration in seconds |
| --help, -h |  | Show this message and exit |

## analyze
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --compare | path | Candidate capture or group. Repeat to add launches |
| --export |  | Write sampled startup rules or linker orders for the candidate or sole build |
| --include-singletons |  | Also export speculative rules seen in only one launch |
| --allow-incomparable |  | Show differences in capture settings for exploratory comparisons |
| --timings | path | Independent startup times in ms as a JSON array or AndroidX benchmark report |
| --compare-timings | path | Independent candidate startup measurements in milliseconds |
| --cache-state | (cold\|warm\|unknown) | Select a pre-launch cache group for analysis and export |
| --out, -o | path | New directory for the analysis |
| --help, -h |  | Show this message and exit |

**Arguments**

| Name | Description |
|---|---|
| CAPTURES | Baseline capture.json files, fault directories or repeated launch directories |

## prune
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --root | path | Parent directory of managed sessions |
| --older-than-days | int | Keep sessions created in the last N days |
| --apply |  | Delete the listed sessions |
| --help, -h |  | Show this message and exit |

## doctor
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --platform | (android\|ios) | Toolchain to check |
| --device, -d | text | Android serial or iOS UDID |
| --package, -p | text | Installed Android package |
| --bundle, -b | text | Installed iOS bundle ID |
| --help, -h |  | Show this message and exit |

## faults
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --help, -h |  | Show this message and exit |

**Commands**

| Name | Description |
|---|---|
| android | Collect exact Android startup faults and generate an interactive HTML report |
| ios | Collect iOS startup VM faults and stacks with Instruments and generate an interactive HTML report |

### android
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --package, -p | text | Package name |
| --activity | text | Launch activity; resolved automatically when omitted |
| --compilation | (speed-profile\|as-is) | Prepare verified profile-guided AOT before eviction, or preserve compilation for explicit experiments |
| --device, -d | text | ADB device serial |
| --out, -o | path | Capture output directory |
| --settle-ms | int | Collection time after initial display; increase to capture delayed reportFullyDrawn markers |
| --max-resident-pages | int | Maximum verified resident app-file pages allowed before launch (strict default: 0) |
| --reboot-before-collect |  | Reboot the target before cache eviction and collection |
| --dwarf-kernel-pages | int | Simpleperf ring-buffer pages per CPU (power of two) |
| --dwarf-user-buffer-mb | int | Simpleperf userspace buffer in MiB; larger buffers consume target RAM |
| --native-stacks |  | Capture exact native/ART frame-pointer callchains with each fault |
| --dwarf-stacks |  | Record system-wide major-fault DWARF/ART stacks; enrich only exact, verified event matches |
| --reclaim-mapped-apks |  | Opt in to page-out advice on other processes' read-only installed APK mappings; strict cache checks remain |
| --no-pull-artifacts, --pull-artifacts |  | Pull APK and ART files for section attribution |
| --cpu-samples |  | Sample the app's CPU stacks at 100 Hz during startup (Android 13+) |
| --io-evidence |  | Capture available block I/O and scheduler events; export separate startup context CSVs |
| --skip-collect |  | Reprocess and report an existing exact capture |
| --overwrite |  | Replace a non-empty output owned by mperf faults |
| --compare | path | Second capture directory |
| --mapping | path | R8 or ProGuard mapping for app DEX and ODEX method names |
| --native-symbols | path | Unstripped ELF file or directory of .so files. Repeat as needed |
| --label | text | Primary capture label |
| --compare-label | text | Comparison capture label |
| --allow-incomparable |  | Allow an exploratory comparison despite provenance mismatches |
| --no-open, --open |  | Open the generated HTML report |
| --help, -h |  | Show this message and exit |

### ios
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --bundle, -b | text | Bundle identifier |
| --app | path | Built .app bundle to install before capture |
| --dsym | path | App or dylib dSYM bundle or DWARF file. Repeat for multiple images |
| --app-binary-name | text | Executable used to identify app stack frames |
| --device, -d | text | Simulator or physical-device name/UDID |
| --out, -o | path | Capture output directory |
| --cache-policy | text | Cache policy: auto, purge, pressure, reboot, or none |
| --require-cold-cache |  | Fail unless Simulator app-file residency confirms eviction |
| --allow-host-pressure |  | Allow Simulator auto policy to fall back to memory pressure |
| --allow-unconfirmed-cache |  | Continue when Simulator mincore cannot confirm eviction |
| --residency-threshold | float | Maximum post-action Simulator app-file residency fraction |
| --development-team | text | Apple development team for physical helper signing |
| --pressure-fraction | float | Physical-device memory pressure fraction |
| --pressure-megabytes | int | Fixed helper allocation in MiB |
| --pressure-hold-seconds | int | How long the helper holds memory |
| --settle-seconds | float | Analyzed startup window in seconds |
| --time-limit | int | Maximum recording duration in seconds |
| --app-argument | text | Argument passed to the target app |
| --cpu-samples |  | Record Time Profiler with VM events for the same launch |
| --overwrite |  | Replace an owned mperf faults capture directory |
| --skip-collect |  | Reprocess an existing capture |
| --no-open, --open |  | Open the generated HTML report |
| --help, -h |  | Show this message and exit |

## ios
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --help, -h |  | Show this message and exit |

**Commands**

| Name | Description |
|---|---|
| start | Run iOS Instruments profiler over arbitrary app session |
| convert | Convert Instruments Trace to Gecko Format (Firefox Profiler) |

### start
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --format, -f | (instruments) | Profiler to use for collection |
| --template | text | Instruments template to use for profiling |
| --instrument | text | Instruments to include |
| --time-limit | text | Stop automatically after a duration such as 30s or 2m |
| --out, -o | path | Output path for trace |
| --bundle, -b | text | Bundle identifier (e.g. com.example.app) |
| --device, -d | text | Device/Simulator UDID |
| --ui | (PERFETTO\|FIREFOX\|INSTRUMENTS\|NONE) | Profile viewer to open trace in |
| --help, -h |  | Show this message and exit |

### convert
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --input, -i | path | Input Instruments Trace |
| --app | text | Name of app (e.g. YourApp) |
| --run | int | Which run within the trace file to analyze |
| --output, -o | path | Output Path for gecko profile |
| --ui | (PERFETTO\|FIREFOX\|INSTRUMENTS\|NONE) | Profile viewer to open trace in |
| --help, -h |  | Show this message and exit |

## android
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --help, -h |  | Show this message and exit |

**Commands**

| Name | Description |
|---|---|
| start | Run profiler over an arbitrary app session |
| collect | Capture a Macrobenchmark test on Android |

### start
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --format, -f | (perfetto\|simpleperf\|method) | Profiler to use for collection |
| --require-samples |  | Verify target call stacks with Trace Processor and fail if missing |
| --configPb | path | Perfetto binary config |
| --no-sampling, --sampling |  | Sample target CPU stacks in the default Perfetto trace on API 33+ |
| --simpleperfArgs | text | Custom options for simpleperf record command |
| --symfs | path | Directory to find binaries with symbols and debug info [Simpleperf only] |
| --mapping | path | Mapping file for simpleperf deobfuscation |
| --no-show-art-frames, --show-art-frames |  | Show Android Runtime Frames |
| --remove-method | text | Remove methods matched by provided regexes (e.g. "^io\.reactivex.$" |
| --out, -o | path | Output path for trace |
| --package, -p | text | Package name |
| --device, -d | text | Device serial |
| --ui | (PERFETTO\|FIREFOX\|INSTRUMENTS\|NONE) | Profile viewer to open trace in |
| --help, -h |  | Show this message and exit |

### collect
**Options**

| Name(s) | Metavar | Description |
|---|---|---|
| --out, -o | path | Output path for trace |
| --package, -p | text | Package name |
| --instrumentation, -i | text | Instrumentation runner (e.g. com.example.macrobenchmark/androidx.test.runner.AndroidJUnitRunner) |
| --device, -d | text | Device serial |
| --test, -t | text | Performance test to run |
| --ui | (PERFETTO\|FIREFOX\|INSTRUMENTS\|NONE) | Profile viewer to open trace in |
| --require-samples |  | Verify target call stacks with Trace Processor and fail if missing |
| --timing |  | First run the benchmark without profiling and save its metrics and iteration traces in a separate .timing directory |
| --heap-dump |  | Save a local .hprof from the new target process (pauses the app) |
| --no-sampling, --sampling |  | Request CPU stack samples on API 33+ |
| --format, -f | (perfetto\|simpleperf\|method) | Macrobenchmark capture format |
| --help, -h |  | Show this message and exit |

