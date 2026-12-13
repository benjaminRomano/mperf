const {test} = require("node:test");
const assert = require("node:assert/strict");
const modulePromise = import("../../../scripts/check-source-ci.mjs");

test("release accepts only the exact main push and all required successful jobs", async () => {
  const {validateRun, validateJobs} = await modulePromise;
  const run = {head_sha: "abc", head_branch: "main", event: "push"};
  validateRun(run, "abc");
  for (const changed of [{head_sha: "other"}, {head_branch: "feature"}, {event: "pull_request"}]) {
    assert.throws(() => validateRun({...run, ...changed}, "abc"));
  }
  assert.throws(() => validateRun(undefined, "abc"));
  const jobs = ["Build (Gradle, JDK 21)", "Android emulator integration", "iOS Simulator integration"]
    .map(name => ({name, status: "completed", conclusion: "success", run_attempt: 1}));
  validateJobs(jobs);
  for (const conclusion of ["failure", "skipped", "cancelled", null]) {
    assert.throws(() => validateJobs([jobs[0], jobs[1], {...jobs[2], conclusion}]));
  }
  assert.throws(() => validateJobs(jobs.slice(0, 2)));
  assert.throws(() => validateJobs([...jobs, jobs[0]]));
  assert.throws(() => validateJobs([jobs[0], jobs[1], {...jobs[2], status: "in_progress"}]));
  const failed = {...jobs[2], conclusion: "failure"};
  validateJobs([jobs[0], jobs[1], failed, {...jobs[2], run_attempt: 2}]);
  assert.throws(() => validateJobs([...jobs, {...failed, run_attempt: 2}]));
  assert.throws(() => validateJobs([...jobs, {...jobs[2], run_attempt: undefined}]));
});

test("release must rerun exactly the skipped device checks and never ignore failures", async () => {
  const {validateJobs} = await modulePromise;
  const jobs = ["Build (Gradle, JDK 21)", "Android emulator integration", "iOS Simulator integration"]
    .map(name => ({name, status: "completed", conclusion: "success", run_attempt: 1}));
  assert.deepEqual(validateJobs(jobs, true), {android: false, ios: false});
  jobs[2].conclusion = "skipped";
  assert.deepEqual(validateJobs(jobs, true), {android: false, ios: true});
  jobs[1].conclusion = "skipped";
  assert.deepEqual(validateJobs(jobs, true), {android: true, ios: true});
  for (const conclusion of ["cancelled", "failure", null]) {
    assert.throws(() => validateJobs([jobs[0], {...jobs[1], conclusion}, jobs[2]], true));
  }
  assert.throws(() => validateJobs([{...jobs[0], conclusion: "skipped"}, ...jobs.slice(1)], true));
  assert.throws(() => validateJobs(jobs.slice(0, 2), true));
});

test("CI scopes only known platform changes and defaults to both for shared or unknown code", async () => {
  const {deviceJobs, changedJobs} = await import("../../../scripts/ci-scope.mjs");
  const root = "src/main/kotlin/com/bromano/mobile/perf/";
  const android = root + "faults/AndroidFaultCollector.kt";
  const ios = root + "commands/ios/IosStartCommand.kt";
  const both = {android: true, ios: true};
  assert.deepEqual(deviceJobs(["docs/cli.md", "README.md"]), {android: false, ios: false});
  assert.deepEqual(deviceJobs(["src/test/python/test_android_experiment.py", "src/test/javascript/report_model.test.cjs"]),
    {android: false, ios: false});
  assert.deepEqual(deviceJobs([android, "integration-fixtures/android/install.sh", "docs/cli.md"]), {android: true, ios: false});
  assert.deepEqual(deviceJobs([ios, "src/test/resources/ios-fixture/main.m"]), {android: false, ios: true});
  assert.deepEqual(deviceJobs([ios, android]), both);
  for (const path of [root + "Main.kt", "build.gradle.kts", "scripts/test.sh", "src/main/resources/faults-engine/shared/layout.js", "new code"]) {
    assert.deepEqual(deviceJobs([path]), both);
  }
  for (const base of [undefined, "", "0".repeat(40), "invalid"]) assert.deepEqual(changedJobs(base), both);
});

test("device CI waits for host checks and covers superseded main pushes", () => {
  const ci = require("node:fs").readFileSync(".github/workflows/ci.yml", "utf8");
  assert.match(ci, /types: \[opened, synchronize, reopened, ready_for_review\]/);
  assert.match(ci, /github\.event\.pull_request\.draft != true/);
  assert.match(ci, /changes:\s+needs: build\s+if: >-\s+!cancelled\(\) && github.event_name != 'pull_request'/);
  assert.match(ci, /event=push&branch=main&status=success&per_page=1/);
  assert.doesNotMatch(ci, /github\.event\.before/);
});
