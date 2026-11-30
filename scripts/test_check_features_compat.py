#!/usr/bin/env python3
"""Tests for scripts/check-features-compat.

Run with:

    python3 scripts/test_check_features_compat.py

Covers the two compatibility rules between an older version (base,
staging) and a newer one (head, develop) that share a database.
"""

import importlib.machinery
import importlib.util
import pathlib
import sys
import unittest

# Loading scripts/check-features-compat would otherwise emit scripts/__pycache__/.
sys.dont_write_bytecode = True

SCRIPT_PATH = pathlib.Path(__file__).resolve().parent / "check-features-compat"


def load_script():
    loader = importlib.machinery.SourceFileLoader("check_features_compat", str(SCRIPT_PATH))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


cfc = load_script()


def features_source(supported, default, no_migration=(), flags=None,
                    frontend_only=(), backend_only=()):
    """A minimal features.cljc with the given sets."""
    def literal(values):
        return "#{" + " ".join(f'"{v}"' for v in sorted(values)) + "}"

    flag_lines = "\n".join(f'    :feature-{f.replace("/", "-")} "{f}"'
                           for f in sorted(flags or ()))
    return f"""
(def supported-features
  {literal(supported)})

(def default-features
  {literal(default)})

(def frontend-only-features
  {literal(frontend_only)})

(def backend-only-features
  {literal(backend_only)})

(def no-migration-features
  (-> {literal(no_migration)}
      (into frontend-only-features)
      (into backend-only-features)))

(defn- flag->feature
  [flag]
  (case flag
{flag_lines}
    nil))

(defn migrate-legacy-features
  [features]
  features)
"""


def errors(base, head):
    return cfc.check(cfc.parse_features(base), cfc.parse_features(head))


class ParseTest(unittest.TestCase):
    def test_reads_every_set(self):
        source = features_source(supported={"a/v1", "b/v1"}, default={"a/v1"},
                                 no_migration={"a/v1"}, flags={"b/v1"},
                                 frontend_only={"fe/v1"}, backend_only={"be/v1"})
        parsed = cfc.parse_features(source)
        self.assertEqual(parsed["supported"], {"a/v1", "b/v1"})
        self.assertEqual(parsed["default"], {"a/v1"})
        self.assertEqual(parsed["flags"], {"b/v1"})
        self.assertEqual(parsed["no-migration"], {"a/v1", "fe/v1", "be/v1"})

    def test_reads_the_real_file(self):
        path = SCRIPT_PATH.parent.parent / cfc.FEATURES_PATH
        parsed = cfc.parse_features(path.read_text(encoding="utf-8"))
        self.assertIn("components/v2", parsed["supported"])
        self.assertIn("components/v2", parsed["default"])
        self.assertTrue(parsed["flags"])

    def test_missing_set_is_an_error(self):
        with self.assertRaises(ValueError):
            cfc.parse_features("(def default-features #{})")


class CheckTest(unittest.TestCase):
    def test_same_features_are_compatible(self):
        source = features_source(supported={"a/v1"}, default={"a/v1"})
        self.assertEqual(errors(source, source), [])

    def test_feature_unknown_on_base_fails(self):
        base = features_source(supported={"a/v1"}, default={"a/v1"})
        head = features_source(supported={"a/v1", "new/v1"}, default={"a/v1", "new/v1"},
                               no_migration={"new/v1"})
        result = errors(base, head)
        self.assertEqual(len(result), 1)
        self.assertIn("'new/v1'", result[0])
        self.assertIn("supported-features", result[0])

    def test_enabled_feature_needing_a_migration_on_base_fails(self):
        # The token-values/v1 case: base supports it but would ask the
        # files of a marked team for a migration.
        base = features_source(supported={"a/v1", "new/v1"}, default={"a/v1"})
        head = features_source(supported={"a/v1", "new/v1"}, default={"a/v1", "new/v1"},
                               no_migration={"new/v1"})
        result = errors(base, head)
        self.assertEqual(len(result), 1)
        self.assertIn("no-migration-features", result[0])

    def test_feature_enabled_by_a_flag_counts(self):
        base = features_source(supported={"a/v1", "opt/v1"}, default={"a/v1"})
        head = features_source(supported={"a/v1", "opt/v1"}, default={"a/v1"},
                               flags={"opt/v1"})
        self.assertEqual(len(errors(base, head)), 1)

    def test_base_that_knows_the_feature_passes(self):
        base = features_source(supported={"a/v1", "new/v1"}, default={"a/v1"},
                               no_migration={"new/v1"})
        head = features_source(supported={"a/v1", "new/v1"}, default={"a/v1", "new/v1"},
                               no_migration={"new/v1"})
        self.assertEqual(errors(base, head), [])

    def test_frontend_only_features_need_no_migration(self):
        base = features_source(supported={"a/v1", "ui/v1"}, default={"a/v1"},
                               frontend_only={"ui/v1"})
        head = features_source(supported={"a/v1", "ui/v1"}, default={"a/v1"},
                               flags={"ui/v1"}, frontend_only={"ui/v1"})
        self.assertEqual(errors(base, head), [])

    def test_feature_enabled_by_default_on_base_passes(self):
        base = features_source(supported={"a/v1"}, default={"a/v1"})
        head = features_source(supported={"a/v1"}, default={"a/v1"})
        self.assertEqual(errors(base, head), [])


class MainTest(unittest.TestCase):
    def test_exit_codes(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            ok = tmp / "ok.cljc"
            ok.write_text(features_source(supported={"a/v1"}, default={"a/v1"}))
            bad = tmp / "bad.cljc"
            bad.write_text(features_source(supported={"a/v1", "n/v1"}, default={"a/v1"}))
            self.assertEqual(cfc.main(["--base-file", str(ok), "--head-file", str(ok)]), 0)
            self.assertEqual(cfc.main(["--base-file", str(ok), "--head-file", str(bad)]), 1)
            self.assertEqual(cfc.main(["--base-file", str(tmp / "missing"),
                                       "--head-file", str(ok)]), 2)


if __name__ == "__main__":
    unittest.main()
