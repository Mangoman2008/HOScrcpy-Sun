#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""check_compliance.py — 来源合规/红线扫描器（verify/item4-compliance）。

规则 A：GPL 污染（keowu 参考项目痕迹 / GPL 许可头）
规则 B：复制污染（HarmonyMirror 系参考项目痕迹）
规则 C：安全屏绕过红线（PIN/属性/输入设备直通等敏感常量与调用）
规则 D：协议出处（item1/item3 出处 README 软检查，仅 WARNING）

用法：
    python check_compliance.py <root> [--json out.json] [--exclude SUBSTR ...]

退出码：VIOLATIONS>0 返回 1，否则 0；参数/目录错误返回 2。
规则与豁免策略详见同目录 README.md。
"""

import argparse
import json
import os
import re
import sys

CHECKER_DIR = os.path.dirname(os.path.abspath(__file__))
CHECKER_DIR_NAME = os.path.basename(CHECKER_DIR).lower()

# 扫描的文本源文件扩展名（小写比较）
TEXT_EXTS = {".c", ".h", ".java", ".py", ".ps1", ".md", ".txt", ".sh", ".xml", ".kts"}
# 目录排除（任意层级，大小写不敏感）+ 检查器自身目录名
EXCLUDE_DIRS = {"build", ".git", "__pycache__", "fixtures", "test"}
# 检查器自身文件（按文件名排除，任意层级）
EXCLUDE_FILES = {"check_compliance.py", "test_checker.py", "test_evidence.txt"}

# 规则 A：内容子串（大小写不敏感）
RULE_A_SUBSTR = ("keowu", "kurumi", "teleport express", "harmony.keowu.re")
# 规则 A：文件头 2000 字符内的许可声明（大小写不敏感）
RULE_A_HEADER = ("gnu general public license", "spdx-license-identifier: gpl-2.0")
# 规则 B：内容子串（大小写不敏感）
RULE_B_SUBSTR = ("harmonymirror", "harmony_agent", "harmonyagent", "lxiol",
                 "devecocastmac", "harmonyagent touch")
# 规则 C：安全屏绕过红线（代码 token，区分大小写；SET_PROP 用精确单词边界）
RULE_C = (
    ("PIN_CODE", re.compile(r"PIN_CODE")),
    ("UI_SET_PROPBIT", re.compile(r"UI_SET_PROPBIT")),
    ("SET_PROP", re.compile(r"\bSET_PROP\b")),
    ("OPEN_EVENT", re.compile(r"OPEN_EVENT")),
    ("OPEN_DEV_INPUT_EVENT", re.compile(r"open\s*\(\s*[\"']/dev/input/event")),
    ("INPUT_PROP_DIRECT", re.compile(r"INPUT_PROP_DIRECT")),
)

RULES = (("A", "GPL 污染"), ("B", "复制污染"),
         ("C", "安全屏绕过红线"), ("D", "协议出处"))
RULE_D_DOCS = ("item1-input-agent", "item3-cast-eval")
LINK_MARK = "github.com/"


def _severity(rule, line_text):
    """出处链接上下文豁免：同一行含 github.com/ 的规则 A/B 命中降级为 WARNING。"""
    if rule in ("A", "B") and LINK_MARK in line_text.lower():
        return "WARNING"
    return "FAIL"


def _finding(rel, line, rule, match, severity, excerpt):
    return {"file": rel, "line": line, "rule": rule, "match": match,
            "severity": severity, "excerpt": excerpt}


def _is_comment_line(line):
    """粗略判断整行是否注释：规则 C 只在代码行生效，注释/文档里说明红线不算违规。"""
    s = line.strip()
    return s.startswith(("//", "/*", "*", "#", "<!--", ";", "--"))


def scan_text(content, rel):
    """扫描一段文本，返回 findings 列表（同一行同一规则只报一次）。"""
    findings = []
    seen = set()
    ext = os.path.splitext(rel)[1].lower()

    def add(line_no, rule, match, line_text):
        key = (line_no, rule)
        if key in seen:
            return
        seen.add(key)
        findings.append(_finding(rel, line_no, rule, match,
                                 _severity(rule, line_text),
                                 line_text.strip()[:160]))

    for idx, line in enumerate(content.splitlines(), start=1):
        low = line.lower()
        for pat in RULE_A_SUBSTR:
            pos = low.find(pat)
            if pos >= 0:
                add(idx, "A", line[pos:pos + len(pat)], line)
                break
        for pat in RULE_B_SUBSTR:
            pos = low.find(pat)
            if pos >= 0:
                add(idx, "B", line[pos:pos + len(pat)], line)
                break
        # 规则 C 只扫代码：.md/.txt 是文档（其中说明红线是允许的），注释行同样跳过
        if ext in (".md", ".txt") or _is_comment_line(line):
            continue
        for _name, rx in RULE_C:
            m = rx.search(line)
            if m:
                add(idx, "C", m.group(0), line)
                break

    # 规则 A：文件头 2000 字符内的许可声明
    head = content[:2000]
    head_low = head.lower()
    head_lines = head.splitlines()
    for pat in RULE_A_HEADER:
        pos = head_low.find(pat)
        if pos >= 0:
            line_no = head.count("\n", 0, pos) + 1
            line_text = head_lines[line_no - 1] if line_no <= len(head_lines) else ""
            add(line_no, "A", head[pos:pos + len(pat)], line_text)
    return findings


def scan_file(full_path, rel):
    try:
        with open(full_path, "r", encoding="utf-8", errors="replace") as fh:
            content = fh.read()
    except OSError:
        return []
    if "\x00" in content:  # 二进制内容跳过
        return []
    return scan_text(content, rel)


def rule_d_findings(root, excludes):
    """规则 D 软检查：出处 README 存在性 + github.com 链接，只产生 WARNING。"""
    findings = []
    for doc in RULE_D_DOCS:
        cands = [os.path.join(root, "verify", doc, "README.md"),
                 os.path.join(root, doc, "README.md")]
        rel = os.path.relpath(cands[0], root).replace(os.sep, "/")
        if any(s.lower() in rel.lower() for s in excludes):
            continue
        existing = next((c for c in cands if os.path.isfile(c)), None)
        if existing is None:
            findings.append(_finding(rel, 0, "D", "MISSING", "WARNING",
                                     "出处 README 缺失（软检查，仅 WARNING）"))
            continue
        try:
            with open(existing, "r", encoding="utf-8", errors="replace") as fh:
                text = fh.read()
        except OSError:
            text = ""
        if "github.com" not in text.lower():
            rel2 = os.path.relpath(existing, root).replace(os.sep, "/")
            findings.append(_finding(rel2, 0, "D", "NO_GITHUB_LINK", "WARNING",
                                     "出处 README 缺少 github.com 出处链接"
                                     "（软检查，仅 WARNING）"))
    return findings


def collect_files(root):
    """收集待扫描文件：按扩展名 + 目录/文件名排除规则。"""
    files = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(
            d for d in dirnames
            if d.lower() not in EXCLUDE_DIRS
            and "compliance" not in d.lower())   # 检查器自身目录（含 verify 下的证据副本）整体跳过
        for name in sorted(filenames):
            if name.lower() in EXCLUDE_FILES:
                continue
            full = os.path.join(dirpath, name)
            # 检查器自身根目录下的 README.md（规则表本身含违禁词，必须排除）
            if (name == "README.md" and os.path.normcase(
                    os.path.dirname(os.path.abspath(full)))
                    == os.path.normcase(CHECKER_DIR)):
                continue
            if os.path.splitext(name)[1].lower() not in TEXT_EXTS:
                continue
            files.append(full)
    return files


def run_scan(root, excludes):
    root = os.path.abspath(root)
    files = collect_files(root)
    findings = []
    scanned = 0
    for full in files:
        rel = os.path.relpath(full, root).replace(os.sep, "/")
        if any(s.lower() in rel.lower() for s in excludes):
            continue
        scanned += 1
        findings.extend(scan_file(full, rel))
    findings.extend(rule_d_findings(root, excludes))

    order = {rule: i for i, (rule, _title) in enumerate(RULES)}
    findings.sort(key=lambda f: (order[f["rule"]], f["file"], f["line"]))
    violations = sum(1 for f in findings if f["severity"] == "FAIL")
    warnings = sum(1 for f in findings if f["severity"] == "WARNING")
    return {"root": root, "scanned_files": scanned, "excludes": list(excludes),
            "findings": findings, "violations": violations, "warnings": warnings,
            "summary": "VIOLATIONS=%d WARNINGS=%d" % (violations, warnings)}


def print_report(result):
    print("compliance-scan root=%s files=%d"
          % (result["root"], result["scanned_files"]))
    for rule, title in RULES:
        group = [f for f in result["findings"] if f["rule"] == rule]
        n_fail = sum(1 for f in group if f["severity"] == "FAIL")
        n_warn = len(group) - n_fail
        print("== Rule %s: %s (FAIL=%d WARNING=%d) =="
              % (rule, title, n_fail, n_warn))
        for f in group:
            print("%s:%d:%s:%s" % (f["file"], f["line"], f["rule"], f["match"]))
    print(result["summary"])


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="来源合规/红线扫描器 (verify/item4-compliance)")
    ap.add_argument("root", help="要扫描的根目录")
    ap.add_argument("--json", metavar="OUT", help="把完整结果写入 JSON 文件")
    ap.add_argument("--exclude", action="append", default=[], metavar="SUBSTR",
                    help="排除相对路径包含该子串的文件（可重复，大小写不敏感）")
    args = ap.parse_args(argv)

    if not os.path.isdir(args.root):
        print("error: 不是有效目录: %s" % args.root, file=sys.stderr)
        return 2

    result = run_scan(args.root, args.exclude)

    if args.json:
        try:
            with open(args.json, "w", encoding="utf-8") as fh:
                json.dump(result, fh, ensure_ascii=False, indent=2)
        except OSError as exc:
            print("error: 无法写入 JSON: %s" % exc, file=sys.stderr)
            return 2
        print("json written: %s" % args.json, file=sys.stderr)

    print_report(result)
    return 1 if result["violations"] > 0 else 0


if __name__ == "__main__":
    sys.exit(main())
