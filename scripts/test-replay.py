#!/usr/bin/env python3
"""Replay sanitized startup captures through a packaged CLI and check its offline report."""

import argparse
import csv
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

GOLDEN = Path(__file__).resolve().parents[1] / "src/test/resources/golden"
MIB = 1024 ** 2
REPEATS = 1024


def scale_capture(folder):
    if folder.name == "android":
        path = folder / "fault_events.csv"
        with path.open() as source:
            header, *rows = csv.reader(source)
        with path.open("w", newline="") as out:
            writer = csv.writer(out, lineterminator="\n")
            writer.writerow(header)
            for i in range(REPEATS):
                for j, row in enumerate(rows[:3]):
                    writer.writerow([1_000_100_000 + i * 80_000 + j * 10_000, *row[1:]])
            writer.writerows(rows[3:])  # Different PID and outside the startup window.
    else:
        path = folder / "virtual-memory.xml"
        xml = ET.parse(path)
        node = xml.find("node")
        template = ET.tostring(node.findall("row")[1])
        for i in range(REPEATS * 3 - 2):
            row = ET.fromstring(template)
            row.find("start-time").text = str(4_000_000 + i * 100_000)
            node.append(row)
        xml.write(path)


def check_report(folder, scaled):
    report = folder / "report.html"
    payload = report.read_text().split("const REPORT = ", 1)[1]
    run = json.JSONDecoder().raw_decode(payload)[0]["runs"][0]
    events = run["events"]
    android = folder.name == "android"
    expected = REPEATS * 3 if scaled else (3 if android else 2)
    if len(events) != expected or run["pageSize"] != (4096 if android else 16384):
        raise ValueError(f"Unexpected {folder.name} event count or page size")
    first, second = events[:2]
    if not first["major"] or second["major"]:
        raise ValueError("Incorrect major/minor classifications")
    if android:
        if first["code"] != ["classes.dex: example.Startup.start"] or first["offset"] != 377:
            raise ValueError("Incorrect APK instruction attribution")
        if second["page"] != 4 or events[2]["fileBacked"] or run["provenance"]["startup"]["duration_ns"] != 100_000_000:
            raise ValueError("Incorrect Android page, anonymous mapping or startup window")
    else:
        if first["code"] != ["_launch"] or second["code"] or second["pageCode"] != ["_launch"]:
            raise ValueError("Incorrect distinction between Mach-O instructions and data on the same page")
        if len(run["stacks"]) != 1 or len(run["frames"]) != 1 or run["frames"][0]["label"] != "launch":
            raise ValueError("Expected one interned stack shared across VM operations")
    return report.stat().st_size, len(events)


def check_summary(command, folder):
    capture = json.loads((folder / "capture.json").read_text())
    if capture["version"] != 1 or capture["platform"] != folder.name or not capture["pages"]:
        raise ValueError("Unexpected portable startup capture")
    summary = folder.parent / "summary"
    subprocess.run([*command, "analyze", folder / "capture.json", "--export", "-o", summary], check=True)
    result = json.loads((summary / "analysis.json").read_text())
    html = (summary / "index.html").read_text()
    if result["baseline"]["ids"] != [capture["id"]] or result["candidate"] is not None:
        raise ValueError("Expected one independent launch and no comparison")
    if result["exports"] or list(summary.glob("*.txt")):
        raise ValueError("Unsampled pages cannot support profile exports")
    embedded = html.split('<script type="application/json" id="data">', 1)[1].split("</script>", 1)[0]
    if json.loads(embedded) != result:
        raise ValueError("The startup summary differs from analysis.json")


def replay(command, platform, scaled):
    with tempfile.TemporaryDirectory(prefix="mperf-replay-") as temp:
        folder = Path(temp) / platform
        shutil.copytree(GOLDEN / platform, folder)
        if scaled:
            scale_capture(folder)
        args = [*command, "faults", platform, "--skip-collect", "--no-open", "--out", folder]
        if platform == "ios":
            args.extend(["--app", folder / "Example.app"])
        start = time.monotonic()
        # wait4 gives this JVM's own high-water mark, independent of earlier replays.
        with subprocess.Popen(args) as process:
            _, status, usage = os.wait4(process.pid, 0)
            process.returncode = os.waitstatus_to_exitcode(status)
            if process.returncode:
                raise subprocess.CalledProcessError(process.returncode, args)
        elapsed = time.monotonic() - start
        peak = usage.ru_maxrss / (MIB if sys.platform == "darwin" else 1024)
        size, count = check_report(folder, scaled)
        if not scaled:
            check_summary(command, folder)
        print(f"{platform}: {count} events, {elapsed:.2f}s, {peak:.1f} MiB peak RSS, {size/MIB:.2f} MiB report", flush=True)
        if scaled and (elapsed > 12 or peak > 640 or size > 10 * MIB):
            raise ValueError(f"{platform} replay exceeded a budget (12 s, 640 MiB RSS, 10 MiB HTML)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cli", type=Path, help="Packaged JAR or installed mperf launcher")
    parser.add_argument("--platform", choices=["android", "ios"])
    parser.add_argument("--benchmark", action="store_true", help="Also measure larger replays after priming tool caches")
    args = parser.parse_args()
    command = ["java", "-jar", args.cli] if args.cli.suffix == ".jar" else [args.cli.resolve()]
    for platform in [args.platform] if args.platform else ["android", "ios"]:
        replay(command, platform, False)
        if args.benchmark:
            replay(command, platform, True)
