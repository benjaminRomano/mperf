const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
vm.runInThisContext(
  fs.readFileSync(
    require("node:path").join(
      __dirname,
      "../../main/resources/faults-engine/shared/model.js",
    ),
    "utf8",
  ),
);
const event = (id, address, source = "a", page = 0) => ({
  id,
  address,
  source,
  page,
});
test("detail dock clamps dragging while reserving space for the main view", () => {
  assert.deepEqual(FaultModel.detailSize(800, 300), {
    min: 90,
    max: 680,
    height: 300,
  });
  assert.equal(FaultModel.detailSize(800, -100).height, 90);
  assert.equal(FaultModel.detailSize(800, 1200).height, 680);
});
test("detail dock remains bounded in short or hidden viewports", () => {
  assert.deepEqual(FaultModel.detailSize(100, 300), {
    min: 60,
    max: 60,
    height: 60,
  });
  assert.deepEqual(FaultModel.detailSize(-10, 300), {
    min: 0,
    max: 0,
    height: 0,
  });
});
test("unplottable addresses retain records without bridging adjacent deltas", () => {
  const events = [
    event(1, "0x1000"),
    { ...event(2, "0xffffffffffffffff"), addressPlot: false },
    event(3, "0x3000"),
    event(4, "0x4000"),
  ];
  assert.equal(FaultModel.page(events[1], 4096), null);
  assert.equal(events[1].address, "0xffffffffffffffff");
  assert.deepEqual(
    FaultModel.deltas(events, 4096, "address").map((r) => [
      r.previous.id,
      r.event.id,
      r.value,
    ]),
    [[3, 4, 1]],
  );
});
test("page deltas retain address precision beyond Number.MAX_SAFE_INTEGER", () => {
  const events = [
    event(1, "0xfffffffff0001000"),
    event(2, "0xfffffffff0003001"),
    event(3, "0xfffffffff0000000"),
  ];
  assert.deepEqual(
    FaultModel.deltas(events, 4096, "address").map((r) => r.value),
    [2, -3],
  );
  assert.equal(FaultModel.deltas(events, 4096, "address")[0].previous.id, 1);
});
test("file deltas omit unknown and cross-file transitions, never bridge them", () => {
  const events = [
    event(1, "0x0", "a", 7),
    event(2, "0x0", "b", 9),
    event(3, "0x0", "b", 10),
    event(4, "0x0", "b", null),
    event(5, "0x0", "b", 12),
  ];
  assert.deepEqual(
    FaultModel.deltas(events, 4096, "file").map((r) => [r.event.id, r.value]),
    [[3, 1]],
  );
});
test("delta uses consecutive filtered events and has no invented first point", () => {
  const filtered = [event(2, "0x2000"), event(9, "0x6000")];
  assert.equal(FaultModel.deltas(filtered, 4096, "address")[0].value, 4);
  assert.deepEqual(FaultModel.deltas([], 4096, "address"), []);
  assert.deepEqual(
    FaultModel.deltas(filtered.slice(0, 1), 4096, "address"),
    [],
  );
});
test("median is the mean of the middle pair for even series", () => {
  assert.equal(FaultModel.median([1, 4]), 2.5);
  assert.equal(FaultModel.median([]), null);
});
test("region filters distinguish DEX payloads, archive entries and binary sections", () => {
  const dex = { detail: { dex: "classes2.dex", section: ".text" } };
  assert.deepEqual(FaultModel.regions(dex), [
    { value: "section:.text", label: "Section · .text" },
    { value: "dex:classes2.dex", label: "DEX · classes2.dex" },
  ]);
  assert.ok(FaultModel.matchesRegion(dex, "dex:classes2.dex"));
  assert.ok(!FaultModel.matchesRegion(dex, "section:classes2.dex"));
  assert.equal(
    FaultModel.regions({ detail: { dex: "resources.arsc" } })[0].label,
    "Entry · resources.arsc",
  );
  assert.ok(FaultModel.matchesRegion({}, ""));
});

test("source totals reconcile file-backed majors with excluded JIT and unknown mappings", () => {
  const majors = Array.from({ length: 459 }, (_, id) => ({
    id,
    major: true,
    fileBacked: id < 447,
  }));
  const filtered = FaultModel.sourceVisibility(majors, true);
  assert.equal(filtered.visible.length, 447);
  assert.equal(filtered.hidden.length, 12);
  assert.equal(filtered.visible.length + filtered.hidden.length, majors.length);
  assert.deepEqual(FaultModel.sourceVisibility(majors, false), {
    visible: majors,
    hidden: [],
  });
  const subset = majors.filter((e) => e.id >= 440);
  assert.equal(FaultModel.sourceVisibility(subset, true).visible.length, 7);
  assert.equal(FaultModel.sourceVisibility(subset, true).hidden.length, 12);
});

const touch = (source, page, time, detail = {}) => ({
  source,
  page,
  time,
  address: "0x1000",
  major: false,
  ...detail,
});
const analyze = (events, cache) =>
  FaultModel.locality({
    events,
    io: { cache },
    sources: { a: { app: true }, b: {} },
  });

test("first touches group by full file identity, never caller or virtual address", () => {
  const result = analyze([
    touch("b", 2, 0, { code: ["library"], major: true }),
    touch("a", 2, 1, { pageCode: ["near"], stack: [{ label: "caller" }] }),
    touch("a", 2, 2, { code: ["exact"], major: true }),
    touch("a", 2, 3, { code: ["exact"] }),
    touch("a", 4, 4, { section: "class definitions" }),
    touch("a", 5, 5, { isCode: true }),
    touch("?", null, 6, { major: true }),
    touch("a", 8, 7, { fileBacked: false }),
    touch("a", 9, 8, { addressPlot: false }),
  ]);
  assert.equal(result.mapped, 6);
  assert.equal(result.mappedMajor, 2);
  assert.equal(result.major, 3);
  const [app, lib] = result.files;
  assert.equal(app.source, "a");
  assert.equal(lib.pairs.length, 0);
  assert.equal(app.pages.length, 3);
  assert.deepEqual(app.ranges, [
    { start: 2, end: 3 },
    { start: 4, end: 6 },
  ]);
  assert.equal(app.pairs[0].elapsed, 4);
  const page = app.pairs[0].from;
  assert.deepEqual([...page.exact], ["exact"]);
  assert.deepEqual([...page.neighbors], ["near"]);
  assert.equal(page.instruction.time, 2);
  assert.equal(page.major, 1);
  assert.equal(page.faults, 3);
});

test("adjacent code pages form one group regardless of touch order, ranked by elapsed time", () => {
  const result = analyze(
    [10, 12, 11, 20, 2].map((page, i) =>
      touch("a", page, [0, 1, 2, 4, 4.25][i], { isCode: true }),
    ),
  );
  assert.deepEqual(
    result.files[0].pairs.map((p) => [p.distance, p.elapsed]),
    [
      [18, 0.25],
      [9, 2],
    ],
  );
});

test("cache ranges overlap and repeat without counting a page or I/O twice", () => {
  const cache = [
    [5, 3],
    [3, 3],
    [5, 3],
    [8, 1],
    [11, 1048576],
    ["", 1],
    [1, 0],
  ].map(([page_index, page_count]) => ({
    file_name: "a",
    page_index,
    page_count,
  }));
  const [file] = analyze([touch("a", 4, 0)], cache).files;
  assert.deepEqual(file.cache, [
    { start: 3, end: 9 },
    { start: 11, end: 1048587 },
  ]);
  assert.equal(file.cached, 1048582);
  assert.equal(file.major, 0);
  assert.equal(file.pages.length, 1);
});

test("iOS uses only file page-ins and hits, with no code inference from a stack", () => {
  const events = [
    "Zero Fill",
    "Copy On Write",
    "Page Cache Hit",
    "File Backed Page In",
  ].map((op, i) =>
    touch("a", i, i, {
      major: i === 3,
      detail: { "VM operation": op },
      stack: [{ label: "main" }],
    }),
  );
  const [file] = analyze(events).files;
  assert.deepEqual(
    file.pages.map((p) => p.index),
    [2, 3],
  );
  assert.equal(file.major, 1);
  assert.equal(file.code.length, 0);
  assert.deepEqual(analyze([]).files, []);
});

test("code pages can be unnamed or carry only a subset of symbol starts", () => {
  const [file] = analyze([
    touch("a", 3, 0, { pageHasCode: true, section: "__TEXT" }),
    touch("a", 4, 1, { section: "__TEXT,__const" }),
    touch("a", 9, 2, { pageCode: ["_lookup"], pageCodeCount: 55 }),
  ]).files;
  const [{ from, to }] = file.pairs;
  assert.equal(from.index, 3);
  assert.equal(from.exact.size, 0);
  assert.equal(to.nameCount, 55);
  assert.equal(to.exact.size, 0);
  assert.deepEqual([...to.neighbors], ["_lookup"]);
});
