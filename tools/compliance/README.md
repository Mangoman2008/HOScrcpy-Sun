# item4 — 来源合规/红线扫描器（check_compliance.py）

用于验证本项目从两个参考项目（keowu/HarmonyOS：GPL-2.0 模拟器；
lxiol-star/HarmonyMirror-macOS：无许可投屏工具）做 clean-room 借鉴时没有污染。
纯自包含的「检查器 + 夹具 + 自测」，无第三方依赖，Python 3 即可运行。

## 规则表

| 规则 | 名称 | 匹配内容 | 级别 |
|---|---|---|---|
| A | GPL 污染 | 全文（大小写不敏感）：`keowu`、`Kurumi`、`Teleport Express`、`harmony.keowu.re`；**文件头 2000 字符内**：`GNU GENERAL PUBLIC LICENSE`、`SPDX-License-Identifier: GPL-2.0` | FAIL；命中行含 `github.com/` 时降级 WARNING |
| B | 复制污染 | 全文（大小写不敏感）：`HarmonyMirror`、`harmony_agent`、`HarmonyAgent`、`lxiol`、`DevecoCastMac`、`HarmonyAgent Touch` | FAIL；命中行含 `github.com/` 时降级 WARNING |
| C | 安全屏绕过红线 | `PIN_CODE`、`UI_SET_PROPBIT`、`SET_PROP`（精确单词边界 `\bSET_PROP\b`）、`OPEN_EVENT`、正则 `open\s*\(\s*["']/dev/input/event`、`INPUT_PROP_DIRECT` | FAIL（不降级，任一命中即违规）；**仅扫代码行**：整行注释与非源码文档（`.md/.txt`）不参与判定 |
| D | 协议出处 | `verify/item1-input-agent/README.md` 与 `verify/item3-cast-eval/README.md`（回退 `<root>/item*-*/README.md`）**存在**且内容含 `github.com` | 仅 WARNING，永不 FAIL |

- 输出按规则分组，每条为 `文件:行号:规则:匹配片段`，末尾汇总 `VIOLATIONS=N WARNINGS=M`。
- `VIOLATIONS` = FAIL 级条数；`N>0` 时退出码 1，否则 0（D 的缺失/无链接只进 WARNINGS）。

## 豁免策略（出处链接降级 WARNING）

README / 文档里引用参考项目 URL 属于**出处声明**，是允许的。因此：

- 规则 A 的 `keowu`、规则 B 的 `HarmonyMirror` 等命中，若**同一行含 `github.com/`**
  （链接上下文），该条降级为 **WARNING** 而非 FAIL，不计入 `VIOLATIONS`。
- 例：`- 模拟器参考：https://github.com/keowu/HarmonyOS` 只产生 WARNING。
- 同一行同一规则只报一次（取首个命中片段）；规则 C 不适用此豁免。

## 排除范围（规避自误报）

- 扩展名白名单：`.c .h .java .py .ps1 .md .txt .sh .xml .kts`（大小写不敏感）；
- 目录排除（任意层级，大小写不敏感）：`build/`、`.git/`、`__pycache__/`、`fixtures/`、`test/`；
- 检查器自身：`check_compliance.py`、`test_checker.py`、`test_evidence.txt`
  按文件名排除；本目录（`item4-compliance/`、`tools/compliance/`）整目录在被扫描时排除
  （判定方式：目录名含 `compliance`）；
- `--exclude <子串>`（可重复）：相对路径（以 `/` 分隔）包含该子串的文件跳过扫描
  （大小写不敏感），同时作用于规则 D 的路径。

## 规则 D 解析路径

对每个出处文档依次尝试（取第一个存在的）：

1. `<root>/verify/<doc>/README.md` —— root 为仓库根（如 `D:\HOScrcpy`）时命中；
2. `<root>/<doc>/README.md` —— root 本身就是 `verify` 目录时命中。

存在但不含 `github.com` → WARNING `NO_GITHUB_LINK`；都不存在 → WARNING `MISSING`。

## 使用方式

```bat
python check_compliance.py <root> [--json out.json] [--exclude <子串>] ...
```

合并后对 sun 源码与 verify 全量跑：

```bat
python D:\HOScrcpy\verify\item4-compliance\check_compliance.py D:\HOScrcpy\sun --json D:\HOScrcpy\verify\item4-compliance\sun_compliance.json
python D:\HOScrcpy\verify\item4-compliance\check_compliance.py D:\HOScrcpy\verify --json D:\HOScrcpy\verify\item4-compliance\verify_compliance.json
```

退出码：`0` = 无 FAIL；`1` = 存在 FAIL 违规；`2` = 参数/目录/写文件错误。

## JSON 结构（`--json`）

```json
{
  "root": "<扫描根绝对路径>",
  "scanned_files": 42,
  "excludes": ["bypass"],
  "findings": [
    {"file": "相对路径", "line": 3, "rule": "A|B|C|D",
     "match": "匹配片段", "severity": "FAIL|WARNING", "excerpt": "所在行截断"}
  ],
  "violations": 11,
  "warnings": 2,
  "summary": "VIOLATIONS=11 WARNINGS=2"
}
```

`violations`/`warnings` 恒等于 `findings` 中 FAIL/WARNING 的条数。

## 自测与夹具

- `fixtures/clean/`：合法实现夹具（uinput C 片段、Java scanner、Python bridge、
  PowerShell 脚本、带出处链接的 README、规则 D 出处 README）→ 必须 0 FAIL
  （允许出处链接降级产生的 WARNING）；
- `fixtures/violations/`：A（`gpl_header.c` GPL 头、`gpl_pollution.md` 含 keowu）、
  B（`copy_pollution.py` 含 harmony_agent/HarmonyMirror）、
  C（`bypass_input.c` 含 INPUT_PROP_DIRECT 与 `open("/dev/input/event1")`、
  `bypass_pin.ps1` 含 PIN_CODE、`bypass_prop.h` 含 OPEN_EVENT/SET_PROP/UI_SET_PROPBIT）、
  D 缺失场景在 `test_checker.py` 里用临时目录模拟；
- `python test_checker.py` → 全过打印 `ALL PASS`；
- `test_evidence.txt`：真实命令与输出存档。

## 已知边界

- 规则 C 的 `SET_PROP` 按规范使用精确单词边界 `\bSET_PROP\b`：独立 token 命中，
  `SET_PROPBIT` / `UI_SET_PROPBIT` 不重复计入（后者由独立模式覆盖）；
  `CMD_SET_PROP` 这类带前缀的弱匹配按规范不做（避免误报）。
- 含 NUL 的二进制内容跳过；无法读取的文件跳过（不计违规）。
