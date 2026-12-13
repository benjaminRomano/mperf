const assert = require("node:assert/strict");
const {spawnSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

function run(t, args, env = {}) {
  const cwd = fs.mkdtempSync(path.join(os.tmpdir(), "mperf physical "));
  t.after(() => fs.rmSync(cwd, {recursive: true, force: true}));
  const write = (name, contents) => fs.writeFileSync(path.join(cwd, name), contents, {mode: 0o755});
  const fake = (name, body) => write(name, '#!/usr/bin/env bash\nset -eu\necho "$*" >> calls\n' + body);
  for (const dir of ["scripts", "build/libs", "Demo.app"]) fs.mkdirSync(path.join(cwd, dir), {recursive: true});
  fs.copyFileSync("scripts/test-physical.sh", path.join(cwd, "scripts/test-physical.sh"));
  write("build/libs/test-SNAPSHOT-all.jar", "jar");
  write("Demo.app/Demo", "binary");
  fake("gradlew", '[[ "$*" == shadowJar ]]');
  fake("scripts/run-android-integration.sh", '[[ "$*" == "serial 37 4096 physical profilers" ]]');
  fake("scripts/check-ios-device.sh", '[[ "$*" == "phone demo.app" && "$AVAILABLE" == yes ]]');
  fake("xcrun", `[[ "$*" == 'xctrace export --input '*' --toc' ]]
echo '<trace-toc><run number="1"><info><target><process name="Demo" pid="42"/></target></info>
<data><table schema="time-profile"/></data></run></trace-toc>'`);
  fake("java", `shift 2
for dest; do :; done
case "$1 $2" in
  "ios start") mkdir "$dest" ;;
  "ios convert")
    echo '{"threads":[{"pid":'$PID',"samples":{"data":[[0,3]]},"stackTable":{"data":[[null,0]]}}]}' | gzip > "$dest" ;;
  "faults ios")
    if [[ "$*" == *--skip-collect* ]]; then
      [[ "$*" == *'--app '*Demo.app* && -d "$dest" ]]
      echo report > "$dest/report.html"
      echo '{"platform":"ios","target":"demo.app","pages":[{}]}' > "$dest/capture.json"
      echo '{"target_kind":"physical","target_identifier":"phone","bundle_id":"demo.app","app_binary_name":"Demo",
        "target_pid":42,"processing_status":"complete","capture_lifecycle":{"readiness_preceded_launch":true},
        "stats":{"event_count":7},"image_uuids":{"Demo":"id"},"cpu_samples":[{"file":"Demo","count":'$COUNT'}]}' \
        > "$dest/capture_metadata.json"
    else
      [[ "$*" == *'--cache-policy none --cpu-samples --no-open'* && "$*" != *'--app '* ]]
      mkdir -p "$dest"
    fi ;;
  *) exit 1 ;;
esac`);
  const result = spawnSync("bash", ["scripts/test-physical.sh", ...args], {
    cwd, encoding: "utf8", timeout: 10000,
    env: {...process.env, PATH: cwd + ":" + process.env.PATH, CI: "", GITHUB_ACTIONS: "",
      AVAILABLE: "yes", COUNT: "3", PID: "42", ...env},
  });
  assert.ifError(result.error);
  return {...result, calls: fs.existsSync(path.join(cwd, "calls")) ? fs.readFileSync(path.join(cwd, "calls"), "utf8") : ""};
}

const ios = ["ios", "phone", "demo.app", "Demo"];
test("manual hardware validation delegates Android to the physical fixture suite", t => {
  const args = ["android", "serial", "37", "4096"];
  assert.equal(run(t, args).status, 0);
  assert.equal(run(t, args, {CI: "true"}).calls, "");
});

test("physical iOS checks device and target samples before reporting success", t => {
  const unavailable = run(t, ios, {AVAILABLE: "no"});
  assert.notEqual(unavailable.status, 0);
  assert.equal(unavailable.calls.trim(), "phone demo.app");
  const success = run(t, ios);
  assert.equal(success.status, 0, success.stderr);
  assert.match(success.calls, /ios start .*--ui none/);
  assert.match(run(t, ios, {PID: "99"}).stderr, /No sampled stacks/);
});

test("physical iOS faults require offline image resolution and CPU evidence", t => {
  const args = [...ios, "faults", "Demo.app"];
  const success = run(t, args);
  assert.equal(success.status, 0, success.stderr);
  assert.match(success.calls, /faults ios --skip-collect --app /);
  assert.equal(run(t, [...ios, "faults"]).calls, "");
  assert.match(run(t, args, {COUNT: "0"}).stderr, /CPU samples/);
});
