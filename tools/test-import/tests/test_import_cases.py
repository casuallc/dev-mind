import contextlib
import copy
import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import import_cases  # noqa: E402


def program_zip(path: Path, entrypoint: str = "run.sh") -> None:
    manifest = {
        "contractVersion": "1",
        "name": "probe",
        "version": "1.0.0",
        "runtime": "SHELL",
        "entrypoint": entrypoint,
        "targetOs": "ANY",
        "targetArch": "ANY",
    }
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr(".devmind-program.json", json.dumps(manifest))
        archive.writestr(entrypoint, "#!/usr/bin/env bash\nexit 0\n")


def sample(tmp: Path) -> dict:
    (tmp / "assets").mkdir()
    program_zip(tmp / "assets" / "probe.zip")
    return {
        "formatVersion": "1",
        "project": {
            "name": "导入测试项目",
            "path": str(tmp / "repo"),
            "tags": ["import-test"],
            "description": "unit test",
        },
        "assets": [{
            "key": "probe",
            "file": "assets/probe.zip",
            "name": "probe-1.0.0",
            "role": "PROGRAM",
            "review": "APPROVED",
            "reviewNote": "unit test",
        }],
        "modules": [{"key": "func", "name": "功能测试", "sortNo": 1}],
        "suites": [{
            "key": "smoke",
            "name": "导入自检",
            "module": "func",
            "kind": "api",
            "review": "APPROVED",
        }],
        "cases": [{
            "caseKey": "IMPORT-TEST-001",
            "suite": "smoke",
            "title": "程序自检",
            "type": "COMMAND",
            "priority": "P1",
            "tags": ["import-test", "AUTO"],
            "preconditions": ["节点在线"],
            "steps": ["执行 run.sh"],
            "assertions": [{"source": "EXIT_CODE", "op": "EQUALS", "expected": "0"}],
            "executor": {"location": "NODE", "timeoutSec": 120,
                         "env": {"PROBE_MODE": "selfcheck"}},
            "command": {"command": "bash run.sh", "contractVersion": "1"},
            "source": {"kind": "ASSET", "asset": "probe", "note": "unit test"},
            "review": "APPROVED",
        }],
    }


class BundleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.data = sample(self.root)
        self.bundle_path = self.root / "bundle.json"
        self.write()

    def tearDown(self):
        self.temp.cleanup()

    def write(self):
        self.bundle_path.write_text(json.dumps(self.data, ensure_ascii=False), encoding="utf-8")

    def load(self):
        return import_cases.Bundle(self.bundle_path)

    def test_valid_bundle_builds_spec(self):
        bundle = self.load()
        self.assertEqual({"assets": 1, "modules": 1, "suites": 1, "cases": 1},
                         bundle.summary())
        case = bundle.cases[0]
        self.assertEqual("ASSET", case["_spec"]["source"]["kind"])
        self.assertEqual("1", case["_spec"]["command"]["contractVersion"])
        self.assertEqual("PROBE_MODE", next(iter(case["_spec"]["executor"]["env"])))
        self.assertEqual("probe", case["_asset_key"])

    def test_unknown_field_is_rejected(self):
        self.data["cases"][0]["weight"] = 2
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "未知字段"):
            self.load()

    def test_secret_env_is_rejected(self):
        self.data["cases"][0]["executor"]["env"]["KAFKA_PASSWORD"] = "plain-text"
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "疑似密钥"):
            self.load()

    def test_command_must_contain_entrypoint(self):
        self.data["cases"][0]["command"]["command"] = "bash other.sh"
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "必须调用程序入口"):
            self.load()

    def test_program_asset_requires_contract(self):
        del self.data["cases"][0]["command"]["contractVersion"]
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "contractVersion"):
            self.load()

    def test_duplicate_case_key_is_rejected(self):
        self.data["cases"].append(copy.deepcopy(self.data["cases"][0]))
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "caseKey 重复"):
            self.load()

    def test_asset_file_must_stay_inside_bundle_directory(self):
        self.data["assets"][0]["file"] = "../outside.zip"
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "位于导入包目录内"):
            self.load()

    def test_manual_case_rejects_assertions(self):
        case = self.data["cases"][0]
        case["type"] = "MANUAL"
        case.pop("command", None)
        case.pop("source", None)
        case["assertions"] = [{"source": "EXIT_CODE", "op": "EQUALS", "expected": "0"}]
        self.write()
        with self.assertRaisesRegex(import_cases.BundleError, "MANUAL"):
            self.load()

    def test_validate_only_cli_writes_report(self):
        report = self.root / "report.json"
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = import_cases.main([str(self.bundle_path), "--validate-only",
                                      "--report", str(report)])
        self.assertEqual(0, code, stderr.getvalue())
        saved = json.loads(report.read_text(encoding="utf-8"))
        self.assertEqual("validated", saved["status"])
        self.assertEqual(1, saved["bundleSummary"]["cases"])

    def test_invalid_cli_returns_two(self):
        self.data["formatVersion"] = "2"
        self.write()
        report = self.root / "report.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = import_cases.main([str(self.bundle_path), "--validate-only",
                                      "--report", str(report)])
        self.assertEqual(2, code)
        self.assertEqual("invalid", json.loads(report.read_text(encoding="utf-8"))["status"])

    def test_sanitize_url_removes_credentials(self):
        self.assertEqual("http://127.0.0.1:8080/api",
                         import_cases.sanitize_url("http://user:secret@127.0.0.1:8080/api"))


if __name__ == "__main__":
    unittest.main()
