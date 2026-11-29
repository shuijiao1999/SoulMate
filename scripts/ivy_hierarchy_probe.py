#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
青藤之恋（`com.wepie.ivy`）UI hierarchy「结构脱敏探针」。

── 这个工具是干什么的 ──
未来某一轮需要看清青藤某个页面的**骨架**（哪个 recycler 在哪儿、卡片几层、输入框在屏幕哪个位置），
但真实的 `uiautomator dump` 里全是别人的昵称、自我介绍、聊天正文、手机号。
把这个 XML 直接丢给模型/贴进文档 = 把陌生女生的隐私搬进上下文。

所以这里只做一件事：**吃掉一帧 XML，吐出只含骨架的记录**。

── 输出里有什么（白名单，就这些，多一个都不给）──
  · `rid`    —— 青藤包的 resource-id，且必须满足严格语法 `^[a-z][a-z0-9]*(?:_[a-z0-9]+)*$`（≤40 字符）
  · `class`  —— 同样语法约束后的**短类名**（`android.widget.TextView` → `TextView`）
  · `path` / `depth` —— 树层级（`path` 是「保留下来的节点」的兄弟序号路径，如 `3.0.2`）
  · `bounds` / `center` / `size` / `norm` —— 位置与尺寸（像素；给了 `--screen` 才有归一化坐标）
  · `text_nonempty` / `desc_nonempty` —— **只给布尔**：该节点的 text / content-desc 是否非空

**没有**：任何文本内容、任何 content-desc 内容、长度、任何白名单外的属性
（`clickable` / `scrollable` / `hint` / `password` / `checked` …一律不输出）、
任何非青藤包的元素（整枝跳过，连它有多少子孙都不看）。

**也不给「输入有多少字节」**：`input_bytes` 这种总量数字会间接暴露正文的总体长度，
比单个字段的布尔更容易被拿来做旁路推断，所以统计里没有它。

── 哪些节点算「青藤的」（只认显式声明，不做继承）──
  · 标签必须正好是 `<node>`
  · `package` 必须**显式存在**且 `== com.wepie.ivy`
  · 缺 `package` / 包名是别的 / 标签是别的 → **整枝跳过**，子孙也不再展开

  不继承父节点包名是刻意的：「没声明包名的子树」恰恰是最不确定来源的部分，
  宁可少几个节点也不猜。

── 硬约束（工具自身的行为边界）──
  · 只用 Python 标准库；**不调 adb、不启动 app、不读写任何文件、不联网**（无 socket / urllib / subprocess）
  · 输入只从 **stdin** 或**内存**（`probe(bytes)`）来，不接文件路径参数
  · 输出只写 stdout，**不落地任何原始 XML 或中间文件**
  · 全局上限：输入字节数 / 节点深度 / 节点数，超了直接拒绝（不给半截结果）
  · 拒绝 `<!DOCTYPE` / `<!ENTITY`（先于解析，避免 XXE 与实体膨胀）
  · 任何异常只输出**固定错误码**，绝不回显输入内容

── 怎么用 ──
    # 用户手动打开青藤、停在他想看的页面后，自己 dump 一帧喂进来（**本工具不碰手机**）
    adb exec-out uiautomator dump /dev/tty | python scripts/ivy_hierarchy_probe.py --pretty

    # 有屏幕尺寸时附带归一化坐标（0~1），方便隔着分辨率比较位置
    ... | python scripts/ivy_hierarchy_probe.py --screen 1080x2340

    # 只查询限制，不读 stdin
    python scripts/ivy_hierarchy_probe.py --show-limits

    # 作为库用（内存传入，测试就是这么跑的）
    from ivy_hierarchy_probe import probe
    result = probe(xml_bytes, max_depth=20)

退出码：0 = 成功；1 = 被拒绝（stdout 里是 `{"ok": false, "code": "E_..."}`）。

── 错误码（固定，不含任何输入片段）──
    E_EMPTY           输入为空/全空白
    E_TOO_LARGE       超过 --max-bytes
    E_ENCODING        不是合法 UTF-8
    E_DOCTYPE         出现 DOCTYPE 或 ENTITY 声明
    E_XML             XML 解析失败（含**被截断**的帧）
    E_NOT_HIERARCHY   根标签不是 <hierarchy>
    E_DEPTH           嵌套超过 --max-depth
    E_NODES           节点数超过 --max-nodes
    E_ARGS            参数非法（非工具输入问题）
    E_INTERNAL        未预期异常（兜底，永不带细节）

── 对应源码 ──
读 `resource-id` 的取值方式沿用 `ivy/IvyConversationList.kt` 的 `ridOf`：
`substringAfterLast('/')`。

包名判定**比 Kotlin 那边更严**：`IvyConversationList.kt` / `IvyBot.kt` / `IvyLikes.kt`
在真机上会放行「`package` 为空」的子节点（部分 ROM 的子节点不带这个属性，一律滤掉会让
整棵树变空）。本工具是**对着磁盘上的 XML 离线跑**的，不需要迁就那种实时抓取的容错，
所以这里只认显式 `package == com.wepie.ivy`，缺包名的整枝跳过 —— 少几个节点，
换「绝不把来源不明的子树当青藤内容读进来」。要注意：真机 dump 里若确实存在无包名节点，
这里的输出会比 App 内实时解析的结果**少**一些节点，这是预期行为，不是 bug。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from typing import Any, Dict, List, Optional, Sequence, Tuple

# ---------- 常量 ----------

TOOL = "ivy-hierarchy-probe"
VERSION = "2"

#: 目标包名。与 `IvyBot.PKG` / `IvyConversationList.PKG` 一致。
PKG = "com.wepie.ivy"

#: 三道上限的默认值。真实 dump 一般 < 1MB / < 25 层 / < 800 节点，留了很宽的余量。
DEFAULT_MAX_BYTES = 4 * 1024 * 1024
DEFAULT_MAX_DEPTH = 60
DEFAULT_MAX_NODES = 20000

#: resource-id 白名单语法：小写字母开头，只允许小写/数字/下划线，
#: **不许连续下划线、不许下划线结尾**（Android 资源名本身就不允许），总长 ≤ 40。
RID_RE = re.compile(r"\A[a-z][a-z0-9]*(?:_[a-z0-9]+)*\Z")
RID_MAX_LEN = 40

#: class 全名语法：最多 8 段点分标识符，总长 ≤ 120。
CLASS_FULL_RE = re.compile(r"\A[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*){0,7}\Z")

#: 短类名语法（输出用的就是它）。
CLASS_SIMPLE_RE = re.compile(r"\A[A-Za-z][A-Za-z0-9_]{0,39}\Z")

#: bounds 语法：`[x1,y1][x2,y2]`，每段最多 6 位数字。
BOUNDS_RE = re.compile(r"\A\[(-?\d{1,6}),(-?\d{1,6})\]\[(-?\d{1,6}),(-?\d{1,6})\]\Z")

#: `resource-id` 里允许出现的前缀（冒号前的包名部分）。
_RID_PREFIX_OK = frozenset({"", "id", ":id", PKG, PKG + ":id"})


class ProbeError(Exception):
    """内部异常：**只带固定错误码**，不带任何输入片段。"""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


# ---------- 单个属性的清洗（每一步失败都只加计数，绝不回显原值）----------

def _clean_rid(raw: Optional[str], stats: Dict[str, int]) -> Optional[str]:
    """resource-id → 短名。不合语法 / 带别的包前缀 → None。"""
    if not raw:
        return None
    s = raw.strip()
    if not s:
        return None
    if "/" in s:
        prefix, _, name = s.rpartition("/")
        if prefix.strip() not in _RID_PREFIX_OK:
            stats["rid_rejected"] += 1
            return None
        s = name.strip()
    if RID_RE.match(s) and len(s) <= RID_MAX_LEN:
        return s
    stats["rid_rejected"] += 1
    return None


def _clean_class(raw: Optional[str], stats: Dict[str, int]) -> Optional[str]:
    """class → 短类名。只保留最后一段（`android.widget.TextView` → `TextView`）。"""
    if not raw:
        return None
    s = raw.strip()
    if len(s) > 120 or not CLASS_FULL_RE.match(s):
        stats["class_rejected"] += 1
        return None
    simple = s.rsplit(".", 1)[-1]
    if not CLASS_SIMPLE_RE.match(simple):
        stats["class_rejected"] += 1
        return None
    return simple


def _parse_bounds(raw: Optional[str], stats: Dict[str, int]) -> Optional[List[int]]:
    """`[x1,y1][x2,y2]` → [x1,y1,x2,y2]。反了就当没有（不猜）。"""
    if not raw:
        return None
    m = BOUNDS_RE.match(raw.strip())
    if not m:
        stats["bounds_rejected"] += 1
        return None
    x1, y1, x2, y2 = (int(g) for g in m.groups())
    if x2 < x1 or y2 < y1:
        stats["bounds_rejected"] += 1
        return None
    return [x1, y1, x2, y2]


def _nonempty(raw: Optional[str]) -> bool:
    """只回布尔，不回值、不回长度。"""
    return bool(raw and raw.strip())


def _new_stats() -> Dict[str, int]:
    return {
        "nodes_seen": 0,        # 见过的元素数（被整枝跳过的子树不再展开）
        "nodes_kept": 0,        # 真正输出进 tree 的节点数
        "nodes_skipped": 0,     # 缺包名 / 包名不是青藤 / 标签不是 <node> 而整枝跳过的节点数
        "depth_max": 0,         # 实际出现的最深层级（0 = 根的直接子节点）
        "rid_rejected": 0,      # resource-id 不合白名单语法 / 带别包前缀
        "class_rejected": 0,    # class 不合白名单语法
        "bounds_rejected": 0,   # bounds 缺失格式或反向
    }


# ---------- 树遍历 ----------

def _kept_children(el: ET.Element, stats: Dict[str, int]) -> List[ET.Element]:
    """
    取「保留下来的」子节点。

    包名判定（**隐私的第一道闸，只认显式声明**）：
      · 标签必须正好是 `<node>`
      · `package` 必须**显式存在**且等于 `com.wepie.ivy`
      · 缺 `package` / 包名是别的 / 标签是别的 → **整枝跳过**，不做任何继承、
        也不看它的子孙（子孙里就算有「像青藤」的节点也不展开）

    ★ 为什么不再继承父节点的包名：继承会把「没声明包名的子树」当成青藤的内容读进来，
      而那些恰恰是最不确定来源的部分。宁可少几个节点，也不猜。
    """
    kept: List[ET.Element] = []
    for child in el:
        if not isinstance(child.tag, str) or child.tag != "node":
            # 注释 / 处理指令 / 任何非 <node> 标签：整枝跳过
            if isinstance(child.tag, str):
                stats["nodes_seen"] += 1
                stats["nodes_skipped"] += 1
            continue
        stats["nodes_seen"] += 1
        raw = child.get("package")
        if not isinstance(raw, str) or raw.strip() != PKG:
            stats["nodes_skipped"] += 1
            continue
        kept.append(child)
    return kept


def _push_children(stack: List[Tuple[ET.Element, int, str]],
                   kids: List[ET.Element],
                   parent_path: str, depth: int) -> None:
    """
    把一个节点的保留子节点**倒序**压栈。

    栈是 LIFO，倒着压才能按文档顺序弹出来；`path` 用「保留下来的兄弟序号」拼，
    这样即使中间跳过了缺包名/别包的兄弟（以及它们整棵子树），路径依然稳定可复现。
    """
    for idx in range(len(kids) - 1, -1, -1):
        path = f"{parent_path}.{idx}" if parent_path else str(idx)
        stack.append((kids[idx], depth, path))


def _record(el: ET.Element, depth: int, path: str, stats: Dict[str, int],
            screen: Optional[Tuple[int, int]]) -> Dict[str, Any]:
    rid = _clean_rid(el.get("resource-id"), stats)
    cls = _clean_class(el.get("class"), stats)
    bounds = _parse_bounds(el.get("bounds"), stats)

    center: Optional[List[int]] = None
    size: Optional[List[int]] = None
    norm: Optional[List[float]] = None
    if bounds is not None:
        x1, y1, x2, y2 = bounds
        center = [(x1 + x2) // 2, (y1 + y2) // 2]
        size = [x2 - x1, y2 - y1]
        if screen is not None:
            w, h = screen
            norm = [round(center[0] / w, 3), round(center[1] / h, 3)]

    rec: Dict[str, Any] = {
        "path": path,
        "depth": depth,
        "rid": rid,
        "class": cls,
        "bounds": bounds,
        "center": center,
        "size": size,
    }
    if norm is not None:
        rec["norm"] = norm
    # ★ 布尔，不是文本本身。这两个字段是整个工具存在的理由。
    rec["text_nonempty"] = _nonempty(el.get("text"))
    rec["desc_nonempty"] = _nonempty(el.get("content-desc"))
    return rec


# ---------- 主流程 ----------

def _to_bytes(source: Any) -> bytes:
    if isinstance(source, bytes):
        return source
    if isinstance(source, (bytearray, memoryview)):
        return bytes(source)
    if isinstance(source, str):
        return source.encode("utf-8")
    raise ProbeError("E_ARGS")


def _probe(source: Any, max_bytes: int, max_depth: int, max_nodes: int,
           screen: Optional[Tuple[int, int]]) -> Dict[str, Any]:
    if max_bytes < 1 or max_depth < 0 or max_nodes < 1:
        raise ProbeError("E_ARGS")
    if screen is not None and (len(screen) != 2 or screen[0] <= 0 or screen[1] <= 0):
        raise ProbeError("E_ARGS")

    raw = _to_bytes(source)

    # ① 输入大小（先于任何解码/解析）
    if len(raw) > max_bytes:
        raise ProbeError("E_TOO_LARGE")
    if not raw.strip():
        raise ProbeError("E_EMPTY")

    # ② 编码（只要 UTF-8；不做「尽力猜测」，猜错就变成解出来的乱码）
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        raise ProbeError("E_ENCODING")
    if text.startswith("\ufeff"):
        text = text[1:]

    # ③ DOCTYPE / ENTITY —— 在交给解析器之前拦掉，避免 XXE 与实体膨胀
    lowered = text.lower()
    if "<!doctype" in lowered or "<!entity" in lowered:
        raise ProbeError("E_DOCTYPE")
    if not text.strip():
        raise ProbeError("E_EMPTY")

    # ④ 解析（用迭代遍历，不递归 —— 深树不会把栈打爆）
    try:
        root = ET.fromstring(text)
    except ET.ParseError:
        raise ProbeError("E_XML")
    except (ValueError, LookupError):
        raise ProbeError("E_XML")
    if not isinstance(root.tag, str) or root.tag != "hierarchy":
        raise ProbeError("E_NOT_HIERARCHY")

    stats = _new_stats()
    records: List[Dict[str, Any]] = []

    # 显式栈的先序遍历：**倒序压栈**，弹出时就是文档顺序（先序 = 深度优先、左到右）。
    # 用迭代不用递归：60 层以内没问题，但递归在畸形深树上会把 Python 栈打爆。
    stack: List[Tuple[ET.Element, int, str]] = []
    _push_children(stack, _kept_children(root, stats), parent_path="", depth=0)

    while stack:
        el, depth, path = stack.pop()
        if depth > max_depth:
            raise ProbeError("E_DEPTH")
        if len(records) + 1 > max_nodes:
            raise ProbeError("E_NODES")

        records.append(_record(el, depth, path, stats, screen))
        if depth > stats["depth_max"]:
            stats["depth_max"] = depth

        _push_children(stack, _kept_children(el, stats), parent_path=path, depth=depth + 1)
    stats["nodes_kept"] = len(records)
    return {
        "ok": True,
        "code": "OK",
        "tool": TOOL,
        "version": VERSION,
        "pkg": PKG,
        "limits": {
            "max_bytes": max_bytes,
            "max_depth": max_depth,
            "max_nodes": max_nodes,
            "screen": list(screen) if screen is not None else None,
        },
        "stats": stats,
        "tree": records,
    }


def probe(source: Any, *, max_bytes: int = DEFAULT_MAX_BYTES,
          max_depth: int = DEFAULT_MAX_DEPTH, max_nodes: int = DEFAULT_MAX_NODES,
          screen: Optional[Sequence[int]] = None) -> Dict[str, Any]:
    """
    脱敏一帧 hierarchy。

    :param source: `bytes` / `bytearray` / `memoryview` / `str`（内存传入，不读文件）
    :param max_bytes: 输入字节上限
    :param max_depth: 允许的最大节点层级（0 = 只允许根的直接子节点）
    :param max_nodes: 允许输出的最大节点数
    :param screen: 可选 `(宽, 高)`，给了才输出 `norm`
    :return: 成功 = `{"ok": True, ...}`；失败 = `{"ok": False, "code": "E_..."}`

    任何输入问题都**不抛异常**，只返回固定错误码；返回体里不含输入的任何片段。
    """
    scr: Optional[Tuple[int, int]] = None
    if screen is not None:
        try:
            scr = (int(screen[0]), int(screen[1]))
        except (TypeError, IndexError, ValueError):
            return {"ok": False, "code": "E_ARGS"}
    try:
        return _probe(source, max_bytes, max_depth, max_nodes, scr)
    except ProbeError as e:
        return {"ok": False, "code": e.code}
    except Exception:                            # noqa: BLE001 —— 兜底，绝不带细节
        return {"ok": False, "code": "E_INTERNAL"}


# ---------- CLI（只吃 stdin，只吐 stdout）----------

def _parse_screen(text: str) -> Tuple[int, int]:
    m = re.match(r"\A(\d{1,6})[xX*](\d{1,6})\Z", text.strip())
    if not m:
        raise argparse.ArgumentTypeError("screen must look like 1080x2340")
    return int(m.group(1)), int(m.group(2))


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="ivy_hierarchy_probe.py",
        description="把一帧 Android UI hierarchy XML（stdin）脱敏成青藤页面的结构骨架。",
        epilog="只输出 rid / class / 层级 / bounds / text 与 desc 是否非空；不调用 adb，不写文件。",
    )
    p.add_argument("--max-bytes", type=int, default=DEFAULT_MAX_BYTES,
                   help=f"输入字节上限（默认 {DEFAULT_MAX_BYTES}）")
    p.add_argument("--max-depth", type=int, default=DEFAULT_MAX_DEPTH,
                   help=f"最大节点层级（默认 {DEFAULT_MAX_DEPTH}）")
    p.add_argument("--max-nodes", type=int, default=DEFAULT_MAX_NODES,
                   help=f"最大输出节点数（默认 {DEFAULT_MAX_NODES}）")
    p.add_argument("--screen", type=_parse_screen, default=None,
                   help="屏幕尺寸 WxH，给了就附带归一化坐标 norm")
    p.add_argument("--pretty", action="store_true", help="缩进输出")
    p.add_argument("--show-limits", action="store_true",
                   help="只打印默认限制，不读 stdin")
    p.add_argument("--version", action="version", version=f"{TOOL} {VERSION}")
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = _build_parser().parse_args(argv)

    if args.show_limits:
        payload: Dict[str, Any] = {
            "ok": True,
            "code": "OK",
            "tool": TOOL,
            "version": VERSION,
            "pkg": PKG,
            "limits": {
                "max_bytes": DEFAULT_MAX_BYTES,
                "max_depth": DEFAULT_MAX_DEPTH,
                "max_nodes": DEFAULT_MAX_NODES,
            },
        }
        _emit(payload, pretty=args.pretty)
        return 0

    # ★ 只读 max_bytes + 1 个字节：超限时立刻就知道，不会把整条流读进内存
    need = max(args.max_bytes, 0) + 1
    payload_bytes = sys.stdin.buffer.read(need) if need > 0 else b""

    result = probe(
        payload_bytes,
        max_bytes=args.max_bytes,
        max_depth=args.max_depth,
        max_nodes=args.max_nodes,
        screen=args.screen,
    )
    _emit(result, pretty=args.pretty)
    return 0 if result.get("ok") else 1


def _emit(payload: Dict[str, Any], pretty: bool) -> None:
    if pretty:
        text = json.dumps(payload, ensure_ascii=True, indent=2)
    else:
        text = json.dumps(payload, ensure_ascii=True, separators=(",", ":"))
    sys.stdout.write(text + "\n")
    sys.stdout.flush()


if __name__ == "__main__":
    sys.exit(main())
