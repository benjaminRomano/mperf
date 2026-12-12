/* One file coordinate system at a time. Raw events remain available for inspection. */
function renderLayout(run, inspect) {
  const data = FaultModel.locality(run),
    files = data.files;
  const android = Boolean(run.fileBackedOnly);
  const majorLabel = android ? "Major faults" : "File page-ins";
  const el = $("layoutPanel"),
    esc = escapeHtml;
  const appCount = files.filter((f) => f.app).length;
  const ms = (n) => Number(n.toFixed(3)) + " ms";
  const size = (n) =>
    n >= 1048576
      ? +(n / 1048576).toFixed(2) + " MiB"
      : +(n / 1024).toFixed(2) + " KiB";
  const pages = (n) => fmt(n) + (n === 1 ? " page" : " pages");
  const metric = (value, label) =>
    `<div><b>${fmt(value)}</b><span>${label}</span></div>`;
  let file,
    pair,
    matches,
    codeOnly = false,
    limit;

  $("summary").textContent =
    run.subtitle.replace(/(\.\d)\d+ ms/g, "$1 ms") +
    " · " +
    size(run.pageSize) +
    " pages";
  el.innerHTML = `<aside>
    <div class="file-tools">
      <h2>Backing files</h2>
      <select id="layoutScope" aria-label="File scope">
        <option value="app" ${appCount ? "" : "disabled"}>App files (${appCount})</option>
        <option value="all" ${appCount ? "" : "selected"}>All mapped files (${files.length})</option>
      </select>
      <input type="search" id="layoutSearch" aria-label="Search files or code" placeholder="Find file or symbol">
    </div>
    <div id="layoutFiles"></div>
    <p class="coverage">${fmt(data.mapped)} of ${fmt(run.events.length)} events mapped to file pages.
    ${fmt(data.mappedMajor)} of ${fmt(data.major)} ${majorLabel.toLowerCase()} mapped.
    ${appCount ? "" : "No app-owned file pages were resolved."}</p>
  </aside><article id="fileLayout"></article>`;

  function listFiles() {
    const query = $("layoutSearch").value.toLowerCase().trim();
    const match = (p) =>
      [...p.exact, ...p.neighbors, ...p.sections, ...p.evidence].find((name) =>
        name.toLowerCase().includes(query),
      );
    const matchesPath = (f) => !query || f.source.toLowerCase().includes(query);
    const options = files.filter(
      (f) =>
        ($("layoutScope").value === "all" || f.app) &&
        (matchesPath(f) || f.pages.some(match)),
    );
    const list = $("layoutFiles");
    list.innerHTML =
      options
        .map(
          (f) => `<button title="${esc(f.source)}">
      <strong>${esc(sourceLabel(f.source))}</strong>
      <span>${pages(f.pages.length)} · ${fmt(f.code.length)} with code</span>
    </button>`,
        )
        .join("") || "<p>No matching files</p>";
    function choose(index) {
      for (const button of list.children)
        button.setAttribute(
          "aria-pressed",
          String(button === list.children[index]),
        );
      file = options[index];
      matches = new Map();
      if (file && !matchesPath(file)) {
        for (const p of file.pages) {
          const name = match(p);
          if (name) matches.set(p, name);
        }
      }
      pair = 0;
      codeOnly = false;
      limit = 50;
      drawFile();
    }
    list.onclick = (event) => {
      const button = event.target.closest("button");
      if (button) choose([...list.children].indexOf(button));
    };
    choose(Math.max(0, options.indexOf(file)));
  }

  // One horizontal scale for observed file offsets. Use ranges so a large sparse file
  // never allocates a cell for every untouched page.
  function map() {
    const end = Math.max(file.ranges.at(-1).end, file.cache.at(-1)?.end || 0);
    const bars = (items, color) =>
      items
        .map(
          ({ start, end: stop }) =>
            `<i style="left:${(start / end) * 100}%;width:${((stop - start) / end) * 100}%;background:${color}"
        title="${start + 1 === stop ? "Page " + start : "Pages " + start + "–" + (stop - 1)}"></i>`,
        )
        .join("");
    const track = (label, items, color) =>
      `<div>${label}</div><div class="strip">${bars(items, color)}</div>`;
    const spans = (list) =>
      list.map((p) => ({ start: p.index, end: p.index + 1 }));
    const majorPages = file.pages.filter((p) => p.major);
    return `<div class="layout-map">
      ${file.cached ? track("Cache added", file.cache, "#95a8bc") : ""}
      ${track("Faulted", file.ranges, "#3572b6")}
      ${track("With code", spans(file.code), "#008271")}
      ${track(majorLabel, spans(majorPages), "#b96216")}
      <div></div><div class="scale"><span>0</span><span>File offset</span><span>${size(end * run.pageSize)}</span></div>
    </div>`;
  }

  function drawFile() {
    const main = $("fileLayout");
    main.scrollTop = 0;
    if (!file) {
      main.innerHTML = files.length
        ? "<h2>No matching files</h2>"
        : "<h2>No file offsets resolved</h2><p>Open the event explorer to inspect stacks and capture details. A caller alone cannot identify a faulted file page.</p>";
      return;
    }
    const hint = android
      ? (file.cached
          ? `Cache insertions covered ${pages(file.cached)} (${size(file.cached * run.pageSize)}). They may include readahead and activity from other processes.`
          : "No cache insertion range was recorded for this file.") +
        " Major faults and cache insertions cannot measure physical bytes read."
      : "Instruments distinguishes file-backed page-ins from cache hits. Other VM operations remain in the event explorer." +
        (run.provenance?.target_kind === "simulator"
          ? " Simulator I/O reflects the Mac host."
          : "");
    main.innerHTML = `<h2>${esc(sourceLabel(file.source))}</h2>
      <details class="file-path"><summary>Full path</summary>${esc(file.source)}</details>
      <div class="file-metrics">${metric(file.pages.length, "Distinct pages")}
        ${metric(file.ranges.length, "Contiguous ranges")}${metric(file.code.length, "Pages with code")}
        ${metric(file.major, majorLabel)}</div>
      ${map()}<p class="io-hint">${hint}</p>
      <section id="layoutPairs"></section>
      <div class="touch-heading"><h3>First touches${matches.size ? " · " + pages(matches.size) + " matching" : ""}</h3>
        <label ${matches.size ? "hidden" : ""}><input type="checkbox" id="codeOnly" ${file.code.length ? "" : "disabled"}> Pages with code</label>
      </div>
      <div id="touches"></div>`;
    $("codeOnly").onchange = () => {
      codeOnly = $("codeOnly").checked;
      limit = 50;
      drawPages();
    };
    $("layoutPairs").hidden = matches.size > 0;
    if (!matches.size) drawPairs();
    drawPages();
  }

  function drawPairs() {
    const host = $("layoutPairs"),
      pairs = file.pairs;
    if (!pairs.length) {
      host.innerHTML = `<h3>Code locality</h3><p>${
        file.code.length < 2
          ? "Fewer than two touched pages contain identified code. No layout comparison is possible."
          : "The identified code pages form one contiguous range."
      }</p>`;
      return;
    }
    const { from, to, elapsed, distance } = pairs[pair];
    function endpoint(p) {
      // Describe the first access only. A later exact hit cannot identify the earlier event.
      const e = p.first,
        record = e.attribution?.match(
          /^(DEX code header|DEX metadata) · (.+)$/,
        );
      const count = p.nameCount || p.neighbors.size;
      const label = e.code?.length
        ? e.code.join(", ")
        : record?.[2] ||
          [...p.neighbors].slice(0, 2).join(", ") ||
          e.section ||
          "Unnamed code";
      const evidence = e.code?.length
        ? "At fault offset"
        : record?.[1] || "On page";
      return `<button data-touch="${p.index}"><span>Page ${fmt(p.index)} · ${ms(p.first.time)}</span>
        <strong>${esc(label)}</strong>
        <small>${evidence}${count > 1 ? " · " + fmt(count) + " names on page" : ""} · Inspect page ↓</small></button>`;
    }
    host.innerHTML = `<div class="touch-heading"><h3>Code locality</h3><div>
      <button id="prevPair" aria-label="Previous pair" ${pair ? "" : "disabled"}>←</button>
      ${pair + 1} of ${pairs.length}
      <button id="nextPair" aria-label="Next pair" ${pair + 1 < pairs.length ? "" : "disabled"}>→</button></div></div>
      <p>First touched <b>${ms(elapsed)} apart</b>, separated by <b>${size(distance * run.pageSize)}</b> in this file.</p>
      <div class="pair">${endpoint(from)}${endpoint(to)}</div>
      <p class="io-hint">Successive first touches across separate code ranges, shortest interval first. Check the names against a CPU profile before changing layout. A page can contain code that never ran.</p>`;
    for (const id of ["prevPair", "nextPair"]) {
      $(id).onclick = () => {
        pair += id === "nextPair" ? 1 : -1;
        drawPairs();
        ($(id).disabled ? host.querySelector("button:enabled") : $(id)).focus();
      };
    }
    for (const button of host.querySelectorAll("[data-touch]"))
      button.onclick = () => {
        const rows = codeOnly ? file.code : file.pages;
        const i = rows.findIndex(
          (p) => p.index === Number(button.dataset.touch),
        );
        limit = Math.max(limit, i + 1);
        drawPages();
        const row = $("touches").children[i + 1];
        row.open = true;
        row.scrollIntoView({ block: "nearest" });
      };
  }

  function drawPages() {
    const rows = matches.size
      ? [...matches.keys()]
      : codeOnly
        ? file.code
        : file.pages;
    const host = $("touches");
    const names = (label, items) =>
      items.length
        ? `<b>${label}</b><ul>${items.map((s) => "<li>" + esc(s) + "</li>").join("")}</ul>`
        : "";
    host.innerHTML =
      `<div class="page-row"><span>Time</span><span>Page</span><span>Contents</span><span>Events</span></div>` +
      rows
        .slice(0, limit)
        .map((p, i) => {
          const e = p.first;
          const label =
            matches.get(p) ||
            e.code?.join(", ") ||
            [e.detail?.dex, e.section || e.segment]
              .filter(Boolean)
              .join(" · ") ||
            "Unknown contents";
          return `<details><summary class="page-row">
          <span>${ms(e.time)}</span><span>${fmt(p.index)}</span><span>${esc(label)}</span>
          <span>${fmt(p.faults)}${p.major ? " <b>· " + fmt(p.major) + " " + (android ? "major" : p.major === 1 ? "page-in" : "page-ins") + "</b>" : ""}</span>
          </summary><div class="page-info"></div></details>`;
        })
        .join("") +
      (rows.length > limit
        ? '<button id="morePages">Show more pages</button>'
        : "");
    host.querySelectorAll("details").forEach((row, i) => {
      row.ontoggle = () => {
        if (!row.open || row.lastElementChild.hasChildNodes()) return;
        const p = rows[i],
          e = p.first;
        row.lastElementChild.innerHTML = `
          <p>Page offset 0x${(p.index * run.pageSize).toString(16)} · First fault on ${esc(e.thread)}</p>
          <button data-inspect="${i}">Inspect first fault and stack →</button>
          ${names("At fault offsets", [...p.exact])}
          ${names("Mapping evidence", [...p.evidence])}
          ${names(
            "Code on this page",
            [...p.neighbors].filter((n) => !p.exact.has(n)),
          )}
          ${p.nameCount ? "<p>Showing a subset of " + fmt(p.nameCount) + " names on this page.</p>" : ""}`;
      };
    });
    host.onclick = (event) => {
      if (event.target.id === "morePages") {
        limit += 50;
        drawPages();
      }
      if (event.target.dataset.inspect)
        inspect(rows[event.target.dataset.inspect].first);
    };
  }
  $("layoutScope").onchange = listFiles;
  $("layoutSearch").oninput = listFiles;
  listFiles();
}
