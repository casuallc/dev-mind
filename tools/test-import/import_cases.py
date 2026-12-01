#!/usr/bin/env python3
"""Dev-Mind CAP-104 测试用例批量导入器（仅标准库）。

规范见 docs/design/CAP-104-batch-import-spec.md 与同目录 bundle.schema.json。
导入过程只调用现有 REST API，不新增服务端接口；默认幂等，重复执行不会重复建实体。
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

FORMAT_VERSION = "1"
MANIFEST_NAME = ".devmind-program.json"
CASE_KEY = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
LOCAL_KEY = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
HTTP_METHOD = re.compile(r"^[A-Za-z]{1,16}$")
SECRET_KEY = re.compile(
    r"(?i)(?:^|[_\-])(password|passwd|secret|token|credential|api[-_]?key|"
    r"access[-_]?key|private[-_]?key|sasl[-_]?jaas)(?:$|[_\-])")

TOP_LEVEL = {"$schema", "formatVersion", "project", "assets", "modules", "suites", "cases"}
PROJECT_FIELDS = {"id", "name", "createIfMissing", "path", "sourceType", "remoteUrl",
                  "integrationId", "defaultBranch", "tags", "description", "status"}
ASSET_FIELDS = {"key", "file", "name", "role", "note", "review", "reviewNote"}
MODULE_FIELDS = {"key", "name", "description", "tags", "owner", "sortNo"}
SUITE_FIELDS = {"key", "name", "module", "kind", "owner", "tags", "review", "reviewNote"}
CASE_FIELDS = {"caseKey", "suite", "title", "type", "priority", "tags", "preconditions",
               "steps", "assertions", "cleanup", "executor", "http", "command", "manual",
               "source", "review", "reviewNote", "metadata"}
EXECUTOR_FIELDS = {"location", "labels", "nodeId", "timeoutSec", "retry", "env"}
RETRY_FIELDS = {"max", "on"}
HTTP_FIELDS = {"method", "path", "params", "headers", "body"}
COMMAND_FIELDS = {"command", "workingDir", "contractVersion"}
SOURCE_FIELDS = {"kind", "asset", "assetId", "note"}
ASSERTION_FIELDS = {"source", "op", "selector", "expected"}

TYPES = {"HTTP", "COMMAND", "MANUAL"}
HTTP_ASSERTIONS = {"HTTP_STATUS", "HEADER", "JSON_PATH", "BODY"}
COMMAND_ASSERTIONS = {"EXIT_CODE", "STDOUT", "STDERR", "FILE_EXISTS", "FILE_SHA256", "CUSTOM"}
OPS = {"EQUALS", "CONTAINS", "NOT_CONTAINS", "REGEX", "EXISTS", "NOT_EXISTS"}
ASSET_REVIEW = {"DRAFT", "APPROVED", "REJECTED"}
ENTITY_REVIEW = {"DRAFT", "APPROVED", "DEPRECATED"}
RUNTIMES = {"JAVA", "NATIVE", "NODE", "PYTHON", "SHELL"}


class BundleError(ValueError):
    """导入包不满足规范，未开始写入。"""


class ImportFailure(RuntimeError):
    """服务端状态与导入包冲突，导入中止。"""


class ApiError(RuntimeError):
    def __init__(self, method: str, path: str, status: int, message: str):
        self.method = method
        self.path = path
        self.status = status
        self.message = message
        super().__init__(f"{method} {path} -> HTTP {status}: {message}")


def utc_now() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise BundleError(message)


def upper(value: Any, where: str, field: str) -> str:
    require(isinstance(value, str) and value.strip() != "", f"{where}.{field} 必须是非空字符串")
    return value.strip().upper()


def text(value: Any, where: str, max_len: int = 0) -> str:
    require(isinstance(value, str) and value.strip() != "", f"{where} 必须是非空字符串")
    out = value.strip()
    if max_len:
        require(len(out) <= max_len, f"{where} 超长（≤{max_len}）")
    return out


def optional_text(value: Any, where: str, max_len: int = 0) -> Optional[str]:
    if value is None:
        return None
    require(isinstance(value, str), f"{where} 必须是字符串")
    out = value.strip()
    if not out:
        return None
    if max_len:
        require(len(out) <= max_len, f"{where} 超长（≤{max_len}）")
    return out


def mapping(value: Any, where: str, required: bool = True) -> Dict[str, Any]:
    if value is None and not required:
        return {}
    require(isinstance(value, dict), f"{where} 必须是对象")
    return value


def string_list(value: Any, where: str, max_items: int = 100, max_len: int = 2000) -> List[str]:
    require(isinstance(value, list), f"{where} 必须是字符串数组")
    require(len(value) <= max_items, f"{where} 条目过多（≤{max_items}）")
    out = []
    for index, item in enumerate(value):
        out.append(text(item, f"{where}[{index}]", max_len))
    return out


def string_map(value: Any, where: str) -> Dict[str, str]:
    if value is None:
        return {}
    require(isinstance(value, dict), f"{where} 必须是字符串映射")
    out = {}
    for key, item in value.items():
        require(isinstance(key, str) and key.strip() != "", f"{where} 含空键")
        require(isinstance(item, str), f"{where}.{key} 必须是字符串")
        out[key.strip()] = item
    return out


def check_fields(value: Dict[str, Any], allowed: set, where: str) -> None:
    unknown = sorted(set(value) - allowed)
    if unknown:
        raise BundleError(f"{where} 含未知字段 {unknown}；扩展信息请放 metadata")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_program_manifest(path: Path, where: str) -> Dict[str, Any]:
    try:
        with zipfile.ZipFile(path) as archive:
            names = set(archive.namelist())
            require(MANIFEST_NAME in names, f"{where} 的 ZIP 根目录缺少 {MANIFEST_NAME}")
            info = archive.getinfo(MANIFEST_NAME)
            require(info.file_size <= 64 * 1024, f"{where} 的程序清单超长（≤64KB）")
            raw = archive.read(MANIFEST_NAME)
    except zipfile.BadZipFile as exc:
        raise BundleError(f"{where} 不是合法 ZIP: {exc}") from exc
    try:
        manifest = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise BundleError(f"{where} 的程序清单不是合法 UTF-8 JSON: {exc}") from exc
    require(isinstance(manifest, dict), f"{where} 的程序清单必须是对象")
    require(str(manifest.get("contractVersion", "")).strip() == "1",
            f"{where} 的程序清单 contractVersion 必须是 \"1\"")
    runtime = str(manifest.get("runtime", "")).strip().upper()
    require(runtime in RUNTIMES, f"{where} 的程序 runtime 必须是 {sorted(RUNTIMES)}")
    entrypoint = str(manifest.get("entrypoint", "")).strip()
    require(bool(entrypoint), f"{where} 的程序清单缺少 entrypoint")
    require(entrypoint.endswith((".sh", ".bash")), f"{where} 的程序 entrypoint 必须是 .sh/.bash")
    entry = Path(entrypoint)
    require(not entry.is_absolute() and ".." not in entry.parts,
            f"{where} 的程序 entrypoint 必须是包内相对路径")
    return manifest


def check_secret_env(env: Dict[str, str], where: str) -> None:
    for key, value in env.items():
        if value and SECRET_KEY.search(key):
            raise BundleError(
                f"{where} 含疑似密钥环境变量 {key}；密钥只能由执行节点宿主环境提供，"
                "不能写入导入包或用例 spec")


def check_secret_keys(value: Dict[str, str], where: str) -> None:
    for key in value:
        if SECRET_KEY.search(key) or key.lower() in ("authorization", "cookie", "set-cookie"):
            raise BundleError(
                f"{where} 含疑似凭据字段 {key}；导入包不得携带账号、密码、token 或 Cookie")


def normalize_relative_dir(value: Any, where: str) -> Optional[str]:
    raw = optional_text(value, where, 256)
    if raw is None:
        return None
    out = raw.replace("\\", "/")
    require(not out.startswith("/") and ":" not in out and ".." not in out.split("/"),
            f"{where} 必须是程序包内相对路径（不能是绝对路径或含 ..）")
    return out


class Bundle:
    """解析并离线校验导入包；不访问服务端。"""

    def __init__(self, path: Path):
        self.path = Path(path).resolve()
        require(self.path.is_file(), f"导入包不存在: {self.path}")
        self.base_dir = self.path.parent
        try:
            self.raw = json.loads(self.path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            raise BundleError(f"导入包不是合法 JSON: {exc}") from exc
        require(isinstance(self.raw, dict), "导入包根节点必须是对象")
        check_fields(self.raw, TOP_LEVEL, "bundle")
        require(str(self.raw.get("formatVersion", "")) == FORMAT_VERSION,
                f"formatVersion 必须是 \"{FORMAT_VERSION}\"")
        self.project: Dict[str, Any] = {}
        self.assets: Dict[str, Dict[str, Any]] = {}
        self.modules: Dict[str, Dict[str, Any]] = {}
        self.suites: Dict[str, Dict[str, Any]] = {}
        self.cases: List[Dict[str, Any]] = []
        self._validate()

    def _validate(self) -> None:
        self._validate_project()
        for index, raw in enumerate(self._objects("assets", "assets")):
            asset = self._validate_asset(raw, index)
            require(asset["key"] not in self.assets, f"assets 内 key 重复: {asset['key']}")
            self.assets[asset["key"]] = asset
        self._validate_unique_assets()
        for index, raw in enumerate(self._objects("modules", "modules")):
            module = self._validate_module(raw, index)
            require(module["key"] not in self.modules, f"modules 内 key 重复: {module['key']}")
            require(all(m["name"] != module["name"] for m in self.modules.values()),
                    f"modules 内 name 重复: {module['name']}")
            self.modules[module["key"]] = module
        for index, raw in enumerate(self._objects("suites", "suites")):
            suite = self._validate_suite(raw, index)
            require(suite["key"] not in self.suites, f"suites 内 key 重复: {suite['key']}")
            require(all(s["name"] != suite["name"] for s in self.suites.values()),
                    f"suites 内 name 重复: {suite['name']}")
            require(suite.get("_module_key") in self.modules,
                    f"suites[{index}].module 引用了不存在的模块: {suite.get('_module_key')}")
            self.suites[suite["key"]] = suite
        seen_keys = set()
        for index, raw in enumerate(self._objects("cases", "cases")):
            case = self._validate_case(raw, index)
            require(case["caseKey"] not in seen_keys, f"cases 内 caseKey 重复: {case['caseKey']}")
            seen_keys.add(case["caseKey"])
            self.cases.append(case)

    def _objects(self, field: str, where: str) -> List[Dict[str, Any]]:
        value = self.raw.get(field, [])
        require(isinstance(value, list), f"{where} 必须是数组")
        out = []
        for index, item in enumerate(value):
            out.append(mapping(item, f"{where}[{index}]"))
        return out

    def _validate_project(self) -> None:
        raw = mapping(self.raw.get("project"), "project")
        check_fields(raw, PROJECT_FIELDS, "project")
        project: Dict[str, Any] = {}
        if raw.get("id") is not None:
            project["id"] = str(raw["id"]).strip()
            require(bool(project["id"]), "project.id 不能为空")
        name = optional_text(raw.get("name"), "project.name", 128)
        if "id" not in project:
            require(name is not None, "project.name 必填（或提供 project.id 复用已有项目）")
            require(optional_text(raw.get("path"), "project.path") is not None,
                    "创建项目时 project.path 必填（本地 git 仓库路径）")
        if name:
            project["name"] = name
        project["createIfMissing"] = raw.get("createIfMissing", True)
        require(isinstance(project["createIfMissing"], bool), "project.createIfMissing 必须是布尔值")
        for field in ("path", "remoteUrl", "defaultBranch", "description", "status"):
            value = optional_text(raw.get(field), f"project.{field}",
                                  4000 if field == "description" else 512)
            if value is not None:
                project[field] = value
        if project.get("remoteUrl"):
            parsed = urllib.parse.urlsplit(project["remoteUrl"])
            require(not parsed.username and not parsed.password,
                    "project.remoteUrl 不能包含用户名/密码；请使用集成凭证")
        if raw.get("sourceType") is not None:
            project["sourceType"] = upper(raw["sourceType"], "project", "sourceType")
        if raw.get("tags") is not None:
            project["tags"] = string_list(raw["tags"], "project.tags", max_items=50, max_len=64)
        if raw.get("integrationId") is not None:
            require(isinstance(raw["integrationId"], (int, str)), "project.integrationId 必须是整数或数字字符串")
            project["integrationId"] = raw["integrationId"]
        if project.get("sourceType") == "CLONE":
            require(project.get("remoteUrl"), "project.sourceType=CLONE 时 remoteUrl 必填")
        self.project = project

    def _validate_asset(self, raw: Dict[str, Any], index: int) -> Dict[str, Any]:
        where = f"assets[{index}]"
        check_fields(raw, ASSET_FIELDS, where)
        key = text(raw.get("key"), f"{where}.key", 64)
        require(LOCAL_KEY.match(key), f"{where}.key 只能含字母数字 ._-")
        name = text(raw.get("name"), f"{where}.name", 128)
        file_value = text(raw.get("file"), f"{where}.file", 512)
        path = (self.base_dir / file_value).resolve()
        try:
            path.relative_to(self.base_dir)
        except ValueError as exc:
            raise BundleError(f"{where}.file 必须位于导入包目录内: {file_value}") from exc
        require(path.is_file(), f"{where}.file 不存在或不是文件: {path}")
        role = (raw.get("role") or "DATA").strip().upper() if isinstance(raw.get("role"), str) else "DATA"
        require(role in ("PROGRAM", "DATA"), f"{where}.role 只能是 PROGRAM / DATA")
        manifest = None
        if role == "PROGRAM":
            require(path.suffix.lower() == ".zip", f"{where} PROGRAM 资产必须是 ZIP")
            manifest = read_program_manifest(path, where)
        review = (raw.get("review") or "DRAFT")
        require(isinstance(review, str), f"{where}.review 必须是字符串")
        review = review.strip().upper()
        require(review in ASSET_REVIEW, f"{where}.review 只能是 {sorted(ASSET_REVIEW)}")
        review_note = optional_text(raw.get("reviewNote"), f"{where}.reviewNote", 512)
        require(review != "DRAFT" or review_note is None,
                f"{where}.reviewNote 只能与 review=APPROVED/REJECTED 一起使用")
        return {
            "key": key,
            "file": file_value,
            "path": path,
            "name": name,
            "role": role,
            "note": optional_text(raw.get("note"), f"{where}.note", 512),
            "sha256": sha256_file(path),
            "sizeBytes": path.stat().st_size,
            "manifest": manifest,
            "entrypoint": manifest.get("entrypoint") if manifest else None,
            "review": review,
            "reviewNote": review_note,
        }

    def _validate_unique_assets(self) -> None:
        seen: Dict[Tuple[str, str], str] = {}
        for asset in self.assets.values():
            identity = (asset["name"], asset["role"])
            require(identity not in seen,
                    f"资产 name+role 重复: {asset['name']} ({asset['role']})；"
                    "请把版本号写入 name，避免幂等匹配歧义")
            seen[identity] = asset["key"]

    def _validate_module(self, raw: Dict[str, Any], index: int) -> Dict[str, Any]:
        where = f"modules[{index}]"
        check_fields(raw, MODULE_FIELDS, where)
        key = text(raw.get("key"), f"{where}.key", 64)
        require(LOCAL_KEY.match(key), f"{where}.key 只能含字母数字 ._-")
        module = {
            "key": key,
            "name": text(raw.get("name"), f"{where}.name", 128),
            "description": optional_text(raw.get("description"), f"{where}.description", 1000),
            "tags": optional_text(raw.get("tags"), f"{where}.tags", 512),
            "owner": optional_text(raw.get("owner"), f"{where}.owner", 128),
            "sortNo": raw.get("sortNo", 100),
        }
        require(isinstance(module["sortNo"], int) and module["sortNo"] >= 0,
                f"{where}.sortNo 必须是非负整数")
        return module

    def _validate_suite(self, raw: Dict[str, Any], index: int) -> Dict[str, Any]:
        where = f"suites[{index}]"
        check_fields(raw, SUITE_FIELDS, where)
        key = text(raw.get("key"), f"{where}.key", 64)
        require(LOCAL_KEY.match(key), f"{where}.key 只能含字母数字 ._-")
        kind = (raw.get("kind") or "api")
        require(isinstance(kind, str), f"{where}.kind 必须是字符串")
        kind = kind.strip().lower()
        require(kind in ("api", "smoke"), f"{where}.kind 只能是 api / smoke")
        review = (raw.get("review") or "DRAFT")
        require(isinstance(review, str), f"{where}.review 必须是字符串")
        review = review.strip().upper()
        require(review in ENTITY_REVIEW, f"{where}.review 只能是 {sorted(ENTITY_REVIEW)}")
        review_note = optional_text(raw.get("reviewNote"), f"{where}.reviewNote", 512)
        require(review != "DRAFT" or review_note is None,
                f"{where}.reviewNote 只能与 review=APPROVED/DEPRECATED 一起使用")
        return {
            "key": key,
            "name": text(raw.get("name"), f"{where}.name", 128),
            "_module_key": text(raw.get("module"), f"{where}.module", 64),
            "kind": kind,
            "owner": optional_text(raw.get("owner"), f"{where}.owner", 128),
            "tags": optional_text(raw.get("tags"), f"{where}.tags", 512),
            "review": review,
            "reviewNote": review_note,
        }

    def _validate_case(self, raw: Dict[str, Any], index: int) -> Dict[str, Any]:
        where = f"cases[{index}]"
        check_fields(raw, CASE_FIELDS, where)
        case_key = text(raw.get("caseKey"), f"{where}.caseKey", 128)
        require(CASE_KEY.match(case_key), f"{where}.caseKey 只能含字母数字 ._-（≤128）")
        suite_key = text(raw.get("suite"), f"{where}.suite", 64)
        require(suite_key in self.suites, f"{where}.suite 引用了不存在的套件: {suite_key}")
        title = text(raw.get("title"), f"{where}.title", 128)
        type_name = upper(raw.get("type"), where, "type")
        require(type_name in TYPES, f"{where}.type 只能是 HTTP / COMMAND / MANUAL")
        review = (raw.get("review") or "DRAFT")
        require(isinstance(review, str), f"{where}.review 必须是字符串")
        review = review.strip().upper()
        require(review in ENTITY_REVIEW, f"{where}.review 只能是 {sorted(ENTITY_REVIEW)}")
        review_note = optional_text(raw.get("reviewNote"), f"{where}.reviewNote", 512)
        require(review != "DRAFT" or review_note is None,
                f"{where}.reviewNote 只能与 review=APPROVED/DEPRECATED 一起使用")
        metadata = mapping(raw.get("metadata"), f"{where}.metadata", required=False)

        spec: Dict[str, Any] = {"caseKey": case_key, "title": title, "type": type_name}
        if raw.get("priority") is not None:
            spec["priority"] = text(raw["priority"], f"{where}.priority", 32)
        if raw.get("tags") is not None:
            tags = string_list(raw["tags"], f"{where}.tags", max_items=30, max_len=64)
            require(all("," not in tag for tag in tags), f"{where}.tags 单个标签不能含逗号")
            require(len(",".join(tags)) <= 256, f"{where}.tags 拼接后超长（≤256）")
            spec["tags"] = tags
        for field in ("preconditions", "steps", "cleanup"):
            if raw.get(field) is not None:
                spec[field] = string_list(raw[field], f"{where}.{field}", max_items=50, max_len=2000)
        if raw.get("executor") is not None:
            spec["executor"] = self._validate_executor(raw["executor"], f"{where}.executor", type_name)
        if type_name == "HTTP":
            require(raw.get("http") is not None, f"{where} HTTP 用例缺少 http")
            spec["http"] = self._validate_http(raw["http"], f"{where}.http")
        elif type_name == "COMMAND":
            require(raw.get("command") is not None, f"{where} COMMAND 用例缺少 command")
            spec["command"] = self._validate_command(raw["command"], f"{where}.command")
            if spec.get("executor") is None:
                spec["executor"] = {"location": "NODE"}
        elif type_name == "MANUAL":
            if raw.get("manual") is not None:
                spec["manual"] = self._validate_manual(raw["manual"], f"{where}.manual")
            require(raw.get("assertions") is None or raw["assertions"] == [],
                    f"{where} MANUAL 用例不支持自动断言")
        if raw.get("assertions") is not None:
            spec["assertions"] = self._validate_assertions(
                raw["assertions"], f"{where}.assertions", type_name)
        source = self._validate_source(raw.get("source"), f"{where}.source")
        spec["source"] = source["spec"]
        self._validate_program_link(spec, source, where)
        return {
            "caseKey": case_key,
            "suite": suite_key,
            "title": title,
            "type": type_name,
            "review": review,
            "reviewNote": review_note,
            "metadata": metadata,
            "_asset_key": source.get("asset_key"),
            "_asset_id": source.get("asset_id"),
            "_spec": spec,
        }

    def _validate_executor(self, raw: Any, where: str, type_name: str) -> Dict[str, Any]:
        value = mapping(raw, where)
        check_fields(value, EXECUTOR_FIELDS, where)
        out: Dict[str, Any] = {}
        default_location = "SERVER" if type_name == "HTTP" else "NODE"
        location = value.get("location") or default_location
        location = upper(location, where, "location")
        if type_name == "HTTP":
            require(location in ("SERVER", "NODE"), f"{where}.location 必须是 SERVER / NODE")
        if type_name == "COMMAND":
            require(location == "NODE", f"{where}.location 必须是 NODE（COMMAND 在节点执行）")
        out["location"] = location
        if value.get("labels") is not None:
            out["labels"] = string_list(value["labels"], f"{where}.labels", max_items=20, max_len=64)
        if value.get("nodeId") is not None:
            out["nodeId"] = text(value["nodeId"], f"{where}.nodeId", 128)
        if value.get("timeoutSec") is not None:
            timeout = value["timeoutSec"]
            require(isinstance(timeout, int) and 1 <= timeout <= 86400,
                    f"{where}.timeoutSec 必须在 1~86400 之间")
            out["timeoutSec"] = timeout
        if value.get("retry") is not None:
            retry = mapping(value["retry"], f"{where}.retry")
            check_fields(retry, RETRY_FIELDS, f"{where}.retry")
            item: Dict[str, Any] = {}
            if retry.get("max") is not None:
                require(isinstance(retry["max"], int) and retry["max"] >= 0,
                        f"{where}.retry.max 必须是非负整数")
                item["max"] = retry["max"]
            if retry.get("on") is not None:
                item["on"] = string_list(retry["on"], f"{where}.retry.on", max_items=10, max_len=32)
            out["retry"] = item
        if value.get("env") is not None:
            env = string_map(value["env"], f"{where}.env")
            check_secret_env(env, f"{where}.env")
            out["env"] = env
        return out

    def _validate_http(self, raw: Any, where: str) -> Dict[str, Any]:
        value = mapping(raw, where)
        check_fields(value, HTTP_FIELDS, where)
        method = text(value.get("method"), f"{where}.method", 16)
        require(HTTP_METHOD.match(method), f"{where}.method 非法: {method}")
        path = text(value.get("path"), f"{where}.path", 2048)
        require("?" not in path, f"{where}.path 不能携带查询串；请使用 http.params")
        out: Dict[str, Any] = {"method": method.upper(), "path": path}
        if value.get("params") is not None:
            out["params"] = string_map(value["params"], f"{where}.params")
            check_secret_keys(out["params"], f"{where}.params")
        if value.get("headers") is not None:
            out["headers"] = string_map(value["headers"], f"{where}.headers")
            check_secret_keys(out["headers"], f"{where}.headers")
        if value.get("body") is not None:
            require(isinstance(value["body"], str), f"{where}.body 必须是字符串")
            out["body"] = value["body"]
        return out

    def _validate_command(self, raw: Any, where: str) -> Dict[str, Any]:
        value = mapping(raw, where)
        check_fields(value, COMMAND_FIELDS, where)
        out: Dict[str, Any] = {"command": text(value.get("command"), f"{where}.command", 4000)}
        working_dir = normalize_relative_dir(value.get("workingDir"), f"{where}.workingDir")
        if working_dir is not None:
            out["workingDir"] = working_dir
        contract = optional_text(value.get("contractVersion"), f"{where}.contractVersion", 16)
        if contract is not None:
            require(contract == "1", f"{where}.contractVersion 只支持 \"1\"")
            out["contractVersion"] = contract
        return out

    def _validate_manual(self, raw: Any, where: str) -> Dict[str, Any]:
        value = mapping(raw, where)
        check_fields(value, {"instructions"}, where)
        instructions = optional_text(value.get("instructions"), f"{where}.instructions", 4000)
        return {"instructions": instructions} if instructions else {}

    def _validate_assertions(self, raw: Any, where: str, type_name: str) -> List[Dict[str, Any]]:
        require(isinstance(raw, list), f"{where} 必须是数组")
        require(len(raw) <= 50, f"{where} 条目过多（≤50）")
        allowed = HTTP_ASSERTIONS if type_name == "HTTP" else (
            COMMAND_ASSERTIONS if type_name == "COMMAND" else set())
        if type_name == "MANUAL" and raw:
            raise BundleError(f"{where} MANUAL 用例不支持自动断言")
        out = []
        for index, item in enumerate(raw):
            item_where = f"{where}[{index}]"
            value = mapping(item, item_where)
            check_fields(value, ASSERTION_FIELDS, item_where)
            source = upper(value.get("source"), item_where, "source")
            require(source in allowed, f"{item_where}.source 不被 {type_name} 用例支持: {source}")
            op = upper(value.get("op"), item_where, "op")
            require(op in OPS, f"{item_where}.op 非法: {op}")
            selector = optional_text(value.get("selector"), f"{item_where}.selector", 512)
            if source in ("HEADER", "JSON_PATH", "FILE_EXISTS", "FILE_SHA256"):
                require(selector is not None, f"{item_where} {source} 断言缺少 selector")
            expected = value.get("expected")
            if expected is not None:
                require(isinstance(expected, str), f"{item_where}.expected 必须是字符串")
            if op not in ("EXISTS", "NOT_EXISTS"):
                require(expected is not None, f"{item_where} {source}/{op} 断言缺少 expected")
            assertion = {"source": source, "op": op}
            if selector is not None:
                assertion["selector"] = selector
            if expected is not None:
                assertion["expected"] = expected
            out.append(assertion)
        return out

    def _validate_source(self, raw: Any, where: str) -> Dict[str, Any]:
        if raw is None:
            return {"spec": {"kind": "MANUAL"}}
        value = mapping(raw, where)
        check_fields(value, SOURCE_FIELDS, where)
        asset_key = optional_text(value.get("asset"), f"{where}.asset", 64)
        asset_id = value.get("assetId")
        require(not (asset_key and asset_id is not None),
                f"{where} asset 与 assetId 只能二选一")
        kind = optional_text(value.get("kind"), f"{where}.kind", 16)
        kind = kind.upper() if kind else ("ASSET" if asset_key or asset_id is not None else "MANUAL")
        require(kind in ("MANUAL", "ASSET", "LEGACY"), f"{where}.kind 只能是 MANUAL / ASSET / LEGACY")
        if kind == "ASSET":
            require(asset_key or asset_id is not None, f"{where} ASSET 来源必须提供 asset 或 assetId")
        if asset_key or asset_id is not None:
            require(kind == "ASSET", f"{where} 引用资产时 kind 必须是 ASSET")
        note = optional_text(value.get("note"), f"{where}.note", 512)
        if asset_key is not None:
            require(asset_key in self.assets, f"{where}.asset 引用了不存在的资产: {asset_key}")
        if asset_id is not None:
            require(isinstance(asset_id, int) and asset_id > 0, f"{where}.assetId 必须是正整数")
            asset_id = int(asset_id)
        spec: Dict[str, Any] = {"kind": kind}
        if asset_id is not None:
            spec["assetId"] = asset_id
        if note is not None:
            spec["note"] = note
        return {"spec": spec, "asset_key": asset_key, "asset_id": asset_id}

    def _validate_program_link(self, spec: Dict[str, Any], source: Dict[str, Any], where: str) -> None:
        command = spec.get("command") or {}
        contract = command.get("contractVersion")
        asset_key = source.get("asset_key")
        asset_id = source.get("asset_id")
        if contract == "1":
            require(asset_key is not None or asset_id is not None,
                    f"{where} contractVersion=\"1\" 必须引用 PROGRAM 资产")
            if asset_key is not None:
                asset = self.assets[asset_key]
                require(asset["role"] == "PROGRAM",
                        f"{where} 引用资产 {asset_key} 不是 PROGRAM 程序包")
                entrypoint = asset.get("entrypoint")
                require(entrypoint and entrypoint in command.get("command", ""),
                        f"{where}.command 必须调用程序入口 {entrypoint}（如 bash {entrypoint}）")
        elif asset_key is not None:
            asset = self.assets[asset_key]
            if asset["role"] == "PROGRAM":
                raise BundleError(
                    f"{where} 引用 PROGRAM 资产时必须设置 command.contractVersion=\"1\"")

    def summary(self) -> Dict[str, int]:
        return {
            "assets": len(self.assets),
            "modules": len(self.modules),
            "suites": len(self.suites),
            "cases": len(self.cases),
        }


class ApiClient:
    def __init__(self, base: str, token: Optional[str], insecure: bool, timeout: int):
        self.base = base.rstrip("/")
        if not self.base.endswith("/api"):
            self.base += "/api"
        self.token = token or ""
        self.timeout = timeout
        self.context = ssl._create_unverified_context() if insecure else ssl.create_default_context()

    def _message(self, raw: bytes) -> str:
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            text_value = raw.decode("utf-8", errors="replace").strip()
        else:
            text_value = ""
            if isinstance(data, dict):
                text_value = str(data.get("message") or data.get("error") or data.get("code") or "")
            else:
                text_value = str(data)
        text_value = (text_value or "无响应正文").replace("\r", " ").replace("\n", " ")[:500]
        if self.token:
            text_value = text_value.replace(self.token, "******")
        return text_value

    def request(self, method: str, path: str, body: Any = None, expected: Any = 200,
                query: Optional[Dict[str, Any]] = None, timeout: Optional[int] = None,
                raw: bool = False) -> Any:
        if not path.startswith("/"):
            raise ValueError(f"path 必须以 / 开头: {path}")
        url = self.base + path
        if query:
            clean = {k: v for k, v in query.items() if v is not None}
            if clean:
                url += "?" + urllib.parse.urlencode(clean)
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=UTF-8"
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        request = urllib.request.Request(url, method=method.upper(), headers=headers, data=data)
        try:
            with urllib.request.urlopen(request, context=self.context,
                                        timeout=timeout or self.timeout) as response:
                status, content = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, content = error.code, error.read()
        expected_set = {expected} if isinstance(expected, int) else set(expected)
        if status not in expected_set:
            raise ApiError(method.upper(), path, status, self._message(content))
        if raw:
            return content
        if not content:
            return None
        try:
            return json.loads(content.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ApiError(method.upper(), path, status, f"响应不是 JSON: {exc}") from exc

    def get(self, path: str, query: Optional[Dict[str, Any]] = None) -> Any:
        return self.request("GET", path, query=query)

    def post(self, path: str, body: Any = None, expected: Any = 200) -> Any:
        return self.request("POST", path, body=body, expected=expected)

    def put(self, path: str, body: Any = None) -> Any:
        return self.request("PUT", path, body=body)

    def upload(self, path: str, fields: Dict[str, str], file_path: Path) -> Any:
        boundary = "----devmind-import-" + uuid.uuid4().hex
        chunks: List[bytes] = []
        for key, value in fields.items():
            chunks.append(
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"{key}\"\r\n\r\n"
                f"{value}\r\n".encode("utf-8"))
        filename = file_path.name.replace('"', "_").replace("\r", "_").replace("\n", "_")
        chunks.append(
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; "
            f"filename=\"{filename}\"\r\nContent-Type: application/octet-stream\r\n\r\n"
            .encode("utf-8"))
        with file_path.open("rb") as handle:
            chunks.append(handle.read())
        chunks.append(f"\r\n--{boundary}--\r\n".encode("utf-8"))
        headers = {
            "Accept": "application/json",
            "Content-Type": "multipart/form-data; boundary=" + boundary,
        }
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        request = urllib.request.Request(self.base + path, method="POST", headers=headers,
                                         data=b"".join(chunks))
        try:
            with urllib.request.urlopen(request, context=self.context, timeout=300) as response:
                status, content = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, content = error.code, error.read()
        if status != 200:
            raise ApiError("POST", path, status, self._message(content))
        return json.loads(content.decode("utf-8")) if content else None

    def login(self, username: str, password: str) -> None:
        if not password:
            raise ImportFailure("缺少登录密码：设置 DEVMIND_PASSWORD 或 --password，或直接提供 DEVMIND_TOKEN")
        result = self.post("/auth/login", {"username": username, "password": password})
        token = (result or {}).get("accessToken")
        if not token:
            raise ImportFailure("登录响应缺少 accessToken")
        self.token = token


class Runner:
    def __init__(self, bundle: Bundle, client: ApiClient, review: bool,
                 on_existing: str, project_id: Optional[str], dry_run: bool):
        self.bundle = bundle
        self.client = client
        self.review = review
        self.on_existing = on_existing
        self.project_override = project_id
        self.dry_run = dry_run
        self.actions: List[Dict[str, Any]] = []
        self.warnings: List[str] = []
        self.new_project = False
        self.asset_views: Dict[str, Dict[str, Any]] = {}
        self.review_declared = 0

    def run(self) -> None:
        project = self.ensure_project()
        modules = self.ensure_modules(project["id"])
        assets = self.ensure_assets(project["id"])
        self.review_assets(assets)
        suites = self.ensure_suites(project["id"], modules)
        self.ensure_cases(project["id"], suites, assets)
        if not self.review:
            declared = (sum(1 for a in self.bundle.assets.values() if a["review"] != "DRAFT")
                        + sum(1 for s in self.bundle.suites.values() if s["review"] != "DRAFT")
                        + sum(1 for c in self.bundle.cases if c["review"] != "DRAFT"))
            if declared:
                self.warnings.append(
                    f"导入包声明了 {declared} 个非 DRAFT 评审状态；未指定 --review，未执行评审。")

    def action(self, kind: str, key: str, name: str, action: str,
               entity_id: Any = None, message: Optional[str] = None) -> None:
        item: Dict[str, Any] = {"kind": kind, "key": key, "name": name, "action": action}
        if entity_id is not None:
            item["id"] = entity_id
        if message:
            item["message"] = message
        self.actions.append(item)
        prefix = "[计划] " if self.dry_run else ""
        detail = f" id={entity_id}" if entity_id is not None else ""
        suffix = f" ({message})" if message else ""
        print(f"{prefix}{kind}: {key} / {name} [{action}]{detail}{suffix}")

    def ensure_project(self) -> Dict[str, Any]:
        if self.project_override:
            project = self.client.get("/projects/" + urllib.parse.quote(self.project_override, safe=""))
            if self.bundle.project.get("name") and project.get("name") != self.bundle.project["name"]:
                self.warnings.append(
                    f"--project-id 指定项目名 {project.get('name')} 与 bundle 名称 "
                    f"{self.bundle.project['name']} 不一致，按 --project-id 执行。")
            self.action("project", "project", project.get("name", ""), "reused", project.get("id"))
            return project
        raw = self.bundle.project
        if raw.get("id"):
            project = self.client.get("/projects/" + urllib.parse.quote(raw["id"], safe=""))
            if raw.get("name") and project.get("name") != raw["name"]:
                raise ImportFailure(
                    f"project.id={raw['id']} 对应项目名为 {project.get('name')}，与 bundle 名称 "
                    f"{raw['name']} 不一致")
            self.action("project", "project", project.get("name", ""), "reused", project.get("id"))
            return project
        projects = self.client.get("/projects") or []
        matches = [p for p in projects if p.get("name") == raw["name"]]
        if len(matches) > 1:
            raise ImportFailure(f"存在多个同名项目: {raw['name']}；请改用 project.id")
        if matches:
            project = matches[0]
            self.action("project", "project", project.get("name", ""), "reused", project.get("id"))
            return project
        if not raw.get("createIfMissing", True):
            raise ImportFailure(f"项目不存在且 createIfMissing=false: {raw['name']}")
        if self.dry_run:
            self.new_project = True
            self.action("project", "project", raw["name"], "create", message="dry-run 未创建")
            return {"id": "<new>", "name": raw["name"]}
        body = {k: v for k, v in raw.items() if k not in ("id", "createIfMissing")}
        project = self.client.post("/projects", body)
        self.action("project", "project", project.get("name", ""), "created", project.get("id"))
        return project

    def ensure_modules(self, project_id: str) -> Dict[str, Any]:
        if self.new_project and self.dry_run:
            result = {}
            for module in self.bundle.modules.values():
                result[module["key"]] = "<new>"
                self.action("module", module["key"], module["name"], "create", message="dry-run 未创建")
            return result
        existing = self.client.get(f"/projects/{urllib.parse.quote(project_id, safe='')}/test-modules") or []
        by_name: Dict[str, Dict[str, Any]] = {}
        for module in existing:
            name = module.get("name")
            if name in by_name:
                raise ImportFailure(f"项目内存在同名测试模块: {name}")
            by_name[name] = module
        result = {}
        for module in self.bundle.modules.values():
            found = by_name.get(module["name"])
            if found:
                result[module["key"]] = found["id"]
                self.action("module", module["key"], module["name"], "reused", found["id"])
            elif self.dry_run:
                result[module["key"]] = "<new>"
                self.action("module", module["key"], module["name"], "create", message="dry-run 未创建")
            else:
                body = {k: v for k, v in module.items() if k != "key"}
                created = self.client.post(
                    f"/projects/{urllib.parse.quote(project_id, safe='')}/test-modules", body)
                result[module["key"]] = created["id"]
                self.action("module", module["key"], module["name"], "created", created["id"])
        return result

    def ensure_assets(self, project_id: str) -> Dict[str, Dict[str, Any]]:
        if self.new_project and self.dry_run:
            result = {}
            for asset in self.bundle.assets.values():
                view = {"id": "<new>", "name": asset["name"], "assetRole": asset["role"],
                        "sha256": asset["sha256"], "reviewStatus": "DRAFT",
                        "entrypoint": asset.get("entrypoint"), "projectId": project_id}
                result[asset["key"]] = view
                self.action("asset", asset["key"], asset["name"], "upload",
                            message="dry-run 未上传")
            self.asset_views = result
            return result
        existing = self.client.get(
            f"/projects/{urllib.parse.quote(project_id, safe='')}/test-assets") or []
        by_identity: Dict[Tuple[str, str], List[Dict[str, Any]]] = {}
        for asset in existing:
            identity = (asset.get("name"), asset.get("assetRole") or "DATA")
            by_identity.setdefault(identity, []).append(asset)
        result: Dict[str, Dict[str, Any]] = {}
        for asset in self.bundle.assets.values():
            identity = (asset["name"], asset["role"])
            matches = by_identity.get(identity, [])
            if len(matches) > 1:
                raise ImportFailure(
                    f"项目内存在多个同名同角色资产: {asset['name']} ({asset['role']})")
            if matches:
                found = matches[0]
                remote_sha = (found.get("sha256") or "").lower()
                if remote_sha != asset["sha256"].lower():
                    raise ImportFailure(
                        f"资产 {asset['name']} 内容已变化（本地 sha256={asset['sha256'][:12]}…，"
                        f"服务端={remote_sha[:12]}…）。请把版本号写入 asset.name 后重新导入，"
                        "或人工删除旧资产。")
                result[asset["key"]] = found
                self.action("asset", asset["key"], asset["name"], "reused", found.get("id"),
                            f"sha256={asset['sha256'][:12]}…")
            elif self.dry_run:
                view = {"id": "<new>", "name": asset["name"], "assetRole": asset["role"],
                        "sha256": asset["sha256"], "reviewStatus": "DRAFT",
                        "entrypoint": asset.get("entrypoint"), "projectId": project_id}
                result[asset["key"]] = view
                self.action("asset", asset["key"], asset["name"], "upload",
                            message="dry-run 未上传")
            else:
                fields = {"name": asset["name"], "assetRole": asset["role"]}
                if asset.get("note"):
                    fields["note"] = asset["note"]
                view = self.client.upload(
                    f"/projects/{urllib.parse.quote(project_id, safe='')}/test-assets/upload",
                    fields, asset["path"])
                if view.get("assetRole") != asset["role"]:
                    raise ImportFailure(
                        f"资产 {asset['name']} 上传后角色为 {view.get('assetRole')}，"
                        f"期望 {asset['role']}")
                result[asset["key"]] = view
                self.action("asset", asset["key"], asset["name"], "uploaded", view.get("id"),
                            f"sha256={asset['sha256'][:12]}…")
        self.asset_views = result
        return result

    def review_assets(self, assets: Dict[str, Dict[str, Any]]) -> None:
        for asset in self.bundle.assets.values():
            view = assets[asset["key"]]
            desired = asset["review"]
            if desired == "DRAFT":
                if view.get("reviewStatus") not in (None, "DRAFT"):
                    self.warnings.append(
                        f"资产 {asset['name']} 当前为 {view.get('reviewStatus')}，bundle 声明 DRAFT；"
                        "资产评审状态不回退。")
                continue
            if not self.review:
                continue
            if view.get("reviewStatus") == desired:
                continue
            if self.dry_run:
                self.action("asset-review", asset["key"], asset["name"], "review",
                            view.get("id"), f"→ {desired}（dry-run 未执行）")
                continue
            body = {"reviewStatus": desired}
            if asset.get("reviewNote"):
                body["note"] = asset["reviewNote"]
            updated = self.client.post(f"/test-assets/{view['id']}/review", body)
            assets[asset["key"]] = updated
            self.action("asset-review", asset["key"], asset["name"], "reviewed",
                        view.get("id"), f"→ {desired}")

    def ensure_suites(self, project_id: str, modules: Dict[str, Any]) -> Dict[str, Any]:
        if self.new_project and self.dry_run:
            result = {}
            for suite in self.bundle.suites.values():
                result[suite["key"]] = "<new>"
                self.action("suite", suite["key"], suite["name"], "create", message="dry-run 未创建")
            return result
        existing = self.client.get(
            f"/projects/{urllib.parse.quote(project_id, safe='')}/test-suites") or []
        by_name: Dict[str, Dict[str, Any]] = {}
        for suite in existing:
            name = suite.get("name")
            if name in by_name:
                raise ImportFailure(f"项目内存在同名测试套件: {name}")
            by_name[name] = suite
        result: Dict[str, Any] = {}
        for suite in self.bundle.suites.values():
            module_id = modules[suite["_module_key"]]
            found = by_name.get(suite["name"])
            if found:
                if found.get("moduleId") != module_id:
                    raise ImportFailure(
                        f"套件 {suite['name']} 已存在但归属模块为 {found.get('moduleId')}，"
                        f"bundle 期望 {module_id}；请在界面调整模块或改用新套件名")
                if found.get("kind") != suite["kind"]:
                    self.warnings.append(
                        f"套件 {suite['name']} 当前类型 {found.get('kind')} 与 bundle "
                        f"{suite['kind']} 不同；已有套件类型不可通过导入修改。")
                result[suite["key"]] = found["id"]
                self.action("suite", suite["key"], suite["name"], "reused", found["id"])
            elif self.dry_run:
                result[suite["key"]] = "<new>"
                self.action("suite", suite["key"], suite["name"], "create", message="dry-run 未创建")
            else:
                body = {
                    "name": suite["name"],
                    "kind": suite["kind"],
                    "moduleId": module_id,
                    "owner": suite.get("owner"),
                    "tags": suite.get("tags"),
                }
                created = self.client.post(
                    f"/projects/{urllib.parse.quote(project_id, safe='')}/test-suites", body)
                result[suite["key"]] = created["id"]
                self.action("suite", suite["key"], suite["name"], "created", created["id"])
        for suite in self.bundle.suites.values():
            if not self.review:
                continue
            desired = suite["review"]
            if desired == "DRAFT":
                continue
            suite_id = result[suite["key"]]
            if self.dry_run:
                self.action("suite-review", suite["key"], suite["name"], "review", suite_id,
                            f"→ {desired}（dry-run 未执行）")
                continue
            current = next((s for s in existing if s.get("id") == suite_id), None)
            if current and current.get("reviewStatus") == desired:
                continue
            body = {"reviewStatus": desired}
            if suite.get("reviewNote"):
                body["note"] = suite["reviewNote"]
            self.client.post(f"/test-suites/{suite_id}/review", body)
            self.action("suite-review", suite["key"], suite["name"], "reviewed", suite_id,
                        f"→ {desired}")
        return result

    def ensure_cases(self, project_id: str, suites: Dict[str, Any],
                     assets: Dict[str, Dict[str, Any]]) -> None:
        if self.new_project and self.dry_run:
            for case in self.bundle.cases:
                self.action("case", case["caseKey"], case["title"], "create",
                            message="dry-run 未创建")
            return
        existing = self.client.get("/test-cases", {"projectId": project_id}) or []
        by_key: Dict[str, Dict[str, Any]] = {}
        for case in existing:
            key = case.get("caseKey")
            if not key:
                continue
            if key in by_key:
                raise ImportFailure(f"项目内存在重复 caseKey: {key}")
            by_key[key] = case
        seen_duplicate_warnings = set()
        for case in self.bundle.cases:
            spec = copy.deepcopy(case["_spec"])
            source_view = self.resolve_case_asset(project_id, case, assets)
            self.apply_asset_source(spec, source_view, case)
            suite_id = suites[case["suite"]]
            found = by_key.get(case["caseKey"])
            if found:
                if found.get("suiteId") != suite_id:
                    raise ImportFailure(
                        f"用例 {case['caseKey']} 已存在于套件 {found.get('suiteId')}，"
                        f"bundle 期望套件 {suite_id}；caseKey 在全项目唯一且不允许通过导入迁移套件")
                if self.on_existing == "skip":
                    self.action("case", case["caseKey"], case["title"], "skipped",
                                found.get("id"), "caseKey 已存在")
                    self.review_case(case, found, dry_run=self.dry_run)
                    continue
                if self.dry_run:
                    self.action("case", case["caseKey"], case["title"], "update",
                                found.get("id"), "dry-run 未更新")
                    self.review_case(case, found, dry_run=True)
                    continue
                result = self.client.put(f"/test-cases/{found['id']}", {
                    "changeNote": self.change_note(), "spec": spec})
                updated = result["testCase"]
                self.action("case", case["caseKey"], case["title"], "updated",
                            updated.get("id"), f"v{updated.get('caseVersion')}")
                self.warn_duplicates(result, seen_duplicate_warnings)
                self.review_case(case, updated, dry_run=False)
            else:
                if self.dry_run:
                    self.action("case", case["caseKey"], case["title"], "create",
                                message="dry-run 未创建")
                    continue
                result = self.client.post(f"/test-suites/{suite_id}/test-cases", {
                    "changeNote": self.change_note(), "spec": spec})
                created = result["testCase"]
                self.action("case", case["caseKey"], case["title"], "created", created.get("id"))
                self.warn_duplicates(result, seen_duplicate_warnings)
                self.review_case(case, created, dry_run=False)

    def resolve_case_asset(self, project_id: str, case: Dict[str, Any],
                           assets: Dict[str, Dict[str, Any]]) -> Optional[Dict[str, Any]]:
        if case.get("_asset_key"):
            return assets[case["_asset_key"]]
        asset_id = case.get("_asset_id")
        if asset_id is None:
            return None
        view = self.client.get(f"/test-assets/{asset_id}")
        if view.get("projectId") != project_id:
            raise ImportFailure(
                f"用例 {case['caseKey']} 引用的资产 {asset_id} 不属于项目 {project_id}")
        return view

    def apply_asset_source(self, spec: Dict[str, Any], view: Optional[Dict[str, Any]],
                           case: Dict[str, Any]) -> None:
        source = spec.get("source") or {}
        if view is None:
            return
        asset_id = view.get("id")
        if isinstance(asset_id, str):
            source["assetId"] = asset_id
        else:
            source["assetId"] = asset_id
        source.pop("asset", None)
        spec["source"] = source
        if view.get("reviewStatus") != "APPROVED" and not self.dry_run:
            raise ImportFailure(
                f"用例 {case['caseKey']} 引用的资产 {view.get('name')} 未评审通过"
                "（需要 --review 且 bundle 声明 APPROVED）")
        if view.get("assetRole") == "PROGRAM":
            command = spec.get("command") or {}
            entrypoint = view.get("entrypoint")
            if command.get("contractVersion") != "1":
                raise ImportFailure(
                    f"用例 {case['caseKey']} 引用 PROGRAM 资产但未设置 contractVersion=\"1\"")
            if not entrypoint or entrypoint not in command.get("command", ""):
                raise ImportFailure(
                    f"用例 {case['caseKey']} 的 command 未调用程序入口 {entrypoint}")
        elif command_contract(spec) == "1":
            raise ImportFailure(
                f"用例 {case['caseKey']} contractVersion=\"1\" 但资产不是 PROGRAM 程序包")

    def review_case(self, case: Dict[str, Any], view: Dict[str, Any], dry_run: bool) -> None:
        desired = case["review"]
        if desired == "DRAFT":
            if view.get("reviewStatus") not in (None, "DRAFT"):
                self.warnings.append(
                    f"用例 {case['caseKey']} 当前为 {view.get('reviewStatus')}，bundle 声明 DRAFT；"
                    "未降级评审状态。")
            return
        if not self.review or view.get("reviewStatus") == desired:
            return
        case_id = view.get("id")
        if dry_run or isinstance(case_id, str):
            self.action("case-review", case["caseKey"], case["title"], "review", case_id,
                        f"→ {desired}（dry-run 未执行）")
            return
        body = {"reviewStatus": desired}
        if case.get("reviewNote"):
            body["note"] = case["reviewNote"]
        updated = self.client.post(f"/test-cases/{case_id}/review", body)
        self.action("case-review", case["caseKey"], case["title"], "reviewed", case_id,
                    f"→ {desired}")
        if updated.get("reviewStatus") != desired:
            raise ImportFailure(
                f"用例 {case['caseKey']} 评审后状态为 {updated.get('reviewStatus')}，期望 {desired}")

    def warn_duplicates(self, result: Dict[str, Any], seen: set) -> None:
        duplicates = result.get("duplicates") or []
        for duplicate in duplicates:
            key = duplicate.get("caseKey") or duplicate.get("id")
            if key in seen:
                continue
            seen.add(key)
            self.warnings.append(
                f"疑似重复用例: {key}（id={duplicate.get('id')}，"
                f"suite={duplicate.get('suiteId')}）")

    def change_note(self) -> str:
        note = f"批量导入 {self.bundle.path.name}"
        return note[:512]

    def counts(self) -> Dict[str, int]:
        counts: Dict[str, int] = {}
        for item in self.actions:
            key = f"{item['kind']}.{item['action']}"
            counts[key] = counts.get(key, 0) + 1
        return counts


def command_contract(spec: Dict[str, Any]) -> Optional[str]:
    return (spec.get("command") or {}).get("contractVersion")


def sanitize_url(value: str) -> str:
    parsed = urllib.parse.urlsplit(value)
    if not parsed.scheme or not parsed.hostname:
        return value
    host = parsed.hostname
    if parsed.port:
        host += ":" + str(parsed.port)
    return urllib.parse.urlunsplit((parsed.scheme, host, parsed.path, "", ""))


def default_report_path() -> Path:
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    return Path("tmp") / "test-import" / f"import-{stamp}-{uuid.uuid4().hex[:6]}.json"


def write_report(path: Path, report: Dict[str, Any]) -> None:
    path = path.resolve()
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(path.suffix + ".tmp")
    temp.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(temp, path)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Dev-Mind CAP-104 测试用例批量导入（formatVersion=1）")
    parser.add_argument("bundle", help="导入包 JSON 路径")
    parser.add_argument("--base", default=os.environ.get("DEVMIND_BASE", "http://127.0.0.1:8080"),
                        help="Dev-Mind 地址；可带或不带 /api（默认 %(default)s）")
    parser.add_argument("--username", default=os.environ.get("DEVMIND_USERNAME", "admin"),
                        help="登录用户名（默认 %(default)s）")
    parser.add_argument("--password", default=os.environ.get("DEVMIND_PASSWORD"),
                        help="登录密码；建议用 DEVMIND_PASSWORD")
    parser.add_argument("--token", default=os.environ.get("DEVMIND_TOKEN"),
                        help="已有 Bearer token；设置后跳过登录")
    parser.add_argument("--insecure", action="store_true", help="跳过 HTTPS 证书校验（仅自签名环境）")
    parser.add_argument("--review", action="store_true",
                        help="按 bundle 声明执行 APPROVED / REJECTED / DEPRECATED 评审")
    parser.add_argument("--on-existing", choices=["skip", "update"], default="skip",
                        help="caseKey 已存在时跳过或更新（默认 skip）")
    parser.add_argument("--project-id", help="覆盖 bundle.project，导入到指定项目 id")
    parser.add_argument("--dry-run", action="store_true", help="读取服务端状态并打印计划，不写入")
    parser.add_argument("--validate-only", action="store_true", help="只做离线规范校验，不连服务端")
    parser.add_argument("--report", help="报告路径（默认 tmp/test-import/import-<时间>.json）")
    parser.add_argument("--timeout", type=int, default=60, help="HTTP 超时秒数（默认 %(default)s）")
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    if args.validate_only and args.dry_run:
        print("--validate-only 与 --dry-run 不能同时使用", file=sys.stderr)
        return 2
    base_url = None if args.validate_only else sanitize_url(args.base)
    report: Dict[str, Any] = {
        "formatVersion": FORMAT_VERSION,
        "startedAt": utc_now(),
        "bundle": str(Path(args.bundle).resolve()),
        "baseUrl": base_url,
        "dryRun": bool(args.dry_run),
        "review": bool(args.review),
        "onExisting": args.on_existing,
        "status": "running",
        "actions": [],
        "warnings": [],
    }
    report_path = Path(args.report) if args.report else default_report_path()
    try:
        bundle = Bundle(Path(args.bundle))
        report["bundleSummary"] = bundle.summary()
        if args.validate_only:
            report["status"] = "validated"
            report["finishedAt"] = utc_now()
            write_report(report_path, report)
            print(f"规范校验通过: {bundle.summary()}")
            print(f"报告: {report_path.resolve()}")
            return 0
        client = ApiClient(args.base, None, args.insecure, args.timeout)
        if args.token:
            client.token = args.token
        else:
            client.login(args.username, args.password)
        runner = Runner(bundle, client, args.review, args.on_existing,
                        args.project_id, args.dry_run)
        try:
            runner.run()
        finally:
            report["actions"] = runner.actions
            report["warnings"] = runner.warnings
            report["counts"] = runner.counts()
        report["status"] = "planned" if args.dry_run else "ok"
        report["finishedAt"] = utc_now()
        write_report(report_path, report)
        summary = report["counts"]
        print("汇总: " + ", ".join(f"{k}={v}" for k, v in sorted(summary.items())) if summary
              else "汇总: 无变更")
        for warning in runner.warnings:
            print("警告: " + warning)
        print(f"报告: {report_path.resolve()}")
        return 0
    except BundleError as exc:
        report["status"] = "invalid"
        report["error"] = str(exc)
        report["finishedAt"] = utc_now()
        write_report(report_path, report)
        print(f"导入包错误: {exc}", file=sys.stderr)
        print(f"报告: {report_path.resolve()}", file=sys.stderr)
        return 2
    except (ImportFailure, ApiError, OSError) as exc:
        report["status"] = "failed"
        report["error"] = str(exc)
        report["finishedAt"] = utc_now()
        write_report(report_path, report)
        print(f"导入失败: {exc}", file=sys.stderr)
        print(f"报告: {report_path.resolve()}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        report["status"] = "interrupted"
        report["finishedAt"] = utc_now()
        write_report(report_path, report)
        print("已中断", file=sys.stderr)
        return 130


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8")
    sys.exit(main())
