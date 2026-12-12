/* Pure page-coordinate helpers. Keep BigInt until after page alignment. */
globalThis.FaultModel = (() => {
  function page(event, pageSize) {
    if (event.addressPlot === false) return null;
    return BigInt(event.address) / BigInt(pageSize);
  }
  function deltas(events, pageSize, space) {
    const result = [];
    for (let i = 1; i < events.length; i++) {
      const event = events[i],
        previous = events[i - 1];
      if (
        space === "file" &&
        (event.page === null ||
          previous.page === null ||
          event.source !== previous.source)
      )
        continue;
      if (
        space !== "file" &&
        (page(event, pageSize) === null || page(previous, pageSize) === null)
      )
        continue;
      const value =
        space === "file"
          ? event.page - previous.page
          : Number(page(event, pageSize) - page(previous, pageSize));
      result.push({ event, previous, value });
    }
    return result;
  }
  function median(values) {
    if (!values.length) return null;
    const sorted = values.slice().sort((a, b) => a - b);
    return (
      (sorted[Math.floor((sorted.length - 1) / 2)] +
        sorted[Math.floor(sorted.length / 2)]) /
      2
    );
  }
  function regions(event) {
    const detail = event.detail || {};
    return ["section", "dex"]
      .filter((key) => detail[key])
      .map((key) => ({
        value: key + ":" + detail[key],
        label:
          (key === "section"
            ? "Section"
            : /^classes\d*\.dex$/.test(detail[key])
              ? "DEX"
              : "Entry") +
          " · " +
          detail[key],
      }));
  }
  function matchesRegion(event, value) {
    return !value || regions(event).some((region) => region.value === value);
  }
  function detailSize(available, requested) {
    const space = Math.max(0, available);
    const max = Math.floor(space - Math.min(120, space * 0.4));
    const min = Math.min(90, max);
    return {
      min,
      max,
      height: Math.round(Math.max(min, Math.min(max, requested))),
    };
  }
  function sourceVisibility(events, fileBackedOnly) {
    const visible = [],
      hidden = [];
    for (const event of events)
      (fileBackedOnly && !event.fileBacked ? hidden : visible).push(event);
    return { visible, hidden };
  }
  // A page is local to one backing file, independent of process addresses and stacks.
  // The reader supplies events in timestamp order, breaking ties by capture sequence.
  function locality(run) {
    const files = new Map();
    let mapped = 0,
      major = 0,
      mappedMajor = 0;
    for (const event of run.events) {
      if (event.major) major++;
      const index = event.page,
        operation = event.detail?.["VM operation"];
      if (
        !Number.isSafeInteger(index) ||
        index < 0 ||
        event.fileBacked === false ||
        event.addressPlot === false ||
        !event.source ||
        (operation &&
          operation !== "Page Cache Hit" &&
          operation !== "File Backed Page In")
      )
        continue;
      mapped++;
      if (event.major) mappedMajor++;
      let file = files.get(event.source);
      if (!file) {
        file = {
          source: event.source,
          app: Boolean(run.sources[event.source]?.app),
          pages: new Map(),
          faults: 0,
          major: 0,
          cache: [],
        };
        files.set(event.source, file);
      }
      file.faults++;
      let page = file.pages.get(index);
      if (!page) {
        page = {
          index,
          first: event,
          faults: 0,
          major: 0,
          exact: new Set(),
          neighbors: new Set(),
          sections: new Set(),
          evidence: new Set(),
        };
        file.pages.set(index, page);
      }
      page.faults++;
      if (event.major) {
        page.major++;
        file.major++;
      }
      const section = [
        event.detail?.dex,
        event.section || event.detail?.section,
      ]
        .filter(Boolean)
        .join(" · ");
      if (section) page.sections.add(section);
      if (event.attribution) page.evidence.add(event.attribution);
      for (const name of event.code || []) page.exact.add(name);
      for (const name of event.pageCode || []) page.neighbors.add(name);
      if (event.pageHasCode) page.hasCode = true;
      if (event.pageCodeCount > event.pageCode?.length)
        page.nameCount = event.pageCodeCount;
      if (event.isCode || event.code?.length) page.instruction ??= event;
    }
    // Cache insertion may be readahead or another process. Keep it independent of fault counts.
    for (const row of run.io?.cache || []) {
      const file = files.get(row.file_name),
        start = Number(row.page_index),
        count = Number(row.page_count);
      if (
        file &&
        String(row.page_index ?? "").trim() &&
        Number.isSafeInteger(start) &&
        start >= 0 &&
        Number.isSafeInteger(count) &&
        count > 0 &&
        Number.isSafeInteger(start + count)
      ) {
        file.cache.push({ start, end: start + count });
      }
    }
    for (const file of files.values()) {
      file.pages = Array.from(file.pages.values());
      file.cache = mergeRanges(file.cache);
      file.cached = file.cache.reduce(
        (sum, range) => sum + range.end - range.start,
        0,
      );
      file.ranges = mergeRanges(
        file.pages.map(({ index }) => ({ start: index, end: index + 1 })),
      );
      file.code = file.pages.filter(
        (p) => p.instruction || p.neighbors.size || p.hasCode,
      );
      // Compare successive first touches across separated groups of code pages.
      // Within a contiguous run, visiting pages out of order is not evidence of poor packing.
      let previous = -2,
        group = 0;
      for (const p of [...file.code].sort((a, b) => a.index - b.index)) {
        if (p.index > previous + 1) group++;
        p.group = group;
        previous = p.index;
      }
      file.pairs = [];
      for (let i = 1; i < file.code.length; i++) {
        const from = file.code[i - 1],
          to = file.code[i];
        if (from.group !== to.group) {
          file.pairs.push({
            from,
            to,
            elapsed: to.first.time - from.first.time,
            distance: Math.abs(to.index - from.index),
          });
        }
      }
      file.pairs.sort(
        (a, b) => a.elapsed - b.elapsed || b.distance - a.distance,
      );
    }
    return {
      mapped,
      major,
      mappedMajor,
      files: [...files.values()].sort(
        (a, b) =>
          Number(b.app) - Number(a.app) ||
          b.pairs.length - a.pairs.length ||
          b.code.length - a.code.length ||
          b.major - a.major ||
          b.pages.length - a.pages.length,
      ),
    };
  }

  function mergeRanges(ranges) {
    const result = [];
    for (const next of ranges.sort((a, b) => a.start - b.start)) {
      const last = result.at(-1);
      if (last && next.start <= last.end)
        last.end = Math.max(last.end, next.end);
      else result.push(next);
    }
    return result;
  }
  return {
    locality,
    page,
    deltas,
    median,
    regions,
    matchesRegion,
    detailSize,
    sourceVisibility,
  };
})();
