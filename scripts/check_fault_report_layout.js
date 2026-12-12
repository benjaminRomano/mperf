// Run with playwright-cli run-code on a generated Android or iOS fixture report.
async (page) => {
  const files = page.locator("#layoutFiles button");
  const chosen = page.locator('#layoutFiles [aria-pressed="true"]');
  const selected = await chosen.getAttribute("title");
  const viewport = page.viewportSize();
  await page.setViewportSize({ width: 390, height: 844 });
  if (
    await page.evaluate(() => document.documentElement.scrollWidth > innerWidth)
  )
    throw Error("Startup layout overflows the viewport");
  if ((await files.count()) > 1) {
    const other = await files.nth(1).getAttribute("title");
    await files.nth(1).click();
    if ((await chosen.getAttribute("title")) !== other)
      throw Error("File selection did not follow the clicked path");
    await files.first().click();
  }
  const search = page.locator("#layoutSearch");
  await search.fill("__no_match_for_layout_test__");
  await page.getByRole("heading", { name: "No matching files" }).waitFor();
  const symbol = await page.evaluate(
    (source) =>
      REPORT.runs[Number(document.getElementById("run").value)].events.find(
        (e) => e.source === source && e.pageCode?.length,
      )?.pageCode[0],
    selected,
  );
  if (symbol) {
    await search.fill(symbol);
    const hits = page.locator("#touches summary").filter({ hasText: symbol });
    await hits.first().waitFor();
  }
  await search.fill("");
  const pair = page.locator("[data-touch]").first();
  if (await pair.count()) {
    await page.locator("#codeOnly").check();
    await pair.click();
  } else await page.locator("summary.page-row").first().click();
  const row = page.locator("#touches details[open]");
  const index = Number(
    (await row.locator("summary span").nth(1).innerText()).replaceAll(",", ""),
  );
  const first = await page.evaluate(
    ({ selected, index }) => {
      const run = REPORT.runs[Number(document.getElementById("run").value)];
      return run.events.find(
        (e) =>
          e.source === selected &&
          e.page === index &&
          (!e.detail?.["VM operation"] ||
            ["File Backed Page In", "Page Cache Hit"].includes(
              e.detail["VM operation"],
            )),
      ).order;
    },
    { selected, index },
  );
  await row.locator("[data-inspect]").click();
  for (const [width, height] of [
    [375, 740],
    [844, 390],
  ]) {
    await page.setViewportSize({ width, height });
    await page.locator("#detail").scrollIntoViewIfNeeded();
    const detail = await page.locator("#detail").boundingBox();
    if (!detail || detail.height < 100 || detail.y + detail.height > height + 1)
      throw Error("Selected fault is clipped on a phone");
  }
  if (
    (await page.locator("#source").inputValue()) !== selected ||
    !(await page.locator("#detail").innerText()).includes("#" + first + " ·")
  )
    throw Error(
      "The explorer did not open the first event for the selected page",
    );
  await page.locator("#showLayout").click();
  if (viewport) await page.setViewportSize(viewport);
  await row.waitFor();
  await page.locator("#layoutScope").selectOption("all");
  if ((await files.count()) < 1) throw Error("All files is empty");
};
