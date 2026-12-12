import {execFileSync} from "node:child_process";
import {pathToFileURL} from "node:url";

const androidCode = [
  "commands/android/", "commands/faults/Android", "faults/Android", "integration/Android",
  "profilers/method/", "profilers/simpleperf/", "profilers/perfetto/", "profilers/Benchmark",
  "tools/NativeTraceProcessor", "tools/Perfetto", "tools/Simpleperf", "utils/Adb",
];
const iosCode = [
  "commands/ios/", "commands/faults/Ios", "faults/Ios", "integration/Ios",
  "profilers/instruments/", "gecko/Instruments", "utils/Xcode",
];

// Only known single-platform changes can suppress a device job. New and shared paths run both.
export function deviceJobs(paths) {
  let android = false, ios = false;
  for (const file of paths) {
    if (/^(docs\/|[^/]+\.md$|\.idea\/|\.codex\/|src\/test\/javascript\/|scripts\/(uninstall|install|test-install)\.sh$)/.test(file)) continue;
    const kotlin = file.match(/^src\/(main|test)\/kotlin\/com\/bromano\/mobile\/perf\/(.*)$/)?.[2];
    if (androidCode.some(prefix => kotlin?.startsWith(prefix)) ||
        file.startsWith("src/main/proto/") || file.startsWith("src/main/resources/faults-engine/android/") ||
        file.startsWith("integration-fixtures/android/") || file === "scripts/run-android-integration.sh") {
      android = true;
    } else if (iosCode.some(prefix => kotlin?.startsWith(prefix)) ||
               file.startsWith("src/main/resources/faults-engine/ios/") ||
               file.startsWith("src/test/resources/ios-fixture/") || file === "src/test/resources/example.trace.zip") {
      ios = true;
    } else {
      return {android: true, ios: true};
    }
  }
  return {android, ios};
}

export function changedJobs(base) {
  if (!/^[a-f0-9]{40}$/.test(base) || /^0+$/.test(base)) return {android: true, ios: true};
  try {
    // Compare the tested merge tree to the PR base, or the entire push to its previous tip.
    // No rename detection: moving across platforms must test both the old and new path.
    const diff = execFileSync("git", ["diff", "--name-only", "--no-renames", "-z", base, "HEAD"], {encoding: "utf8"});
    return deviceJobs(diff.split("\0").filter(Boolean));
  } catch {
    console.error("Unable to compare the base commit. Running both device jobs.");
    return {android: true, ios: true};
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const {android, ios} = changedJobs(process.env.BASE_SHA);
  console.log(`android=${android}\nios=${ios}`);
}
