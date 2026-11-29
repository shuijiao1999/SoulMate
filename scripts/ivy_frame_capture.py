#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
青藤「已读测试会话」单帧结构采集（只读、手动触发）。

── 前提 ──
用户已经在魅族 21 Pro 上**手动**打开青藤的已读测试会话，人就在旁边看着。
本工具只负责：在用户显式确认后，隔着 USB 取一帧 UI 结构，交给
`ivy_hierarchy_probe.py` 脱敏，然后打印骨架 JSON。

── 它绝对不会做的事 ──
  · 不启动、不点击、不滑动、不输入 —— 只跑下面那 7 条（外加至多 1 条回退）
  · 不落盘：原始 XML 只在内存里过一手，任何阶段都不写文件
  · 不联网
  · adb 路径是常量；设备序列号默认值是占位符，必须用 `--serial` 指定
    `^[A-Za-z0-9]{6,20}$` 的实际设备 —— 换过之后命令白名单按新序列号重建
  · 不在 stdout/stderr 里回显 adb 的原始输出：失败只有固定错误码

── 每次采集固定跑这 7 条（取树至多 2 条，成功即停）──
    adb -s <serial> shell dumpsys activity activities
    adb -s <serial> shell pidof com.love.soulmate
    adb -s <serial> shell dumpsys activity services com.love.soulmate
    adb -s <serial> exec-out uiautomator dump /dev/tty      ★ 取树（首选）
    adb -s <serial> exec-out uiautomator dump              ★ 回退（仅当首选没给出可用帧）
    然后上面 3 条再来一遍（采集后复核，条件变了就整轮作废）

  每轮只交出一帧：回退只在首选失败时发生，拿到可用帧就停，不会连取两帧。

  命令白名单在 `_ALLOWED` 里同时被代码和单元测试校验：任何一条不在白名单里的
  argv 都直接被 `E_ARGS` 拒掉，不会走到 adb。

── `/dev/tty` 的坑（为什么要有「拆帧」这一步）──
`uiautomator dump /dev/tty` 除了 XML，还会在**同一个通道**里吐固定提示
（`UI hierchary dumped to: /dev/tty` 这种，连拼错的 hierchary 都是它原样输出的）。
两段之间没有分隔符，先后顺序也不保证。所以拆帧只在**能唯一确定**时才成立：

  · 全帧里 `<?xml` 至多一处、`<hierarchy` 恰好一处、`</hierarchy>` 恰好一处
  · XML 之前、XML 之后的残余，**逐行**（容忍 CRLF）必须为空或是已知固定提示
  · 任何一条不满足 → `E_FRAME_UNSPLIT` 拒绝

逐行比对而不是「包含就放过」：否则一段夹了别的内容的尾巴也会被当成提示剥掉。

**不做「猜一下哪段是 XML」**：截断的帧、两帧拼一起、夹了别的内容，一律拒绝，
不会把半截或错位的树交给探针。

── 退出码 ──
    0 = 采集并脱敏成功（stdout 是一整行 JSON）
    1 = 被拒绝（stdout 是 `{"ok": false, "code": "E_..."}`）

── 错误码（固定，不含任何 adb 输出片段）──
    E_CONFIRM_REQUIRED        没有显式 --confirm-read-thread
    E_ARGS                    参数/内部调用不合规
    E_TIMEOUT                 单条命令超时
    E_ADB_MISSING             固定 adb 路径打不开
    E_DEVICE_UNKNOWN          dumpsys / pidof 的答复无法判读
    E_FOREGROUND_UNKNOWN      读不出前台是谁
    E_FOREGROUND_NOT_IVY      前台不是青藤
    E_SOULMATE_PROCESS        SoulMate 有进程
    E_SOULMATE_SERVICE        SoulMate 有服务
    E_SERVICE_UNKNOWN         服务列表里出现了包名却没有 ServiceRecord（不敢判定）
    E_DUMP_FAILED             取树命令失败且没有任何输出
    E_FRAME_EMPTY             取树输出为空
    E_FRAME_ENCODING          取树输出不是 UTF-8
    E_FRAME_TOO_LARGE         取树输出超过探针的字节上限
    E_FRAME_UNSPLIT           XML 无法与固定提示可靠拆开（拒绝，不猜）
    E_DUMP_UNSUPPORTED        /dev/tty 与 stdout 两条取树路径都没给出可用帧
                              （附 attempts，只有 way + code）
    E_PROBE_FAILED            探针拒绝了这一帧（附 probe_code）
    E_NO_IVY_NODES            脱敏后一个青藤节点都没有
    E_POST_*                  采集后复核失败（同上原因，前缀 POST 表示发生在取树之后）
    E_INTERNAL                未预期异常（兜底，永不带细节）

── 已知边界（刻意不做的）──
  · `pidof com.love.soulmate` 只按主进程名查；若 SoulMate 只跑在 `:xxx` 子进程里，
    这一条看不到（带服务的子进程仍会被 ServiceRecord 检查拦住）。
  · 只看「前台 Activity 是青藤」，不判断当前是不是会话底部、是不是已读会话 ——
    那是用户手动确认的事，工具不替人认定。

── 用法 ──
    python scripts/ivy_frame_capture.py --confirm-read-thread --pretty
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:                 # 让脚本在任意 cwd 下都能找到探针
    sys.path.insert(0, HERE)

import ivy_hierarchy_probe as probe_mod   # noqa: E402

# ---------- 硬常量：没有开关，不给改 ----------

TOOL = "ivy-frame-capture"
VERSION = "1"

#: 默认设备序列号：**占位符**，不是真实硬件。用 `--serial` 指定实际设备。
#: 必须满足 `_SERIAL_RE`（纯字母数字 6~20 位），否则默认路径直接 E_ARGS。
DEVICE_SERIAL = "PLACEHOLDER01"

#: `--serial` 只接受这个形状：纯字母数字、6~20 位（挡掉空格 / 引号 / 选项注入）。
#: 用 `\Z` 而不是 `$`：`$` 放过 "XXX\n" 这种尾随换行。
_SERIAL_RE = re.compile(r"[A-Za-z0-9]{6,20}\Z")

#: 固定 adb 路径。不从 argv / 环境变量取，也不做「找不到就换一个」的兜底。
ADB_PATH = r"C:\love-agent\platform-tools\adb.exe"

PKG_IVY = "com.wepie.ivy"
PKG_SOULMATE = "com.love.soulmate"

#: 单条命令超时（秒）。上限防手滑填个 999999 把会话挂死。
DEFAULT_TIMEOUT = 20.0
MAX_TIMEOUT = 120.0

#: 取树输出的字节上限，与探针默认值一致（超了就没必要再喂给探针）。
MAX_FRAME_BYTES = probe_mod.DEFAULT_MAX_BYTES


def _build_allowed(serial: str) -> Tuple[Tuple[str, ...], ...]:
    """
    按**实际要用的序列号**构造命令白名单。

    白名单是整条 argv 精确匹配，所以序列号换了一定要重建，否则 `_guard` 会把
    合法命令全拒掉（宁可 E_ARGS 也绝不放行没列进去的东西）。
    """
    return (
        (ADB_PATH, "-s", serial, "shell", "dumpsys", "activity", "activities"),
        (ADB_PATH, "-s", serial, "shell", "pidof", PKG_SOULMATE),
        (ADB_PATH, "-s", serial, "shell", "dumpsys", "activity", "services", PKG_SOULMATE),
        (ADB_PATH, "-s", serial, "exec-out", "uiautomator", "dump", "/dev/tty"),
        (ADB_PATH, "-s", serial, "exec-out", "uiautomator", "dump"),
    )


#: 默认设备（占位符）的白名单。带 `--serial` 时按传入的序列号重建。
_ALLOWED: Tuple[Tuple[str, ...], ...] = _build_allowed(DEVICE_SERIAL)

#: `/dev/tty` 可能夹带的已知固定提示（原文，含官方拼写错误）
_NOISE: Tuple[Tuple[str, str], ...] = (
    ("ui_hierchary_dumped", "UI hierchary dumped to: /dev/tty"),
    ("ui_hierarchy_dumped", "UI hierarchy dumped to: /dev/tty"),
    ("idle_state_warning", "ERROR: could not get idle state."),
)

#: 前台 Activity 的行：`topResumedActivity=ActivityRecord{... pkg/act t42}` 等
_FG_RE = re.compile(
    r"(?:topResumedActivity|mResumedActivity)\s*[:=]\s*ActivityRecord\{[^}\n]*?([A-Za-z][\w.]*)/")

#: 只有 `ServiceRecord{...}` 里的包名才算「有服务」
_SVC_RE = re.compile(r"ServiceRecord\{[^}\n]*\b" + re.escape(PKG_SOULMATE) + r"\b")

_XML_DECL_RE = re.compile(r"<\?xml\s")
_HIER_OPEN_RE = re.compile(r"<hierarchy\b")
_HIER_CLOSE_RE = re.compile(r"</hierarchy\s*>")

#: `(argv, timeout) -> (returncode, stdout_bytes, stderr_bytes)`
Runner = Callable[[Sequence[str], float], Tuple[int, bytes, bytes]]

#: 当前生效的设备序列号（`capture()` 里换成实际传入的那个，结束后还原）。
_ACTIVE_SERIAL = DEVICE_SERIAL


class CapError(Exception):
    """内部异常：**只带固定错误码**（和固定命名的附加码），不带任何输出片段。"""

    def __init__(self, code: str, **extra: Any) -> None:
        super().__init__(code)
        self.code = code
        self.extra = extra


def _use_device(serial: str) -> None:
    """把「当前设备」切到 serial，并**按它重建白名单**（`_guard` 因此才继续有效）。"""
    global _ACTIVE_SERIAL, _ALLOWED
    _ACTIVE_SERIAL = serial
    _ALLOWED = _build_allowed(serial)


# ---------- 执行一层：唯一的进程出入口 ----------

def _guard(argv: Sequence[str]) -> None:
    """argv 必须与白名单里某一条**完全一致**（宁可 E_ARGS 也不跑别的命令）。"""
    key = tuple(argv)
    if key not in _ALLOWED:
        raise CapError("E_ARGS")


def _real_runner(argv: Sequence[str], timeout: float) -> Tuple[int, bytes, bytes]:
    """真正去调 adb。**唯一**碰进程的地方（单元测试全部注入假 runner）。"""
    try:
        proc = subprocess.run(list(argv), stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        raise CapError("E_TIMEOUT")
    except OSError:                       # 路径不存在 / 不可执行
        raise CapError("E_ADB_MISSING")
    return proc.returncode, proc.stdout or b"", proc.stderr or b""


def _call(runner: Runner, argv: Sequence[str], timeout: float) -> Tuple[int, bytes]:
    """跑一条白名单命令，只把 rc + stdout 交出去（stderr 一律丢弃，不回显）。"""
    _guard(argv)
    try:
        rc, out, _err = runner(list(argv), timeout)
    except CapError:
        raise
    except Exception:                     # noqa: BLE001 —— 兜底，绝不带细节
        raise CapError("E_INTERNAL")
    if not isinstance(rc, int) or isinstance(rc, bool) or not isinstance(out, (bytes, bytearray)):
        raise CapError("E_INTERNAL")
    return rc, bytes(out)


def _shell(runner: Runner, args: Sequence[str], timeout: float) -> Tuple[int, bytes]:
    return _call(runner, [ADB_PATH, "-s", _ACTIVE_SERIAL, "shell"] + list(args), timeout)


def _exec_out(runner: Runner, args: Sequence[str], timeout: float) -> Tuple[int, bytes]:
    return _call(runner, [ADB_PATH, "-s", _ACTIVE_SERIAL, "exec-out"] + list(args), timeout)


# ---------- 判读（只做判定，判读用的文本永不外传）----------

def _text(raw: bytes) -> str:
    return raw.decode("utf-8", "replace")


def _foreground_pkg(text: str) -> Optional[str]:
    m = _FG_RE.search(text)
    return m.group(1) if m else None


def _service_state(text: str) -> str:
    """只把明确的空服务列表当成 absent。"""
    if _SVC_RE.search(text):
        return "present"
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if lines == ["ACTIVITY MANAGER SERVICES (dumpsys activity services)", "(nothing)"]:
        return "absent"
    return "unknown"


def _check_device(runner: Runner, timeout: float) -> Dict[str, Any]:
    """采前/采后共用：青藤在前台 + SoulMate 无进程、无服务。任一不成立就报错。"""
    rc, out = _shell(runner, ["dumpsys", "activity", "activities"], timeout)
    if rc != 0:
        raise CapError("E_DEVICE_UNKNOWN")
    fg = _foreground_pkg(_text(out))
    if fg is None:
        raise CapError("E_FOREGROUND_UNKNOWN")
    if fg != PKG_IVY:
        raise CapError("E_FOREGROUND_NOT_IVY")

    # pidof：0 = 有进程，1 = 没有；别的返回码说明这条命令本身不可信
    rc, out = _shell(runner, ["pidof", PKG_SOULMATE], timeout)
    if rc not in (0, 1):
        raise CapError("E_DEVICE_UNKNOWN")
    if _text(out).strip():
        raise CapError("E_SOULMATE_PROCESS")
    if rc != 1:
        raise CapError("E_DEVICE_UNKNOWN")

    rc, out = _shell(runner, ["dumpsys", "activity", "services", PKG_SOULMATE], timeout)
    if rc != 0:
        raise CapError("E_DEVICE_UNKNOWN")
    state = _service_state(_text(out))
    if state == "present":
        raise CapError("E_SOULMATE_SERVICE")
    if state == "unknown":
        raise CapError("E_SERVICE_UNKNOWN")

    return {"foreground": PKG_IVY, "soulmate_process": False, "soulmate_service": False}


_POST_CODES = {
    "E_DEVICE_UNKNOWN": "E_POST_DEVICE_UNKNOWN",
    "E_FOREGROUND_UNKNOWN": "E_POST_FOREGROUND_UNKNOWN",
    "E_FOREGROUND_NOT_IVY": "E_POST_FOREGROUND_NOT_IVY",
    "E_SOULMATE_PROCESS": "E_POST_SOULMATE_PROCESS",
    "E_SOULMATE_SERVICE": "E_POST_SOULMATE_SERVICE",
    "E_SERVICE_UNKNOWN": "E_POST_SERVICE_UNKNOWN",
}


def _post_check(runner: Runner, timeout: float) -> Dict[str, Any]:
    """采集后复核：同样三条命令，失败码加 POST 前缀（区分「一开始就不对」和「中途变了」）。"""
    try:
        return _check_device(runner, timeout)
    except CapError as e:
        raise CapError(_POST_CODES.get(e.code, e.code))


# ---------- 拆帧：唯一允许的「猜」是「不猜」----------

def _noise_labels(segment: str) -> Optional[List[str]]:
    """
    残余片段 → 命中的固定提示标签列表。

    返回 `None` = 这段里有一行不是已知固定提示 → **整帧拒绝**。
    空列表 = 纯空白。逐行比对（不是「包含就放过」），所以夹生的内容还是会被抓出来。
    """
    labels: List[str] = []
    for line in segment.splitlines():
        s = line.strip()
        if not s:
            continue
        for label, literal in _NOISE:
            if s == literal:
                labels.append(label)
                break
        else:
            return None
    return labels


def _split_frame(payload: bytes) -> Tuple[bytes, List[str]]:
    """
    从 `/dev/tty` 的混合输出里取出**唯一一份** hierarchy XML。

    只在能唯一确定时成立：XML 恰好一份、前后残余只能是已知固定提示或空白。
    任何含糊都拒绝（E_FRAME_UNSPLIT），返回的 bytes 里不含提示文字。
    """
    if len(payload) > MAX_FRAME_BYTES:
        raise CapError("E_FRAME_TOO_LARGE")
    if not payload.strip():
        raise CapError("E_FRAME_EMPTY")
    try:
        text = payload.decode("utf-8")
    except UnicodeDecodeError:
        raise CapError("E_FRAME_ENCODING")

    decls = list(_XML_DECL_RE.finditer(text))
    opens = list(_HIER_OPEN_RE.finditer(text))
    closes = list(_HIER_CLOSE_RE.finditer(text))
    if len(decls) > 1 or len(opens) != 1 or len(closes) != 1:
        raise CapError("E_FRAME_UNSPLIT")
    start = decls[0].start() if decls else opens[0].start()
    end = closes[0].end()
    if decls and decls[0].start() > opens[0].start():
        raise CapError("E_FRAME_UNSPLIT")
    if end <= start or opens[0].start() >= end or closes[0].start() < opens[0].start():
        raise CapError("E_FRAME_UNSPLIT")

    labels: List[str] = []
    for segment in (text[:start], text[end:]):
        found = _noise_labels(segment)
        if found is None:
            raise CapError("E_FRAME_UNSPLIT")
        labels.extend(found)

    body = text[start:end]
    # 拆出来的这一段本身也必须是单根的 hierarchy（防「一帧套一帧」）
    if len(_HIER_OPEN_RE.findall(body)) != 1 or len(_HIER_CLOSE_RE.findall(body)) != 1:
        raise CapError("E_FRAME_UNSPLIT")
    return body.encode("utf-8"), labels


#: 取树的两条路，**顺序固定**：先 /dev/tty，不行再退到默认输出的写法。
_WAYS: Tuple[Tuple[str, Tuple[str, ...]], ...] = (
    ("tty", ("uiautomator", "dump", "/dev/tty")),
    ("stdout", ("uiautomator", "dump")),
)

#: 这几类「帧本身不可用」的失败可以**静默回退**到下一条路（不是设备/参数问题）。
_FRAME_SOFT_FAIL = frozenset({
    "E_FRAME_UNSPLIT", "E_FRAME_EMPTY", "E_FRAME_ENCODING", "E_FRAME_TOO_LARGE",
})


def _try_frame(runner: Runner, args: Sequence[str],
               timeout: float) -> Tuple[bytes, List[str], int]:
    """跑一条取树命令并要求它给出**一份**可用帧；不然就抛固定码。"""
    rc, out = _exec_out(runner, args, timeout)
    if rc != 0:
        raise CapError("E_DUMP_FAILED")
    frame, labels = _split_frame(out)
    if b"<?xml" not in out:               # 没有 XML 声明的不算一帧（不猜）
        raise CapError("E_FRAME_UNSPLIT")
    return frame, labels, rc


def _dump_frame(runner: Runner, timeout: float) -> Tuple[bytes, List[str], int, str]:
    """
    **整轮只交出一帧**：先 `/dev/tty`；只有它拿不到可用帧时才回退到
    `uiautomator dump`（默认输出）写法。拿到一帧就立刻停，不会连取两帧。

    两条路都不行 → `E_DUMP_UNSUPPORTED`，`attempts` 里只有 `way` + 固定码。
    """
    attempts: List[Dict[str, str]] = []
    for way, args in _WAYS:
        try:
            frame, labels, rc = _try_frame(runner, args, timeout)
            return frame, labels, rc, way
        except CapError as e:
            attempts.append({"way": way, "code": e.code})
            if e.code not in _FRAME_SOFT_FAIL:     # 超时/参数/命令失败：不掩饰
                raise
    raise CapError("E_DUMP_UNSUPPORTED", attempts=attempts)


# ---------- 主流程 ----------

def _fail(code: str, extra: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    payload: Dict[str, Any] = {"ok": False, "code": code,
                               "tool": TOOL, "version": VERSION}
    if extra:
        payload.update(extra)
    return payload


def capture(*, confirm_read_thread: bool, runner: Optional[Runner] = None,
            timeout: float = DEFAULT_TIMEOUT,
            serial: str = DEVICE_SERIAL,
            max_depth: int = probe_mod.DEFAULT_MAX_DEPTH,
            max_nodes: int = probe_mod.DEFAULT_MAX_NODES) -> Dict[str, Any]:
    """
    采一帧并脱敏。**不会抛异常**：任何失败都返回固定错误码。

    :param confirm_read_thread: 必须是 `True`（对应 CLI 的 `--confirm-read-thread`）
    :param runner: 注入的执行器；默认才是真 adb（单元测试全部用假 runner）
    :param timeout: 单条命令超时秒数
    :param serial: 设备序列号（默认 `DEVICE_SERIAL`），必须匹配 `_SERIAL_RE`
    """
    runner = runner or _real_runner
    global _ACTIVE_SERIAL, _ALLOWED
    saved = (_ACTIVE_SERIAL, _ALLOWED)
    try:
        if not confirm_read_thread:
            raise CapError("E_CONFIRM_REQUIRED")
        if not isinstance(timeout, (int, float)) or isinstance(timeout, bool) \
                or not (0 < float(timeout) <= MAX_TIMEOUT):
            raise CapError("E_ARGS")
        if not isinstance(serial, str) or not _SERIAL_RE.match(serial):
            raise CapError("E_ARGS")          # 白名单没来得及变，一条命令都不会跑
        _use_device(serial)

        pre = _check_device(runner, timeout)
        frame, labels, dump_rc, way = _dump_frame(runner, timeout)
        post = _post_check(runner, timeout)

        result = probe_mod.probe(frame, max_depth=max_depth, max_nodes=max_nodes)
        if not result.get("ok"):
            raise CapError("E_PROBE_FAILED", probe_code=str(result.get("code")))
        if result.get("stats", {}).get("nodes_kept", 0) < 1:
            raise CapError("E_NO_IVY_NODES")

        return {
            "ok": True,
            "code": "OK",
            "tool": TOOL,
            "version": VERSION,
            "device": serial,
            "checks": {"pre": pre, "post": post},
            # 刻意不给帧的字节数：长度本身就是旁路信息（探针里也同理不给）
            "frame": {"dump_rc": dump_rc, "way": way, "noise_stripped": labels},
            "probe": result,
        }
    except CapError as e:
        return _fail(e.code, e.extra)
    except Exception:                      # noqa: BLE001 —— 兜底，绝不带细节
        return _fail("E_INTERNAL")
    finally:
        _ACTIVE_SERIAL, _ALLOWED = saved   # 一轮采集不污染下一轮的「当前设备」


# ---------- CLI ----------

def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="ivy_frame_capture.py",
        description="在用户手动打开青藤已读测试会话后，只读采一帧结构并脱敏。",
        epilog="固定 adb 路径；设备序列号用 --serial 指定（默认值只是占位符）；"
               "只跑 dumpsys/pidof 和 uiautomator dump（tty 不行才退到默认输出）；"
               "不写文件、不联网、不操控 App。",
    )
    p.add_argument("--confirm-read-thread", action="store_true",
                   help="必填：确认当前屏幕上就是你自己打开的那条已读测试会话")
    p.add_argument("--serial", default=DEVICE_SERIAL,
                   help="设备序列号（6~20 位字母数字，默认 %(default)s）")
    p.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT,
                   help=f"单条命令超时秒数（默认 {DEFAULT_TIMEOUT}，上限 {MAX_TIMEOUT}）")
    p.add_argument("--pretty", action="store_true", help="缩进输出")
    p.add_argument("--version", action="version", version=f"{TOOL} {VERSION}")
    return p


def _emit(payload: Dict[str, Any], pretty: bool) -> None:
    if pretty:
        text = json.dumps(payload, ensure_ascii=True, indent=2)
    else:
        text = json.dumps(payload, ensure_ascii=True, separators=(",", ":"))
    sys.stdout.write(text + "\n")
    sys.stdout.flush()


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = _build_parser().parse_args(argv)
    payload = capture(confirm_read_thread=bool(args.confirm_read_thread),
                      timeout=args.timeout, serial=args.serial)
    _emit(payload, pretty=args.pretty)
    return 0 if payload.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
