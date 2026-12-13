import hashlib
from importlib.util import module_from_spec, spec_from_file_location
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).resolve().parents[3] / "scripts/android-experiment.py"
SPEC = spec_from_file_location("android_experiment", SCRIPT)
experiment = module_from_spec(SPEC)
SPEC.loader.exec_module(experiment)


class AndroidExperimentTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)

    def test_apk_dex_must_match_r8_metadata_and_expected_profile(self):
        apk = self.out / "fixture.apk"
        aab = self.out / "fixture.aab"
        dex = b"startup"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("classes.dex", dex)
        entry = {"checksum": hashlib.sha256(dex).hexdigest(), "startup": True}
        with zipfile.ZipFile(aab, "w") as archive:
            archive.writestr("BUNDLE-METADATA/com.android.tools/r8.json", json.dumps({"dexFiles": [entry]}))
        self.assertEqual([entry], experiment.verify_layout(apk, aab, True))
        with self.assertRaises(ValueError):
            experiment.verify_layout(apk, aab, False)
        with zipfile.ZipFile(apk, "a") as archive:
            archive.writestr("classes2.dex", b"unexpected")
        with self.assertRaises(ValueError):
            experiment.verify_layout(apk, aab, True)

    def test_rebuild_uses_only_recurring_source_methods_from_the_export(self):
        owner = "SLcom/bromano/mperf/fixture/FixtureActivity;->"
        rules = [owner + "start()V", owner + "$r8$lambda()V", "SLother/App;->start()V", owner + "once()V"]
        hits = [{"rule": rule, "launches": 2} for rule in rules[:3]]
        hits.append({"rule": rules[-1], "launches": 1})
        analysis = {"baseline": {"pages": [{"evidence": {"sampled": hits}}]}}
        experiment.write(self.out / "analysis.json", analysis)
        profile = self.out / "startup-prof.txt"
        profile.write_text("\n".join(rules))
        self.assertEqual(rules[:1], experiment.source_rules(self.out))
        profile.write_text("\n".join(rules[1:]))
        with self.assertRaises(ValueError):
            experiment.source_rules(self.out)

    def test_rejects_warm_cache_or_unexpected_build(self):
        apk = self.out / "target.apk"
        apk.write_bytes(b"apk")
        capture = {"binaries": {"base.apk": hashlib.sha256(b"apk").hexdigest()},
                   "metrics": {"residentPages": 0}, "settings": {"launch": "cold"}}
        folder = self.out / "run-01"
        folder.mkdir()
        experiment.write(folder / "capture.json", capture)
        experiment.verify_captures(self.out, apk, 1)
        capture["metrics"]["residentPages"] = 2
        experiment.write(folder / "capture.json", capture)
        with self.assertRaises(ValueError):
            experiment.verify_captures(self.out, apk, 1)
        capture["metrics"]["residentPages"] = 0
        experiment.write(folder / "capture.json", capture)
        apk.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            experiment.verify_captures(self.out, apk, 1)

    def test_locations_deduplicate_faulted_pages_without_assuming_execution(self):
        rule = "SLapp/Test;->load()V"
        page = {"file": "base.vdex", "index": 7, "ranges": [{"profile": rule[1:]}, {"profile": None}]}
        for i in range(2):
            folder = self.out / f"run-{i}"
            folder.mkdir()
            experiment.write(folder / "capture.json", {"pages": [page]})
        self.assertEqual({rule: {"base.vdex": [7]}}, experiment.rule_locations(self.out, [rule]))

    def test_overhead_uses_paired_differences_and_excludes_missing_or_lossy_profiles(self):
        pairs = [dict(clean=a, sampled=b, stacks=c, lost=d) for a, b, c, d in
                 [(10, 50, 10, 0), (100, 110, 10, 0), (200, 205, 10, 0), (100, 1, 0, 0), (10, 1, 13, 5)]]
        summary = experiment.sampling_summary(pairs)
        self.assertEqual(3, summary["validPairs"])
        self.assertEqual(10, summary["medianPairedDeltaMs"])
        with self.assertRaises(ValueError):
            experiment.sampling_summary(pairs[2:])


if __name__ == "__main__":
    unittest.main()
