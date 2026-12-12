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

## Android app methods

```sh
mperf faults android --skip-collect --out startup --mapping mapping.txt --no-open
```

Use the R8 or ProGuard file produced with the installed APK. Explicit map ID
mismatches suppress decoding. A missing ID produces a warning. Class names and
unambiguous method prototypes can be restored, including rewritten signatures.
The fault offsets alone cannot reconstruct inlined source frames or line numbers.

`fault_details.json` records file-relative, half-open byte ranges in `page_ranges`.
The `name` reflects a matching mapping, while `profile` retains the exact packaged
DEX descriptor for ART. ODEX ranges require the device's oatdump output and
matching APK, VDEX and ODEX hashes. Aliases can share one instruction range.

## Android native libraries

```sh
mperf faults android --skip-collect --out startup --native-symbols path/to/unstripped
```

Repeat `--native-symbols` with unstripped ELF files or directories containing
`.so` files. The analyzer requires a unique GNU build ID match with the same ELF
class and machine. Each supplied file is limited to 512 MiB. It translates function
addresses back into the captured binary, including stored libraries inside APKs.
Standalone native stack frames can also use the matching image with
`llvm-symbolizer`. See `native_symbol_matches` in `capture_metadata.json`.
