#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
`ivy_frame_capture.py` 的测试 —— **全部用合成输出 + 假 runner，一次都不碰手机**。

没有 adb、没有 uiautomator、没有真实会话、没有网络。runner 是注入的假函数，
它自己按剧本回放字节，并记下每一条被请求的 argv，用来证明「只跑了白名单里的命令、
只取了一帧」。

覆盖的红线：
  · 没有 --confirm-read-thread 就一条命令都不跑
  · 唯一一次 uiautomator dump /dev/tty；前后各跑一遍三条只读命令
  · 设备序列号与 adb 路径是常量，不能从 argv / 环境变量换掉
  · 前台不是青藤 / SoulMate 有进程或有服务 → 立刻停，绝不继续取树
  · 采后复核发现状态变了 → 整轮作废（E_POST_*），但树已经只取了一次
  · `/dev/tty` 的固定提示能剥掉；剥不干净（两帧、截断、夹生内容）→ 拒绝，不猜
  · 失败只有固定错误码：adb 的 stdout / stderr 片段一个字节都不外泄
  · 不写任何文件、不联网

跑法：
    python scripts/test_ivy_frame_capture.py
    python scripts/test_ivy_frame_capture.py -v
"""

from __future__ import annotations

import ast
import contextlib
import io
import json
import os
import sys
import unittest
from typing import Dict, List, Sequence, Tuple

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import ivy_frame_capture as cap                  # noqa: E402

# ══════════════════════════════════════════════════════════════
# 合成素材
# ══════════════════════════════════════════════════════════════

#: 故意放进 adb 输出里的「敏感标记」，用来反查泄漏
LEAK_MARKERS = ["SECRET_MSG_BODY_zz", "FakeNickname_zz", "13800138000",
                "secret/service/Path", "Traceback", "at com.love.soulmate.X"]

FG_IVY = (
    "ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
    "  Display #0 (activities from top to bottom):\n"
    "    * Task{9f1 t42 type=standard A=10234:com.wepie.ivy}\n"
    "      mResumedActivity: ActivityRecord{2b3c4d5 u0 com.wepie.ivy/.ui.MainActivity t42}\n"
    "      topResumedActivity=ActivityRecord{2b3c4d5 u0 com.wepie.ivy/.ui.MainActivity t42}\n"
    "      paused=false\n"
)
FG_OTHER = (
    "ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
    "      topResumedActivity=ActivityRecord{77aa u0 com.love.soulmate/.MainActivity t7}\n"
)
NO_SERVICES = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  (nothing)\n"
SOUL_SERVICE = (
    "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
    "  * ServiceRecord{aa11 u0 com.love.soulmate/.service.MonitorService}\n"
)
SOUL_MENTION_ONLY = (
    "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
    "  Active services (by package): com.love.soulmate (no records shown)\n"
)


def _node(cls="android.widget.TextView", rid="", text="", pkg="com.wepie.ivy",
          bounds="[0,0][100,100]", children="") -> str:
    return (f'<node index="0" text="{text}" resource-id="{rid}" class="{cls}" '
            f'package="{pkg}" content-desc="" clickable="true" '
            f'bounds="{bounds}">{children}</node>')


def _frame(*body: str) -> str:
    return ('<?xml version="1.0" encoding="UTF-8" standalone="yes" ?>\n'
            '<hierarchy rotation="0">\n' + "\n".join(body) + "\n</hierarchy>\n")


GOOD_FRAME = _frame(
    _node(cls="android.widget.FrameLayout", bounds="[0,0][1080,2340]", children=(
        _node(rid="com.wepie.ivy:id/msg_list", cls="androidx.recyclerview.widget.RecyclerView",
              bounds="[0,200][1080,2000]", text=LEAK_MARKERS[0])
        + _node(rid="com.wepie.ivy:id/bubble_other", text=LEAK_MARKERS[1],
                bounds="[40,300][700,400]")
        + _node(rid="com.wepie.ivy:id/bubble_self", text=LEAK_MARKERS[2],
                bounds="[400,420][1040,520]"))),
)


# ══════════════════════════════════════════════════════════════
# 假设备：按剧本回放，并记录所有 argv
# ══════════════════════════════════════════════════════════════

class FakeDevice:
    """完全离线的「设备」。`plan` 里可以随时改剧本，用来模拟采集中途状态变化。"""

    def __init__(self, foreground: str = FG_IVY, pidof_rc: int = 1, pidof_out: bytes = b"",
                 services: str = NO_SERVICES, dump_rc: int = 0,
                 dump_out: str = "UI hierchary dumped to: /dev/tty\n" + GOOD_FRAME,
                 dump_after: int = 0,
                 dump_out_stdout: "str | None" = None, dump_rc_stdout: int = 0):
        self.foreground = foreground
        self.pidof_rc = pidof_rc
        self.pidof_out = pidof_out
        self.services = services
        self.dump_rc = dump_rc
        self.dump_out = dump_out
        #: 回退路径（`uiautomator dump` 不带路径）的输出；None = 与 tty 那条相同
        self.dump_out_stdout = dump_out if dump_out_stdout is None else dump_out_stdout
        self.dump_rc_stdout = dump_rc_stdout
        self.dump_after = dump_after          # 取树之后前台变成什么（0 = 不变）
        self.calls: List[Tuple[str, ...]] = []
        self.timeouts: List[float] = []
        self.dump_count = 0
        self.dump_ways: List[str] = []

    # --- 剧本 ---
    def __call__(self, argv: Sequence[str], timeout: float) -> Tuple[int, bytes, bytes]:
        key = tuple(argv)
        self.calls.append(key)
        self.timeouts.append(timeout)

        if len(key) > 3 and key[3] == "exec-out":
            self.dump_count += 1
            way = "tty" if key[-1] == "/dev/tty" else "stdout"
            self.dump_ways.append(way)
            out = (self.dump_out if way == "tty" else self.dump_out_stdout)
            rc = self.dump_rc if way == "tty" else self.dump_rc_stdout
            if self.dump_after:
                self.foreground = self.dump_after
            return rc, out.encode("utf-8", "replace"), b""

        if key[4] == "dumpsys" and key[5] == "activity":
            sub = key[6]
            if sub == "activities":
                return 0, self.foreground.encode("utf-8"), b""
            if sub == "services":
                return 0, self.services.encode("utf-8"), b""
        if key[4] == "pidof":
            return self.pidof_rc, self.pidof_out, b""
        raise AssertionError(f"未预期的命令：{key}")

    # --- 断言辅助 ---
    def dump_calls(self) -> List[Tuple[str, ...]]:
        return [c for c in self.calls if "exec-out" in c]

    def kinds(self) -> List[str]:
        out = []
        for c in self.calls:
            if "exec-out" in c:
                out.append("dump")
            elif c[5] == "activity":
                out.append("fg" if c[6] == "activities" else "svc")
            else:
                out.append("pidof")
        return out


def _run(dev: FakeDevice, **kw):
    kw.setdefault("confirm_read_thread", True)
    return cap.capture(runner=dev, **kw)


def _dump(result) -> str:
    return json.dumps(result, ensure_ascii=False, sort_keys=True)


EXPECTED_SEQUENCE = ["fg", "pidof", "svc", "dump", "fg", "pidof", "svc"]


# ══════════════════════════════════════════════════════════════
# 1. 确认闸门
# ══════════════════════════════════════════════════════════════

class TestConfirmGate(unittest.TestCase):

    def test_refuses_without_confirmation_and_touches_nothing(self):
        dev = FakeDevice()
        r = _run(dev, confirm_read_thread=False)
        self.assertFalse(r["ok"])
        self.assertEqual(r["code"], "E_CONFIRM_REQUIRED")
        self.assertEqual(dev.calls, [], "没确认就不该跑任何命令")

    def test_cli_requires_the_flag(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = cap.main([])
        payload = json.loads(buf.getvalue())
        self.assertEqual(code, 1)
        self.assertEqual(payload["code"], "E_CONFIRM_REQUIRED")

    def test_cli_flag_is_documented(self):
        text = cap._build_parser().format_help()
        self.assertIn("--confirm-read-thread", text)


# ══════════════════════════════════════════════════════════════
# 2. 正常一帧
# ══════════════════════════════════════════════════════════════

class TestHappyPath(unittest.TestCase):

    def setUp(self):
        self.dev = FakeDevice()
        self.r = _run(self.dev)

    def test_ok(self):
        self.assertTrue(self.r["ok"], self.r)
        self.assertEqual(self.r["code"], "OK")
        self.assertEqual(self.r["device"], cap.DEVICE_SERIAL)

    def test_exactly_seven_calls_in_order(self):
        self.assertEqual(self.dev.kinds(), EXPECTED_SEQUENCE)

    def test_exactly_one_dump(self):
        self.assertEqual(self.dev.dump_count, 1)
        self.assertEqual(len(self.dev.dump_calls()), 1)
        self.assertEqual(self.dev.dump_calls()[0][3:],
                         ("exec-out", "uiautomator", "dump", "/dev/tty"))

    def test_every_argv_is_whitelisted_and_pinned(self):
        for argv in self.dev.calls:
            with self.subTest(argv=argv):
                self.assertEqual(argv[0], cap.ADB_PATH)
                self.assertEqual(argv[1:3], ("-s", cap.DEVICE_SERIAL))
                self.assertIn(tuple(argv), cap._ALLOWED, "只允许白名单里的四条")

    def test_checks_recorded(self):
        for side in ("pre", "post"):
            self.assertEqual(self.r["checks"][side], {
                "foreground": "com.wepie.ivy",
                "soulmate_process": False,
                "soulmate_service": False,
            })

    def test_noise_stripped_and_reported(self):
        self.assertEqual(self.r["frame"]["noise_stripped"], ["ui_hierchary_dumped"])
        self.assertEqual(self.r["frame"]["dump_rc"], 0)
        self.assertEqual(self.r["frame"]["way"], "tty")

    def test_probe_tree_is_desensitized(self):
        probe = self.r["probe"]
        self.assertTrue(probe["ok"])
        rids = [x["rid"] for x in probe["tree"]]
        self.assertIn("msg_list", rids)
        self.assertIn("bubble_other", rids)
        self.assertIn("bubble_self", rids)
        for marker in (LEAK_MARKERS[0], LEAK_MARKERS[1], LEAK_MARKERS[2]):
            self.assertNotIn(marker, _dump(self.r))

    def test_frame_length_not_exposed(self):
        """输出里不该出现帧的字节数（长度本身是旁路信息）。"""
        self.assertNotIn("bytes", _dump(self.r["frame"]))
        self.assertEqual(set(self.r["frame"]), {"dump_rc", "way", "noise_stripped"})

    def test_timeout_forwarded(self):
        dev = FakeDevice()
        _run(dev, timeout=7.5)
        self.assertEqual(set(dev.timeouts), {7.5})

    def test_deterministic(self):
        self.assertEqual(_dump(_run(FakeDevice())), _dump(_run(FakeDevice())))

    def test_cli_output_is_single_json_line_and_no_leak(self):
        """走 CLI 的分支（in-process，可注入）也必须是单行 JSON。"""
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            cap._emit(self.r, pretty=False)
        out = buf.getvalue()
        self.assertEqual(len(out.strip().splitlines()), 1)
        json.loads(out)
        for marker in LEAK_MARKERS:
            self.assertNotIn(marker, out)


# ══════════════════════════════════════════════════════════════
# 3. 前后置核对
# ══════════════════════════════════════════════════════════════

class TestDeviceChecks(unittest.TestCase):

    def test_foreground_not_ivy_stops_before_dump(self):
        dev = FakeDevice(foreground=FG_OTHER)
        r = _run(dev)
        self.assertEqual(r["code"], "E_FOREGROUND_NOT_IVY")
        self.assertEqual(dev.dump_count, 0, "前台不对时绝不能取树")
        self.assertEqual(dev.kinds(), ["fg"])

    def test_foreground_unreadable(self):
        dev = FakeDevice(foreground="ACTIVITY MANAGER ACTIVITIES\n  nothing here\n")
        r = _run(dev)
        self.assertEqual(r["code"], "E_FOREGROUND_UNKNOWN")
        self.assertEqual(dev.dump_count, 0)

    def test_soulmate_process_present(self):
        dev = FakeDevice(pidof_rc=0, pidof_out=b"12345\n")
        r = _run(dev)
        self.assertEqual(r["code"], "E_SOULMATE_PROCESS")
        self.assertEqual(dev.dump_count, 0)

    def test_pidof_weird_rc_is_unknown_not_absent(self):
        dev = FakeDevice(pidof_rc=2, pidof_out=b"")
        r = _run(dev)
        self.assertEqual(r["code"], "E_DEVICE_UNKNOWN")
        self.assertEqual(dev.dump_count, 0)

    def test_empty_successful_pidof_is_unknown(self):
        dev = FakeDevice(pidof_rc=0, pidof_out=b"")
        self.assertEqual(_run(dev)["code"], "E_DEVICE_UNKNOWN")
        self.assertEqual(dev.dump_count, 0)

    def test_empty_or_unrecognized_service_output_is_unknown(self):
        for output in ("", "unknown output", NO_SERVICES + "unexpected trailer\n"):
            with self.subTest(output=output):
                dev = FakeDevice(services=output)
                self.assertEqual(_run(dev)["code"], "E_SERVICE_UNKNOWN")
                self.assertEqual(dev.dump_count, 0)

    def test_soulmate_service_present(self):
        dev = FakeDevice(services=SOUL_SERVICE)
        r = _run(dev)
        self.assertEqual(r["code"], "E_SOULMATE_SERVICE")
        self.assertEqual(dev.dump_count, 0)

    def test_soulmate_mentioned_without_record_is_unknown(self):
        dev = FakeDevice(services=SOUL_MENTION_ONLY)
        r = _run(dev)
        self.assertEqual(r["code"], "E_SERVICE_UNKNOWN")
        self.assertEqual(dev.dump_count, 0)

    def test_post_check_foreground_changed_invalidates_round(self):
        dev = FakeDevice(dump_after=FG_OTHER)
        r = _run(dev)
        self.assertEqual(r["code"], "E_POST_FOREGROUND_NOT_IVY")
        self.assertEqual(dev.dump_count, 1, "取树仍然只发生了一次")

    def test_post_check_service_appeared(self):
        dev = FakeDevice()

        def runner(argv, timeout):
            result = dev(argv, timeout)
            if "exec-out" in tuple(argv):      # 取完树之后 SoulMate 起了服务
                dev.services = SOUL_SERVICE
            return result

        r = cap.capture(confirm_read_thread=True, runner=runner)  # type: ignore[arg-type]
        self.assertEqual(r["code"], "E_POST_SOULMATE_SERVICE")
        self.assertEqual(dev.dump_count, 1)

    def test_timeout_maps_to_fixed_code(self):
        def boom(argv, timeout):
            raise cap.CapError("E_TIMEOUT")
        r = cap.capture(confirm_read_thread=True, runner=boom)  # type: ignore[arg-type]
        self.assertEqual(r["code"], "E_TIMEOUT")

    def test_unexpected_exception_is_internal_and_opaque(self):
        def boom(argv, timeout):
            raise RuntimeError(LEAK_MARKERS[0])
        r = cap.capture(confirm_read_thread=True, runner=boom)  # type: ignore[arg-type]
        self.assertEqual(r["code"], "E_INTERNAL")
        self.assertEqual(set(r), {"ok", "code", "tool", "version"})
        self.assertNotIn(LEAK_MARKERS[0], _dump(r))

    def test_missing_adb_binary_is_fixed_code(self):
        """真 runner 遇到打不开的路径 → E_ADB_MISSING（不换路径、不兜底）。"""
        import subprocess as _sp

        saved = _sp.run

        def fake_run(*_a, **_k):
            raise OSError(2, "The system cannot find the file specified")

        _sp.run = fake_run                       # type: ignore[assignment]
        try:
            r = cap.capture(confirm_read_thread=True)   # 用真 runner
        finally:
            _sp.run = saved                      # type: ignore[assignment]
        self.assertEqual(r["code"], "E_ADB_MISSING")
        self.assertNotIn("WinError", _dump(r))
        self.assertNotIn("cannot find", _dump(r))

    def test_bad_timeout_is_args(self):
        for bad in (0, -1, 9999, cap.MAX_TIMEOUT + 1):
            with self.subTest(timeout=bad):
                dev = FakeDevice()
                r = _run(dev, timeout=bad)
                self.assertEqual(r["code"], "E_ARGS")
                self.assertEqual(dev.calls, [], "超时不合法时不该跑任何命令")


# ══════════════════════════════════════════════════════════════
# 4. 拆帧：能唯一确定才接受
# ══════════════════════════════════════════════════════════════

class TestFrameSplit(unittest.TestCase):

    def _code(self, dump_out: str, dump_rc: int = 0) -> str:
        """两条取树路径都拿到同一段坏输出 → 回退也救不回来。"""
        r = _run(FakeDevice(dump_out=dump_out, dump_rc=dump_rc,
                            dump_out_stdout=dump_out, dump_rc_stdout=dump_rc))
        return r["code"]

    def test_noise_before_xml(self):
        self.assertEqual(self._code("UI hierchary dumped to: /dev/tty\n" + GOOD_FRAME), "OK")

    def test_noise_after_xml(self):
        self.assertEqual(self._code(GOOD_FRAME + "UI hierchary dumped to: /dev/tty\n"), "OK")

    def test_both_sides_and_both_spellings(self):
        out = ("ERROR: could not get idle state.\n"
               "UI hierarchy dumped to: /dev/tty\n" + GOOD_FRAME +
               "UI hierchary dumped to: /dev/tty\n")
        r = _run(FakeDevice(dump_out=out))
        self.assertEqual(r["code"], "OK")
        self.assertEqual(sorted(r["frame"]["noise_stripped"]),
                         sorted(["idle_state_warning", "ui_hierchary_dumped",
                                 "ui_hierarchy_dumped"]))

    def test_no_noise_at_all(self):
        r = _run(FakeDevice(dump_out=GOOD_FRAME))
        self.assertEqual(r["code"], "OK")
        self.assertEqual(r["frame"]["noise_stripped"], [])

    def test_two_frames_are_refused(self):
        self.assertEqual(self._code(GOOD_FRAME + GOOD_FRAME), "E_DUMP_UNSUPPORTED")

    def test_truncated_frame_is_refused(self):
        half = GOOD_FRAME[:len(GOOD_FRAME) // 2]
        self.assertEqual(self._code(half), "E_DUMP_UNSUPPORTED")

    def test_unknown_leading_garbage_is_refused(self):
        r = _run(FakeDevice(dump_out="random junk " + LEAK_MARKERS[0] + GOOD_FRAME,
                            dump_out_stdout="random junk " + LEAK_MARKERS[0] + GOOD_FRAME))
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        # 新的非固定提示同样剥不掉，两路都被拒
        self.assertEqual([a["code"] for a in r["attempts"]],
                         ["E_FRAME_UNSPLIT", "E_FRAME_UNSPLIT"])

    def test_unknown_trailing_garbage_is_refused(self):
        self.assertEqual(self._code(GOOD_FRAME + LEAK_MARKERS[0]), "E_DUMP_UNSUPPORTED")

    def test_second_xml_declaration_is_refused(self):
        self.assertEqual(self._code(GOOD_FRAME + GOOD_FRAME), "E_DUMP_UNSUPPORTED")

    def test_whitespace_only_is_empty(self):
        self.assertEqual(self._code("\n  \n"), "E_DUMP_UNSUPPORTED")

    def test_non_utf8_is_fixed_code(self):
        """取树输出了非 UTF-8 字节 → 两路都没帧 → E_DUMP_UNSUPPORTED（不「尽力猜」编码）。"""
        tty_key = tuple(cap._ALLOWED[3])       # exec-out uiautomator dump /dev/tty
        out_key = tuple(cap._ALLOWED[4])       # exec-out uiautomator dump
        dev = FakeDevice()

        def runner(argv, timeout):
            if tuple(argv) in (tty_key, out_key):
                return 0, b"\xff\xfe\x00binary", b""
            return dev(argv, timeout)

        r = cap.capture(confirm_read_thread=True, runner=runner)  # type: ignore[arg-type]
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        self.assertEqual(r["attempts"][0], {"way": "tty", "code": "E_FRAME_ENCODING"})
        self.assertNotIn("binary", _dump(r))

    def test_too_large_is_refused_before_probe(self):
        huge = GOOD_FRAME + " " * (cap.MAX_FRAME_BYTES + 10)
        self.assertEqual(self._code(huge), "E_DUMP_UNSUPPORTED")

    def test_dump_failure_without_output(self):
        self.assertEqual(self._code("", dump_rc=1), "E_DUMP_FAILED")

    def test_dump_nonzero_with_valid_xml_is_rejected(self):
        self.assertEqual(self._code(GOOD_FRAME, dump_rc=1), "E_DUMP_FAILED")

    def test_crlf_noise_is_handled(self):
        """adb 在 Windows 上可能把提示的换行变成 CRLF —— 逐行比对照样能拆。"""
        crlf_frame = GOOD_FRAME.replace("\n", "\r\n")
        r = _run(FakeDevice(dump_out="UI hierchary dumped to: /dev/tty\r\n" + crlf_frame))
        self.assertEqual(r["code"], "OK")
        self.assertEqual(r["frame"]["noise_stripped"], ["ui_hierchary_dumped"])

    def test_split_frame_returns_only_xml(self):
        body, labels = cap._split_frame(
            ("UI hierchary dumped to: /dev/tty\n" + GOOD_FRAME).encode())
        self.assertTrue(body.startswith(b"<?xml"))
        self.assertTrue(body.rstrip().endswith(b"</hierarchy>"))
        self.assertNotIn(b"dumped to", body)
        self.assertEqual(labels, ["ui_hierchary_dumped"])

    def test_split_does_not_leak_noise_into_probe(self):
        r = _run(FakeDevice())
        self.assertNotIn("dumped to", _dump(r["probe"]))


# ══════════════════════════════════════════════════════════════
# 5. 探针拒绝与空树
# ══════════════════════════════════════════════════════════════

class TestProbeIntegration(unittest.TestCase):

    def test_probe_rejection_is_reported_with_probe_code(self):
        bad = GOOD_FRAME.replace('<hierarchy rotation="0">',
                                 '<!DOCTYPE x><hierarchy rotation="0">', 1)
        r = _run(FakeDevice(dump_out=bad))
        self.assertEqual(r["code"], "E_PROBE_FAILED")
        self.assertEqual(r["probe_code"], "E_DOCTYPE")
        self.assertTrue(r["probe_code"].startswith("E_"))

    def test_no_ivy_nodes(self):
        only_foreign = _frame(_node(pkg="com.android.systemui", bounds="[0,0][1080,80]",
                                    text=LEAK_MARKERS[0]))
        r = _run(FakeDevice(dump_out=only_foreign))
        self.assertEqual(r["code"], "E_NO_IVY_NODES")
        self.assertNotIn(LEAK_MARKERS[0], _dump(r))

    def test_probe_failure_body_has_only_the_probe_code(self):
        bad = GOOD_FRAME.replace('<hierarchy rotation="0">',
                                 '<!DOCTYPE x><hierarchy rotation="0">', 1)
        r = _run(FakeDevice(dump_out=bad))
        self.assertEqual(set(r), {"ok", "code", "tool", "version", "probe_code"})
        self.assertNotIn(LEAK_MARKERS[0], _dump(r))

    def test_depth_limit_passed_through(self):
        r = _run(FakeDevice(), max_depth=0)
        self.assertEqual(r["code"], "E_PROBE_FAILED")
        self.assertEqual(r["probe_code"], "E_DEPTH")


# ══════════════════════════════════════════════════════════════
# 7. 回退取树：/dev/tty 不行就退到 `uiautomator dump`
# ══════════════════════════════════════════════════════════════

#: TB-J716F 上的真实症状：rc=0，stdout 只有几字节提示，含 Killed
KILLED_TIP = "Killed\n"


class TestStdoutFallback(unittest.TestCase):

    def test_tty_ok_never_tries_stdout(self):
        """(a) tty 成功：只用 tty，attempts 一项都没有。"""
        dev = FakeDevice()
        r = _run(dev)
        self.assertTrue(r["ok"], r)
        self.assertEqual(dev.dump_ways, ["tty"], "tty 成功就不该再走回退")
        self.assertEqual(r["frame"]["way"], "tty")
        self.assertNotIn("attempts", r)

    def test_tty_bad_stdout_ok(self):
        """(b) tty 拆不开 + stdout 成功 → OK，回退恰好一次。"""
        dev = FakeDevice(dump_out="random junk" + GOOD_FRAME,
                         dump_out_stdout="UI hierchary dumped to: /dev/tty\n" + GOOD_FRAME)
        r = _run(dev)
        self.assertTrue(r["ok"], r)
        self.assertEqual(dev.dump_ways, ["tty", "stdout"])
        self.assertEqual(dev.dump_count, 2, "两条路各取一次，但只交出 stdout 那一帧")
        self.assertEqual(r["frame"]["way"], "stdout")
        self.assertEqual(r["frame"]["noise_stripped"], ["ui_hierchary_dumped"])

    def test_both_fail_is_dump_unsupported(self):
        """(c) 两条路都不行 → E_DUMP_UNSUPPORTED + attempts 两项。"""
        bad = LEAK_MARKERS[0] + GOOD_FRAME
        r = _run(FakeDevice(dump_out=bad, dump_out_stdout=bad))
        self.assertFalse(r["ok"])
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        self.assertEqual(r["attempts"], [{"way": "tty", "code": "E_FRAME_UNSPLIT"},
                                         {"way": "stdout", "code": "E_FRAME_UNSPLIT"}])
        self.assertEqual(set(r), {"ok", "code", "tool", "version", "attempts"})
        self.assertNotIn(LEAK_MARKERS[0], _dump(r))

    def test_killed_short_tip_falls_back(self):
        """(d) tty 只吐出 "Killed" 几字节 → 视作失败并回退（不能把提示当帧）。"""
        dev = FakeDevice(dump_out=KILLED_TIP, dump_out_stdout=GOOD_FRAME)
        r = _run(dev)
        self.assertTrue(r["ok"], r)
        self.assertEqual(dev.dump_ways, ["tty", "stdout"])
        self.assertEqual(r["frame"]["way"], "stdout")
        self.assertNotIn("Killed", _dump(r["probe"]))

    def test_killed_on_both_ways_is_unsupported_and_opaque(self):
        r = _run(FakeDevice(dump_out=KILLED_TIP, dump_out_stdout=KILLED_TIP))
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        self.assertEqual([a["way"] for a in r["attempts"]], ["tty", "stdout"])
        self.assertNotIn("Killed", _dump(r))

    def test_fallback_argv_has_no_path_argument(self):
        """回退命令必须是 `uiautomator dump`（不带路径），不写任何文件。"""
        dev = FakeDevice(dump_out="junk", dump_out_stdout=GOOD_FRAME)
        _run(dev)
        stdout_call = [c for c in dev.dump_calls() if c[-1] != "/dev/tty"]
        self.assertEqual(len(stdout_call), 1)
        self.assertEqual(stdout_call[0][3:], ("exec-out", "uiautomator", "dump"))
        for argv in dev.calls:
            self.assertIn(tuple(argv), cap._ALLOWED)

    def test_fallback_stops_after_first_good_frame(self):
        """一轮只交出一帧：回退拿到帧之后不再有第二次 dump。"""
        dev = FakeDevice(dump_out="junk", dump_out_stdout=GOOD_FRAME)
        _run(dev)
        self.assertEqual(dev.dump_count, 2)
        self.assertEqual(dev.kinds().count("dump"), 2)

    def test_hard_failure_does_not_fall_back(self):
        """tty 那条命令本身失败（rc!=0）是设备问题，直接报，不拿回退掩盖。"""
        dev = FakeDevice(dump_rc=1, dump_out="")
        r = _run(dev)
        self.assertEqual(r["code"], "E_DUMP_FAILED")
        self.assertEqual(dev.dump_ways, ["tty"], "命令失败就不该再试第二条路")

    def test_fallback_frame_is_still_noise_strict(self):
        """回退路出现**新的**非固定提示 → 照样 E_FRAME_UNSPLIT，不许放行。"""
        dev = FakeDevice(dump_out="junk",
                         dump_out_stdout="UI hierchary dumped to: /data/local/tmp/x.xml\n"
                                         + GOOD_FRAME)
        r = _run(dev)
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        self.assertEqual(r["attempts"][1], {"way": "stdout", "code": "E_FRAME_UNSPLIT"})


# ══════════════════════════════════════════════════════════════
# 8. `--serial`：白名单按实际序列号动态生效
# ══════════════════════════════════════════════════════════════

TB_SERIAL = "TBJ716F0A1B2"


class TestSerialOption(unittest.TestCase):

    def test_default_serial_when_omitted(self):
        dev = FakeDevice()
        r = _run(dev)
        self.assertEqual(r["device"], cap.DEVICE_SERIAL)
        self.assertEqual(dev.calls[0][1:3], ("-s", cap.DEVICE_SERIAL))

    def test_custom_serial_is_used_everywhere(self):
        dev = FakeDevice()
        seen_allowed: List[Tuple[Tuple[str, ...], ...]] = []

        def runner(argv, timeout):
            seen_allowed.append(cap._ALLOWED)      # 采集**进行中**的白名单
            return dev(argv, timeout)

        r = cap.capture(confirm_read_thread=True, runner=runner, serial=TB_SERIAL)  # type: ignore[arg-type]
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["device"], TB_SERIAL)
        self.assertTrue(seen_allowed, "runner 一次都没被叫到")
        expected = cap._build_allowed(TB_SERIAL)
        for allowed in seen_allowed:
            self.assertEqual(allowed, expected)
        for argv in dev.calls:
            self.assertEqual(argv[1:3], ("-s", TB_SERIAL))
            self.assertIn(tuple(argv), cap._build_allowed(TB_SERIAL))

    def test_serial_whitelist_rebuilt_not_leaked(self):
        """采完之后回到默认设备：别的序列号的 argv 又被 E_ARGS 挡掉。"""
        _run(FakeDevice(), serial=TB_SERIAL)
        self.assertEqual(cap._ACTIVE_SERIAL, cap.DEVICE_SERIAL)
        with self.assertRaises(cap.CapError) as ctx:
            cap._guard([cap.ADB_PATH, "-s", TB_SERIAL, "shell", "pidof", cap.PKG_SOULMATE])
        self.assertEqual(ctx.exception.code, "E_ARGS")

    def test_illegal_serial_is_args_and_runs_nothing(self):
        """(e) `--serial` 非法 → E_ARGS，且一条命令都没跑。"""
        for bad in ("", "abc", "AB", "A" * 21, "TB-716F", "TB 716F", "../x; rm -rf",
                    "TBJ716F\n", cap.DEVICE_SERIAL + " -e"):
            with self.subTest(serial=bad):
                dev = FakeDevice()
                r = _run(dev, serial=bad)
                self.assertEqual(r["code"], "E_ARGS")
                self.assertEqual(dev.calls, [], "非法序列号不该跑任何命令")

    def test_wrong_serial_argv_is_guarded_out(self):
        """(f) 用自定义 serial 时，别的序列号的 argv 仍被 E_ARGS 拒绝。"""
        dev = FakeDevice()
        rejected: List[str] = []
        probes = [
            [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "pidof", cap.PKG_SOULMATE],
            [cap.ADB_PATH, "-s", "OTHERDEVICE1", "exec-out", "uiautomator", "dump"],
            [cap.ADB_PATH, "-s", TB_SERIAL, "shell", "am", "start", "-n", "x/y"],
        ]

        def runner(argv, timeout):
            if not rejected:                        # 采集**进行中**用白名单试错
                for probe in probes:
                    try:
                        cap._guard(probe)
                    except cap.CapError as e:
                        rejected.append(e.code)
            return dev(argv, timeout)

        r = cap.capture(confirm_read_thread=True, runner=runner, serial=TB_SERIAL)  # type: ignore[arg-type]
        self.assertTrue(r["ok"], r)
        self.assertEqual(rejected, ["E_ARGS"] * 3, "自定义 serial 下别的设备号必须被挡")

    def test_cli_accepts_serial(self):
        text = cap._build_parser().format_help()
        self.assertIn("--serial", text)
        self.assertEqual(cap._build_parser().parse_args([]).serial, cap.DEVICE_SERIAL)
        self.assertEqual(cap._build_parser().parse_args(["--serial", TB_SERIAL]).serial,
                         TB_SERIAL)

    def test_cli_illegal_serial_returns_args_payload(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = cap.main(["--confirm-read-thread", "--serial", "x"])
        payload = json.loads(buf.getvalue())
        self.assertEqual(code, 1)
        self.assertEqual(payload["code"], "E_ARGS")


# ══════════════════════════════════════════════════════════════
# 9. 失败体不含任何 adb 原文
# ══════════════════════════════════════════════════════════════

class TestNoLeak(unittest.TestCase):

    def test_failures_are_opaque(self):
        cases = {
            "E_FOREGROUND_NOT_IVY": FakeDevice(foreground=FG_OTHER),
            "E_SOULMATE_PROCESS": FakeDevice(pidof_rc=0, pidof_out=b"999\n"),
            "E_SOULMATE_SERVICE": FakeDevice(services=SOUL_SERVICE),
            "E_DUMP_UNSUPPORTED": FakeDevice(dump_out=LEAK_MARKERS[0] + GOOD_FRAME),
        }
        for want, dev in cases.items():
            with self.subTest(want=want):
                r = _run(dev)
                self.assertEqual(r["code"], want)
                extra = {"attempts"} if want == "E_DUMP_UNSUPPORTED" else set()
                self.assertEqual(set(r) - extra, {"ok", "code", "tool", "version"},
                                 "失败体只允许这四个键（外加固定形状的 attempts）")
                text = _dump(r)
                for marker in LEAK_MARKERS:
                    self.assertNotIn(marker, text)

    def test_attempts_has_no_output_fragment_or_length(self):
        """attempts 只准有 way + 固定码，连长度都不给。"""
        r = _run(FakeDevice(dump_out="" + LEAK_MARKERS[3]))
        self.assertEqual(r["code"], "E_DUMP_UNSUPPORTED")
        for item in r["attempts"]:
            self.assertEqual(set(item), {"way", "code"})
            self.assertRegex(item["code"], r"\AE_[A-Z_]+\Z")
            self.assertIn(item["way"], ("tty", "stdout"))
            self.assertNotIsInstance(item["code"], int)

    def test_error_codes_are_screaming_snake(self):
        codes = {
            "E_CONFIRM_REQUIRED", "E_ARGS", "E_TIMEOUT", "E_ADB_MISSING",
            "E_DEVICE_UNKNOWN", "E_FOREGROUND_UNKNOWN", "E_FOREGROUND_NOT_IVY",
            "E_SOULMATE_PROCESS", "E_SOULMATE_SERVICE", "E_SERVICE_UNKNOWN",
            "E_DUMP_FAILED", "E_FRAME_EMPTY", "E_FRAME_ENCODING",
            "E_FRAME_TOO_LARGE", "E_FRAME_UNSPLIT", "E_DUMP_UNSUPPORTED",
            "E_PROBE_FAILED", "E_NO_IVY_NODES", "E_INTERNAL",
        }
        for c in codes | set(cap._POST_CODES.values()):
            with self.subTest(code=c):
                self.assertRegex(c, r"\AE_[A-Z_]+\Z")

    def test_stderr_never_forwarded(self):
        """runner 回了一大段 stderr，输出里也不该有任何痕迹。"""
        dev = FakeDevice()

        def runner(argv, timeout):
            rc, out, _ = dev.__call__(argv, timeout)
            return rc, out, (LEAK_MARKERS[0] + "\n").encode()
        r = cap.capture(confirm_read_thread=True, runner=runner)  # type: ignore[arg-type]
        self.assertTrue(r["ok"])
        for marker in LEAK_MARKERS:
            self.assertNotIn(marker, _dump(r))


# ══════════════════════════════════════════════════════════════
# 7. 硬边界：常量、白名单、进程唯一出口
# ══════════════════════════════════════════════════════════════

class TestHardBoundary(unittest.TestCase):

    SRC_PATH = os.path.join(HERE, "ivy_frame_capture.py")

    def setUp(self):
        import io as _io
        with _io.open(self.SRC_PATH, encoding="utf-8") as f:
            self.src = f.read()
        self.tree = ast.parse(self.src, filename=self.SRC_PATH)

    def test_pinned_constants(self):
        self.assertEqual(cap.DEVICE_SERIAL, "PLACEHOLDER01")
        self.assertIsNotNone(cap._SERIAL_RE.match(cap.DEVICE_SERIAL),
                             "默认值必须是合法形状的占位符，否则默认路径不可用")
        self.assertIsNone(cap._SERIAL_RE.match("not-a-serial"))
        self.assertEqual(cap.ADB_PATH, r"C:\love-agent\platform-tools\adb.exe")
        self.assertEqual(cap.PKG_IVY, "com.wepie.ivy")
        self.assertEqual(cap.PKG_SOULMATE, "com.love.soulmate")

    def test_guard_rejects_other_devices_and_verbs(self):
        bad = [
            [cap.ADB_PATH, "-s", "OTHERDEVICE", "shell", "dumpsys", "activity", "activities"],
            [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "am", "start", "-n", "x/y"],
            [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "input", "tap", "1", "2"],
            [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "uiautomator", "dump", "/sdcard/a.xml"],
            [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "exec-out", "uiautomator", "dump", "/sdcard/a.xml"],
            ["adb", "shell", "pidof", "com.love.soulmate"],
            [],
        ]
        for argv in bad:
            with self.subTest(argv=argv):
                with self.assertRaises(cap.CapError) as ctx:
                    cap._guard(argv)
                self.assertEqual(ctx.exception.code, "E_ARGS")

    def test_guard_allows_the_whitelisted_five(self):
        for argv in ([cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "dumpsys", "activity",
                      "activities"],
                     [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "pidof",
                      cap.PKG_SOULMATE],
                     [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "shell", "dumpsys", "activity",
                      "services", cap.PKG_SOULMATE],
                     [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "exec-out", "uiautomator",
                      "dump", "/dev/tty"],
                     [cap.ADB_PATH, "-s", cap.DEVICE_SERIAL, "exec-out", "uiautomator",
                      "dump"]):
            cap._guard(argv)               # 不抛即通过

    def test_whitelist_has_no_write_or_screenshot_verbs(self):
        """回退路径只加了一条 `uiautomator dump`：没有 screencap / input / am / monkey。"""
        self.assertEqual(len(cap._ALLOWED), 5)
        for argv in cap._ALLOWED:
            for verb in ("screencap", "input", "am", "monkey", "pm", "sendevent"):
                self.assertNotIn(verb, argv)
            self.assertEqual(argv[0], cap.ADB_PATH)

    def test_guard_rejects_runner_before_it_runs(self):
        """白名单外的 argv 必须在进 runner 之前就被挡掉。"""
        seen: List[Sequence[str]] = []

        def runner(argv, timeout):
            seen.append(argv)
            return 0, b"", b""
        with self.assertRaises(cap.CapError):
            cap._call(runner, ["cmd", "/c", "calc"], 1.0)  # type: ignore[arg-type]
        self.assertEqual(seen, [])

    def test_single_process_entry_point(self):
        """`subprocess` 只允许在 `_real_runner` 里出现一次，且只调 run。"""
        funcs: Dict[str, ast.AST] = {n.name: n for n in ast.walk(self.tree)
                                     if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))}
        self.assertIn("_real_runner", funcs)
        sites = []
        for call in _calls(self.tree):
            if _root(call) == "subprocess":
                sites.append((_enclosing(self.tree, call), _name(call)))
        self.assertEqual(sites, [("_real_runner", "run")], sites)

    def test_no_network_or_file_write(self):
        allowed_imports = {"__future__", "argparse", "json", "os", "re", "subprocess",
                           "sys", "typing", "ivy_hierarchy_probe"}
        banned_modules = {"socket", "urllib", "http", "requests", "shutil", "pathlib",
                          "tempfile", "xmlrpc", "ftplib", "smtplib"}
        for node in ast.walk(self.tree):
            if isinstance(node, ast.Import):
                for a in node.names:
                    root = a.name.split(".")[0]
                    self.assertIn(root, allowed_imports, a.name)
                    self.assertNotIn(root, banned_modules, a.name)
            elif isinstance(node, ast.ImportFrom):
                self.assertEqual(node.level, 0, "不许相对 import")
                root = (node.module or "").split(".")[0]
                self.assertIn(root, allowed_imports, node.module or "")
                self.assertNotIn(root, banned_modules, node.module or "")
        # 裸内建调用才是危险信号；`sys.stdout.write` 这种带根的调用不算写文件
        for call in _calls(self.tree):
            root = _root(call)
            name = _name(call)
            if root == "":
                self.assertNotIn(name, {"open", "exec", "eval", "compile",
                                        "__import__", "input", "breakpoint"}, name)
            else:
                self.assertNotIn(root, banned_modules, f"{root}.{name}()")

    def test_no_external_override_of_pins(self):
        """adb 路径不能从 argv 或环境变量取；`--serial` 是唯一的设备开关。"""
        for call in _calls(self.tree):
            self.assertNotIn(_name(call), {"getenv", "getenvb", "environ", "system",
                                           "popen", "spawn", "fork", "remove",
                                           "unlink", "makedirs", "mkdir"},
                             _name(call))
        opts = [a.dest for a in cap._build_parser()._actions]
        for banned in ("adb", "adb_path", "device", "devices", "xml", "out"):
            self.assertNotIn(banned, opts)
        self.assertIn("serial", opts)
        self.assertEqual(cap._build_parser().parse_args([]).serial, cap.DEVICE_SERIAL)

    def test_writes_no_files(self):
        before = set(os.listdir(HERE))
        _run(FakeDevice())
        self.assertEqual(set(os.listdir(HERE)), before)

    def test_sys_attrs_limited(self):
        allowed = {"stdout", "path", "exit", "argv"}
        for node in ast.walk(self.tree):
            if (isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name)
                    and node.value.id == "sys"):
                self.assertIn(node.attr, allowed, node.attr)

    def test_argv_has_no_adb_or_serial_literals_besides_pins(self):
        """除了常量的定义处（和文档字符串），代码里不该再冒出 adb.exe / 序列号。"""
        docstrings = set()
        for node in ast.walk(self.tree):
            if isinstance(node, ast.Expr) and isinstance(node.value, ast.Constant) \
                    and isinstance(node.value.value, str):
                docstrings.add(id(node.value))
        hits = [n.value for n in ast.walk(self.tree)
                if isinstance(n, ast.Constant) and isinstance(n.value, str)
                and id(n) not in docstrings
                and n.value in (cap.ADB_PATH, cap.DEVICE_SERIAL)]
        self.assertEqual(len(hits), 2, hits)
        self.assertEqual(sorted(hits), sorted([cap.ADB_PATH, cap.DEVICE_SERIAL]))

def _calls(tree: ast.AST) -> List[ast.Call]:
    return [n for n in ast.walk(tree) if isinstance(n, ast.Call)]


def _name(call: ast.Call) -> str:
    f = call.func
    if isinstance(f, ast.Attribute):
        return f.attr
    return getattr(f, "id", "")


def _root(call: ast.Call) -> str:
    f = call.func
    while isinstance(f, ast.Attribute):
        f = f.value
    return f.id if isinstance(f, ast.Name) else ""


def _enclosing(tree: ast.AST, needle: ast.AST) -> str:
    """找出 needle 节点所在的最内层函数名。"""
    best = ""
    best_size = None
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            for sub in ast.walk(node):
                if sub is needle:
                    size = len(list(ast.walk(node)))
                    if best_size is None or size < best_size:
                        best, best_size = node.name, size
                    break
    return best


# ══════════════════════════════════════════════════════════════
# 8. 「一次取树」这条最硬的线：遍历所有失败剧本
# ══════════════════════════════════════════════════════════════

class TestDumpAtMostOnce(unittest.TestCase):

    def test_every_failure_mode_dumps_at_most_twice(self):
        """取树至多两条路（tty + 回退），且只有 tty 失败时才走第二条。"""
        devs = [
            FakeDevice(foreground=FG_OTHER),
            FakeDevice(pidof_rc=0, pidof_out=b"1\n"),
            FakeDevice(services=SOUL_SERVICE),
            FakeDevice(dump_out="garbage" + GOOD_FRAME),
            FakeDevice(dump_out=GOOD_FRAME + GOOD_FRAME),
            FakeDevice(dump_out=""),
            FakeDevice(dump_out=GOOD_FRAME, dump_after=FG_OTHER),
            FakeDevice(),
        ]
        for dev in devs:
            with self.subTest(dev=dev.kinds()):
                _run(dev)
                self.assertLessEqual(dev.dump_count, 2)
                self.assertLessEqual(len(dev.dump_ways), 2)
                self.assertEqual(len(dev.dump_ways), len(set(dev.dump_ways)),
                                 "同一路不该重复取")

    def test_tty_success_dumps_exactly_once(self):
        dev = FakeDevice()
        _run(dev)
        self.assertEqual(dev.dump_count, 1)

    def test_precheck_failures_never_reach_the_dump(self):
        for dev in (FakeDevice(foreground=FG_OTHER),
                    FakeDevice(pidof_rc=0, pidof_out=b"1\n"),
                    FakeDevice(services=SOUL_SERVICE)):
            with self.subTest(dev=dev.kinds()):
                _run(dev)
                self.assertEqual(dev.dump_count, 0)

    def test_no_write_verbs_in_any_argv(self):
        for dump_out, stdout_out in ((GOOD_FRAME, GOOD_FRAME),
                                     ("junk", GOOD_FRAME),
                                     ("junk", "junk")):
            dev = FakeDevice(dump_out=dump_out, dump_out_stdout=stdout_out)
            _run(dev)
            for argv in dev.calls:
                with self.subTest(argv=argv):
                    for verb in ("am", "input", "sendevent", "settings", "monkey",
                                 "pm", "screencap", "uiautomator dump /sdcard"):
                        self.assertNotIn(verb, argv)
                    self.assertNotIn("/sdcard", argv)
                    self.assertNotIn("/data/local/tmp", argv)


if __name__ == "__main__":
    unittest.main(verbosity=2)
