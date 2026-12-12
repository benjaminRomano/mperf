# Startup fault symbols

## iOS

Pass the matching app and repeat `--dsym` for each stripped image. This works during collection and offline.

```sh
mperf faults ios --skip-collect --out startup --app Example.app \
  --dsym Example.app.dSYM --dsym Startup.dylib.dSYM --no-open
```

The app supplies file layout. An optional dSYM bundle or DWARF file supplies
instruction symbol starts from its Mach-O symbol table when its UUID and
architecture match the loaded image. Symbol starts on a page do not identify
the particular function accessed. The processor leaves the end offset unknown
when a symbol has no size. Each input binary is limited to 512 MiB.

Check `image_uuids` in `capture_metadata.json` and `matched_dsyms`,
`unmatched_dsyms`, `app_code_pages` and `named_app_code_pages` in
`page_fault_stats.json`. The latter counts pages with at least one named start.
