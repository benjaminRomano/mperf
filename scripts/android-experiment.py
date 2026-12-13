#!/usr/bin/env python3
"""Run a fixture-only DEX layout or CPU sampling experiment on a dedicated emulator."""

import argparse
from hashlib import sha256
import json
import math
from pathlib import Path
import re
import shutil
from statistics import median
import subprocess
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "integration-fixtures/android"
PACKAGE = "com.bromano.mperf.fixture"
BENCHMARK = PACKAGE + ".benchmark"
CLASS = BENCHMARK + ".FixtureBenchmark"


def run(*args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, text=True, **kwargs)


def write(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n")


def verify_layout(apk, bundle, candidate):
    with zipfile.ZipFile(bundle) as aab:
        dex = json.loads(aab.read("BUNDLE-METADATA/com.android.tools/r8.json"))["dexFiles"]
    with zipfile.ZipFile(apk) as archive:
        hashes = {sha256(archive.read(f)).hexdigest() for f in archive.namelist()
                  if re.fullmatch(r"classes\d*\.dex", f)}
    if not dex or hashes != {entry["checksum"] for entry in dex}:
        raise ValueError("R8 metadata does not identify the APK's DEX files")
    if any(entry["startup"] for entry in dex) != candidate:
        raise ValueError("Unexpected R8 Startup Profile status")
    return dex


def build(directory, profile=None):
    args = [f"-Pmperf.profileDir={profile}"] if profile else []
    run("./gradlew", "-q", "-p", FIXTURE, ":target:assembleRelease", ":target:bundleRelease",
        ":benchmark:assembleBenchmark", "-Pmperf.layout", *args)
    outputs = FIXTURE / "target/build/outputs"
    apk = directory / "target.apk"
    shutil.copyfile(outputs / "apk/release/target-release.apk", apk)
    dex = verify_layout(apk, outputs / "bundle/release/target-release.aab", profile is not None)
    write(directory / "dex.json", dex)
    return apk


def source_rules(suggestions):
    # Only the fixture's own source methods. R8 lambdas and desugared classes do not exist in its inputs.
    prefix = "SL" + PACKAGE.replace(".", "/") + "/FixtureActivity;->"
    analysis = json.loads((suggestions / "analysis.json").read_text())
    repeated = {hit["rule"] for page in analysis["baseline"]["pages"]
                for hit in page["evidence"]["sampled"] if hit["launches"] >= 2}
    exported = suggestions / "startup-prof.txt"
    rules = exported.read_text().splitlines() if exported.is_file() else []
    selected = [r for r in rules if r in repeated and r.startswith(prefix) and "$" not in r]
    if not selected:
        raise ValueError("No repeated fixture source methods were exported. Inspect CPU stacks or collect more runs.")
    return selected


def verify_captures(captures, apk, runs):
    digest = sha256(apk.read_bytes()).hexdigest()
    for i in range(1, runs + 1):
        path = captures / f"run-{i:02}/capture.json"
        capture = json.loads(path.read_text())
        if capture["binaries"].get("base.apk") != digest:
            raise ValueError(f"Installed APK differs from the R8 build in {path}")
        if capture["metrics"].get("residentPages") != 0 or capture["settings"].get("launch") != "cold":
            raise ValueError(f"Missing verified cold launch in {path}")


def rule_locations(captures, rules):
    # Range evidence is independent of whether this launch also sampled the method.
    result = {rule: {} for rule in rules}
    for path in sorted(captures.glob("run-*/capture.json")):
        for page in json.loads(path.read_text())["pages"]:
            for method in page["ranges"]:
                rule = "S" + (method.get("profile") or "")
                if rule in result:
                    pages = result[rule].setdefault(page["file"], [])
                    if page["index"] not in pages:
                        pages.append(page["index"])
    return result


def measure(adb, directory, sampled):
    mode = "StackSampling" if sampled else "None"
    remote = f"/storage/emulated/0/Android/media/{BENCHMARK}/mperf-{uuid.uuid4().hex}"
    try:
        result = adb("shell", "am", "instrument", "-w", "-r", "-e", "class", CLASS + "#startup",
                     "-e", "additionalTestOutputDir", remote, "-e", "androidx.benchmark.profiling.mode", mode,
                     "-e", "androidx.benchmark.profiling.sampleFrequency", "100",
                     "-e", "androidx.benchmark.suppressErrors", "EMULATOR",
                     BENCHMARK + "/androidx.test.runner.AndroidJUnitRunner", stdout=subprocess.PIPE)
        if "INSTRUMENTATION_STATUS_CODE: 0" not in result.stdout or "INSTRUMENTATION_CODE: -1" not in result.stdout:
            raise ValueError(result.stdout)
        adb("pull", remote, directory)
    finally:
        adb("shell", "rm", "-rf", remote)
    report, = directory.glob("*-benchmarkData.json")
    benchmark, = json.loads(report.read_text())["benchmarks"]
    if benchmark["className"] != CLASS or benchmark["name"] != "startup":
        raise ValueError(f"Unexpected benchmark in {report}")
    value, = benchmark["metrics"]["timeToInitialDisplayMs"]["runs"]
    if not math.isfinite(value) or value <= 0:
        raise ValueError(f"Invalid TTID in {report}")
    return value


def layout(adb, args, apk):
    if not args.jar:
        run("./gradlew", "-q", "shadowJar")
        args.jar, = (ROOT / "build/libs").glob("*-all.jar")
    cli = ["java", "-jar", args.jar.absolute()]
    reboot = ["--reboot-before-collect"] if args.reboot_before_collect else []
    out = args.out
    suggestions = out / "suggestions"
    profile = out / "profile"
    for name in ("baseline", "candidate"):
        directory = out / name
        if name == "candidate":
            directory.mkdir()
            apk = build(directory, profile)
        adb("install", "-r", apk)
        captures = directory / "captures"
        run(*cli, "startup", "--platform", "android", "-d", args.device, "-p", PACKAGE,
            "--compilation", "as-is", "--reclaim-mapped-apks", "--settle-ms", "2000",
            "--runs", str(args.runs), *reboot, "-o", captures)
        verify_captures(captures, apk, args.runs)
        if name == "baseline":
            run(*cli, "analyze", captures, "--export", "-o", suggestions)
            rules = source_rules(suggestions)
            profile.mkdir()
            (profile / "startup-prof.txt").write_text("\n".join(rules) + "\n")
        write(directory / "locations.json", rule_locations(captures, rules))
        timings = [measure(adb, directory / f"timing-{i:02}", False) for i in range(1, args.runs + 1)]
        write(directory / "ttid.json", timings)
    baseline, candidate = out / "baseline", out / "candidate"
    run(*cli, "analyze", baseline / "captures", "--compare", candidate / "captures",
        "--timings", baseline / "ttid.json", "--compare-timings", candidate / "ttid.json",
        "-o", out / "comparison")


def sampling_summary(pairs):
    valid = [pair for pair in pairs if pair["stacks"] > 0 and not pair["lost"]]
    if len(valid) < 2:
        raise ValueError("Need at least two pairs with target stacks and no recorded CPU losses. Check pairs.json.")
    return {
        "pairs": len(pairs),
        "validPairs": len(valid),
        "medianCleanTtidMs": median(p["clean"] for p in valid),
        "medianSampledTtidMs": median(p["sampled"] for p in valid),
        "medianPairedDeltaMs": median(p["sampled"] - p["clean"] for p in valid),
    }


def overhead(adb, args, apk):
    adb("install", "-r", apk)
    sql = f"""SELECT count(*), count(s.callsite_id), (SELECT coalesce(sum(value), 0) FROM stats
      WHERE name IN ('perf_samples_skipped', 'perf_cpu_lost_records'))
      FROM perf_sample s JOIN thread USING(utid) JOIN process p USING(upid) WHERE p.name = '{PACKAGE}'"""
    pairs = []
    for i in range(args.runs):
        pair = {}
        for sampled in (False, True) if i % 2 == 0 else (True, False):
            mode = "sampled" if sampled else "clean"
            directory = args.out / f"{i + 1:02}-{mode}"
            pair[mode] = measure(adb, directory, sampled)
            trace, = directory.glob("*.perfetto-trace")
            result = run(args.trace_processor, "-Q", sql, trace, stdout=subprocess.PIPE)
            events, stacks, lost = map(int, result.stdout.strip().splitlines()[-1].split(","))
            if not sampled and events:
                raise ValueError(f"Unexpected CPU sampling in {trace}")
            if sampled:
                pair.update(stacks=stacks, lost=lost)
        pairs.append(pair)
        write(args.out / "pairs.json", pairs)
    summary = sampling_summary(pairs)
    write(args.out / "overhead.json", summary)
    print(f"Sampling overhead, median paired TTID difference {summary['medianPairedDeltaMs']:+.3f} ms "
          f"({summary['validPairs']}/{len(pairs)} valid pairs)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("experiment", choices=("layout", "overhead"))
    parser.add_argument("--device", required=True, help="Dedicated Android 13+ emulator serial")
    parser.add_argument("--out", type=Path, required=True, help="New results directory")
    parser.add_argument("--runs", type=int, default=3, help="Launches per build or paired measurements (2 to 20)")
    parser.add_argument("--jar", type=Path, help="Prebuilt mperf CLI for layout (build from checkout by default)")
    parser.add_argument("--reboot-before-collect", action="store_true", help="Reboot before each layout launch")
    parser.add_argument("--trace-processor", type=Path, help="Path to trace_processor_shell for overhead")
    args = parser.parse_args()
    if not 2 <= args.runs <= 20 or not re.fullmatch(r"emulator-\d+", args.device):
        parser.error("Use 2 to 20 runs and an explicit emulator serial")
    if args.experiment == "overhead":
        if args.reboot_before_collect or args.jar:
            parser.error("--reboot-before-collect and --jar apply only to layout")
        args.trace_processor = (args.trace_processor.absolute() if args.trace_processor
                                else shutil.which("trace_processor_shell"))
        if not args.trace_processor or not shutil.which(args.trace_processor):
            parser.error("Supply --trace-processor /path/to/trace_processor_shell")
    elif args.trace_processor:
        parser.error("--trace-processor is only used for overhead")

    def adb(*cmd, **options):
        return run("adb", "-s", args.device, *cmd, **options)

    if args.jar and not args.jar.is_file():
        parser.error("Cannot find the requested CLI jar")
    if int(adb("shell", "getprop", "ro.build.version.sdk", stdout=subprocess.PIPE).stdout) < 33:
        parser.error("CPU sampling requires Android 13+")
    args.out = args.out.absolute()
    args.out.mkdir(parents=True)
    baseline = args.out / "baseline"
    baseline.mkdir()
    apk = build(baseline)
    adb("install", "-r", FIXTURE / "benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk")
    (layout if args.experiment == "layout" else overhead)(adb, args, apk)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from None
