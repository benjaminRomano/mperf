const test = require("node:test");
const assert = require("node:assert/strict");
const {spawnSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

function run(t, script, args, env) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "mperf-ios-fixture-"));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  fs.writeFileSync(path.join(dir, "xcrun"), `#!/usr/bin/env bash
set -eu
case "$*" in
  'simctl list devices available --json') echo "$SIMULATORS" ;;
  'xctrace list devices') echo "$DEVICES" ;;
  'devicectl device info apps --device '*" --bundle-id test.app --json-output "*) shift 9; echo "$APPS" > "$1" ;;
  *) echo "Unexpected Xcode command: $*" >&2; exit 1 ;;
esac
`, {mode: 0o755});
  const result = spawnSync("bash", ["scripts/" + script, ...args], {
    encoding: "utf8", env: {...process.env, ...env, PATH: dir + ":" + process.env.PATH},
  });
  assert.ifError(result.error);
  return result;
}

test("iOS compatibility chooses installed iPhones by numeric OS version and skips duplicate runtimes", t => {
  const phone = udid => ({name: "iPhone", udid});
  const devices = {
    "SimRuntime.iOS-16-4": [phone("too-old")],
    "SimRuntime.iOS-18-9": [phone("older")],
    "SimRuntime.iOS-18-10": [phone("newest"), phone("duplicate")],
    "SimRuntime.iOS-26-0": [{name: "iPad"}, {...phone("missing"), isAvailable: false}],
    "SimRuntime.watchOS-30-0": [phone("wrong-platform")],
  };
  const select = (which, list = devices) => run(t, "select-ios-simulators.sh", [which], {
    SIMULATORS: JSON.stringify({devices: list}),
  });
  assert.equal(select("newest").stdout.trim(), "newest");
  assert.equal(select("oldest").stdout.trim(), "older");
  assert.equal(select("both").stdout.trim(), "older\nnewest");
  assert.equal(select("both", {"SimRuntime.iOS-26-0": [phone("one")]}).stdout.trim(), "one");
  assert.notEqual(select("newest", {}).status, 0);
  assert.notEqual(select("bad").status, 0);
});

test("physical iOS readiness requires matching hardware and installed app", t => {
  const udid = "a".repeat(24);
  const check = (header, bundle) => run(t, "check-ios-device.sh", [udid, "test.app"], {
    DEVICES: `== ${header} ==\niPhone (${udid})`,
    APPS: JSON.stringify({result: {apps: [{bundleIdentifier: bundle}]}}),
  });
  assert.equal(check("Devices", "test.app").status, 0);
  assert.notEqual(check("Simulators", "test.app").status, 0);
  assert.notEqual(check("Devices", "test.app.other").status, 0);
});
