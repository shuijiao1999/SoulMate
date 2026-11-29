#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
`ivy_hierarchy_probe.py` 的测试 —— **全部输入都是合成数据**。

⚠️ 这个文件里出现的每一个昵称、手机号、自我介绍、学校名都是编的，
   不对应任何真实用户；也**不会**去读真实会话、真实 dump、真机、网络。
   唯一的目的是证明：工具的输出里不含正文/人名。

跑法：
    python scripts/test_ivy_hierarchy_probe.py          # unittest 风格自检
    python -m unittest scripts.test_ivy_hierarchy_probe # 同样可以（若 scripts 是包）
    python scripts/test_ivy_hierarchy_probe.py -v       # 详细

覆盖的红线：
  · 正文（text）与描述（content-desc）**一字不出**，只留布尔
  · 白名单外的属性（clickable / hint / password / index / long-clickable …）一个不出
  · 别的 App 的元素连同整棵子树剪掉，且计数正确
  · rid / class 语法不合格的，宁可丢掉也不输出
  · 输入上限（大小 / 深度 / 节点数）触发就整体拒绝，不给半截结果
  · DOCTYPE / ENTITY / 截断 / 空 / 非 UTF-8 / 非 hierarchy 根 → 固定错误码
  · 错误码里不含任何输入片段
"""

from __future__ import annotations

import ast
import contextlib
import io
import json
import os
import re
import sys
import types
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import ivy_hierarchy_probe as probe_mod          # noqa: E402
from ivy_hierarchy_probe import probe            # noqa: E402

# ══════════════════════════════════════════════════════════════
# 合成素材：敏感串都用**明显造假**的值，方便 assertSubstring 反查
# ══════════════════════════════════════════════════════════════

FAKE_NAME = "测试昵称甲"
FAKE_PHONE = "13800138000"
FAKE_WECHAT = "fake_wechat_id_zzz"
FAKE_ABOUT = "这是一段编的自我介绍，里面故意放了假邮箱 test@example.invalid"
FAKE_DESC = "头像描述也必须是假的"
FAKE_SCHOOL = "测试大学"
FAKE_SENDER = "测试发送者乙"

SENSITIVE = [FAKE_NAME, FAKE_PHONE, FAKE_WECHAT, FAKE_ABOUT, FAKE_DESC,
             FAKE_SCHOOL, FAKE_SENDER, "test@example.invalid"]

#: 工具输出里**允许**出现的全部键（多一个都算越界）
ALLOWED_KEYS = {
    "path", "depth", "rid", "class", "bounds", "center", "size", "norm",
    "text_nonempty", "desc_nonempty",
}

#: 绝对不允许出现在输出体检里的属性名 / 键名
FORBIDDEN_ATTRS = [
    "clickable", "long-clickable", "focusable", "scrollable", "selected",
    "checked", "enabled", "password", "hint", "index", "nid",
    "content-desc", "package",
]


def _node(cls="android.widget.TextView", rid="", text="", desc="",
          pkg="com.wepie.ivy", bounds="[0,0][100,100]", extra="", children=""):
    """拼一个 <node/>。extra 用来塞「不该被输出」的属性。"""
    attrs = [
        f'index="0"',
        f'text="{text}"',
        f'resource-id="{rid}"',
        f'class="{cls}"',
        f'package="{pkg}"',
        f'content-desc="{desc}"',
        'checkable="false"',
        'checked="false"',
        'clickable="true"',
        'enabled="true"',
        'focusable="false"',
        'focused="false"',
        'scrollable="false"',
        'long-clickable="false"',
        'password="false"',
        'selected="false"',
        f'bounds="{bounds}"',
    ]
    if extra:
        attrs.append(extra)
    return f'<node {" ".join(attrs)}>{children}</node>'


def _doc(*body: str) -> str:
    return ('<?xml version="1.0" encoding="UTF-8" standalone="yes" ?>\n'
            '<hierarchy rotation="0">\n' + "\n".join(body) + "\n</hierarchy>\n")


def _dump(result) -> str:
    return json.dumps(result, ensure_ascii=False, sort_keys=True)


def _walk(tree):
    for rec in tree:
        yield rec


# ---------- AST 小工具（给「工具自身边界」那组测试用）----------

def ast_walk_imports(tree):
    """收集所有 import 的模块名（`import a.b` / `from a.b import c` 都归一成 a.b）。"""
    import ast
    out = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            out.extend(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            if node.level:      # 相对 import 不允许出现
                out.append("." + (node.module or ""))
            else:
                out.append(node.module or "")
    return out


def ast_walk_calls(tree):
    import ast
    return [n for n in ast.walk(tree) if isinstance(n, ast.Call)]


def _call_name(call) -> str:
    """取调用的最后一段名字：`foo.bar()` → `bar`，`bar()` → `bar`。"""
    import ast
    f = call.func
    if isinstance(f, ast.Attribute):
        return f.attr
    if isinstance(f, ast.Name):
        return f.id
    return ""


def _call_root(call) -> str:
    """取调用链最左的根：`subprocess.run()` → `subprocess`。"""
    import ast
    f = call.func
    while isinstance(f, ast.Attribute):
        f = f.value
    return f.id if isinstance(f, ast.Name) else ""


# ══════════════════════════════════════════════════════════════
# 1. 功能正确性
# ══════════════════════════════════════════════════════════════

class TestStructure(unittest.TestCase):
    """骨架该有的东西都在：rid / class / 层级 / 位置。"""

    def setUp(self):
        self.xml = _doc(
            _node(cls="android.widget.FrameLayout", bounds="[0,0][1080,2340]",
                  children=(
                      _node(cls="androidx.recyclerview.widget.RecyclerView",
                            rid="com.wepie.ivy:id/moment_rv",
                            bounds="[0,200][1080,1900]",
                            children=(
                                _node(rid="com.wepie.ivy:id/nickname", text=FAKE_NAME,
                                      bounds="[40,300][400,360]")
                                + _node(rid="com.wepie.ivy:id/age_and_school",
                                        text="25岁 · " + FAKE_SCHOOL,
                                        bounds="[40,370][600,420]")
                                + _node(rid="com.wepie.ivy:id/content", text=FAKE_ABOUT,
                                        desc=FAKE_DESC, bounds="[40,430][900,520]")
                            )),
                  )),
        )
        self.result = probe(self.xml, screen=(1080, 2340))

    def test_ok(self):
        self.assertTrue(self.result["ok"], self.result)
        self.assertEqual(self.result["code"], "OK")

    def test_rid_uses_short_name(self):
        """"com.wepie.ivy:id/moment_rv" → "moment_rv"（与 Kotlin ridOf 一致）"""
        rids = [r["rid"] for r in _walk(self.result["tree"])]
        self.assertIn("moment_rv", rids)
        self.assertIn("nickname", rids)
        self.assertNotIn(None, [r for r in rids if r is not None])

    def test_class_is_short_name(self):
        classes = {r["class"] for r in _walk(self.result["tree"])}
        self.assertIn("RecyclerView", classes)
        self.assertIn("TextView", classes)
        self.assertIn("FrameLayout", classes)

    def test_depth_and_path(self):
        tree = self.result["tree"]
        self.assertEqual([r["depth"] for r in tree], [0, 1, 2, 2, 2])
        self.assertEqual([r["path"] for r in tree],
                         ["0", "0.0", "0.0.0", "0.0.1", "0.0.2"])

    def test_document_order_preserved(self):
        """先序 = 文档顺序：父在子前，兄弟按 XML 里的先后。"""
        rids = [r["rid"] for r in self.result["tree"]]
        self.assertEqual(rids, [None, "moment_rv", "nickname", "age_and_school", "content"])

    def test_bounds_center_size_norm(self):
        rv = next(r for r in self.result["tree"] if r["rid"] == "moment_rv")
        self.assertEqual(rv["bounds"], [0, 200, 1080, 1900])
        self.assertEqual(rv["center"], [540, 1050])
        self.assertEqual(rv["size"], [1080, 1700])
        self.assertEqual(rv["norm"], [0.5, 0.449])

    def test_norm_absent_without_screen(self):
        r = probe(self.xml)
        self.assertTrue(r["ok"])
        self.assertNotIn("norm", r["tree"][0])

    def test_nonempty_flags(self):
        content = next(r for r in self.result["tree"] if r["rid"] == "content")
        self.assertIs(content["text_nonempty"], True)
        self.assertIs(content["desc_nonempty"], True)
        frame = self.result["tree"][0]
        self.assertIs(frame["text_nonempty"], False)
        self.assertIs(frame["desc_nonempty"], False)

    def test_stats(self):
        s = self.result["stats"]
        self.assertEqual(s["nodes_kept"], 5)
        self.assertEqual(s["nodes_skipped"], 0)
        self.assertEqual(s["depth_max"], 2)
        self.assertEqual(s["rid_rejected"], 0)


# ══════════════════════════════════════════════════════════════
# 2. ★ 红线：正文 / 人名 / 描述一个字都不能漏
# ══════════════════════════════════════════════════════════════

class TestNoLeak(unittest.TestCase):

    def setUp(self):
        self.xml = _doc(
            _node(rid="com.wepie.ivy:id/nickname", text=FAKE_NAME,
                  desc=FAKE_DESC, bounds="[0,0][100,100]",
                  children=(
                      _node(rid="com.wepie.ivy:id/content", text=FAKE_ABOUT,
                            bounds="[0,100][100,200]",
                            children=_node(rid="com.wepie.ivy:id/comment_content_text",
                                           text=FAKE_PHONE + " " + FAKE_WECHAT,
                                           bounds="[0,200][100,300]"))
                      + _node(cls="android.widget.EditText", rid="com.wepie.ivy:id/edit_content",
                              text=FAKE_SENDER, bounds="[0,300][100,400]")
                  )),
        )
        self.result = probe(self.xml, screen=(1080, 2340))
        self.text = _dump(self.result)

    def test_sensitive_strings_absent(self):
        for s in SENSITIVE:
            self.assertNotIn(s, self.text, f"输出里泄漏了：{s}")

    def test_no_text_or_desc_values_at_all(self):
        """不只是这几个串 —— 输出里不该有任何字符串化的用户内容字段。"""
        self.assertNotIn('"text":', self.text)
        self.assertNotIn('"content-desc":', self.text)
        self.assertNotIn("text=", self.text)

    def test_only_allowed_keys(self):
        for rec in _walk(self.result["tree"]):
            extra = set(rec) - ALLOWED_KEYS
            self.assertFalse(extra, f"出现白名单外的键：{extra}")

    def test_forbidden_attrs_absent(self):
        for attr in FORBIDDEN_ATTRS:
            self.assertNotIn(attr, self.text, f"泄漏了属性：{attr}")

    def test_no_package_echo(self):
        """包名只作为「判定条件」，不挂在每个节点上（省得输出里到处是包名）。"""
        for rec in _walk(self.result["tree"]):
            self.assertNotIn("package", rec)

    def test_no_input_byte_count(self):
        """
        ★ 2026-11-28 收紧：不再输出 `input_bytes`。

        总字节数是个「总量」——正文越长它越大，等于间接暴露了文本的总体长度，
        比单个字段的布尔更容易被拿去做旁路推断。统计里只留**结构**层面的计数。
        """
        self.assertNotIn("input_bytes", self.text)
        self.assertNotIn("input_bytes", self.result["stats"])
        # 统计里也不许有别的「大小类」字段兜底
        for key in self.result["stats"]:
            with self.subTest(key=key):
                self.assertNotIn(key, {"input_bytes", "bytes", "size", "length"})

    def test_stats_keys_whitelisted(self):
        self.assertEqual(
            set(self.result["stats"]),
            {"nodes_seen", "nodes_kept", "nodes_skipped", "depth_max",
             "rid_rejected", "class_rejected", "bounds_rejected"},
        )

    def test_booleans_not_lengths(self):
        """text_nonempty 只能是 True/False，不能顺手带长度（长度也是信息）。"""
        for rec in _walk(self.result["tree"]):
            self.assertIsInstance(rec["text_nonempty"], bool)
            self.assertIsInstance(rec["desc_nonempty"], bool)

    def test_garbage_attrs_from_split_mode_not_echoed(self):
        """`uiautomator dump --windows` / 国产 ROM 爱塞的杂项属性一律不输出。"""
        xml = _doc(_node(extra='nid="1234567890" hint="请输入手机号" '
                               'tag="fa_ke_tag" mpackage="com.evil.app"'))
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        out = _dump(r)
        for bad in ("nid", "1234567890", "hint", "请输入手机号", "fa_ke_tag",
                    "mpackage", "com.evil.app"):
            self.assertNotIn(bad, out)


# ══════════════════════════════════════════════════════════════
# 3. 不是青藤的节点：整枝跳过（★ 只认显式 package=com.wepie.ivy，不继承）
# ══════════════════════════════════════════════════════════════

class TestForeignPackage(unittest.TestCase):

    def test_foreign_subtree_dropped_with_children(self):
        xml = _doc(
            _node(rid="com.wepie.ivy:id/moment_rv", bounds="[0,0][100,100]", children=(
                _node(cls="android.widget.Button", rid="btn_ok", text="允许",
                      pkg="com.android.systemui", bounds="[0,0][10,10]", children=(
                          # 外包子树里塞一个看着像青藤的 rid，也不许漏
                          _node(rid="com.wepie.ivy:id/nickname", text=FAKE_NAME,
                                pkg="com.android.systemui", bounds="[0,0][5,5]"),
                      ))
                + _node(rid="com.wepie.ivy:id/nickname", text=FAKE_NAME,
                        bounds="[0,0][10,10]")
            )),
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        # 只有 moment_rv + 一个后缀 nickname
        self.assertEqual(r["stats"]["nodes_kept"], 2)
        self.assertEqual(r["stats"]["nodes_skipped"], 1)   # 只数被剪的那个顶节点
        rids = [x["rid"] for x in r["tree"]]
        self.assertEqual(rids, ["moment_rv", "nickname"])
        out = _dump(r)
        self.assertNotIn("btn_ok", out)
        self.assertNotIn("systemui", out)
        self.assertNotIn(FAKE_NAME, out)   # 外包子树里的昵称也不能漏

    def test_sibling_numbering_skips_pruned(self):
        """跳过中间一个外包装节点后，path 的兄弟序号要按**保留下来的**算。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/root_like", children=(
                _node(rid="com.wepie.ivy:id/first")
                + _node(rid="com.wepie.ivy:id/foreign", pkg="com.other.app")
                + _node(rid="com.wepie.ivy:id/third")
            )),
        )
        r = probe(xml)
        paths = [(x["rid"], x["path"]) for x in r["tree"]]
        self.assertEqual(paths, [("root_like", "0"), ("first", "0.0"), ("third", "0.1")])

    def test_missing_package_is_skipped_not_inherited(self):
        """
        ★ 2026-11-28 收紧：缺 `package` 的节点**不再继承**父节点包名，整枝跳过。

        旧行为会把它当成青藤的节点读进来 —— 而「没声明包名的子树」恰恰是来源最不确定的
        部分。宁可少这一支，也不猜。
        """
        xml = _doc(
            _node(rid="com.wepie.ivy:id/parent", pkg="com.wepie.ivy", children=(
                '<node index="0" text="' + FAKE_NAME + '" '
                'resource-id="com.wepie.ivy:id/child_inner" '
                'class="android.view.View" bounds="[0,0][10,10]" />'
            )),
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual([x["rid"] for x in r["tree"]], ["parent"])
        self.assertEqual(r["stats"]["nodes_skipped"], 1)
        self.assertNotIn("child_inner", _dump(r))
        self.assertNotIn(FAKE_NAME, _dump(r))

    def test_missing_package_subtree_not_expanded(self):
        """缺包名的节点不光它自己跳过，**它下面**的青藤节点也不许被翻出来。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/parent", children=(
                '<node index="0" text="" class="android.widget.FrameLayout" bounds="[0,0][10,10]">'
                + _node(rid="com.wepie.ivy:id/deep_nickname", text=FAKE_NAME,
                        bounds="[0,0][5,5]")
                + '</node>'
            )),
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual([x["rid"] for x in r["tree"]], ["parent"])
        self.assertNotIn("deep_nickname", _dump(r))
        self.assertNotIn(FAKE_NAME, _dump(r))

    def test_empty_package_attr_is_skipped(self):
        """`package=""` 跟缺属性等价 —— 都不是「显式声明为青藤」。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/parent", children=(
                '<node index="0" text="" resource-id="com.wepie.ivy:id/blank_pkg" '
                'class="android.view.View" package="" bounds="[0,0][10,10]" />'
            )),
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual([x["rid"] for x in r["tree"]], ["parent"])
        self.assertEqual(r["stats"]["nodes_skipped"], 1)
        self.assertNotIn("blank_pkg", _dump(r))

    def test_package_with_whitespace_still_accepted(self):
        """`package=" com.wepie.ivy "` 手工编辑/工具输出里见过，strip 后仍算青藤。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/padded", extra='x="1"')
            .replace('package="com.wepie.ivy"', 'package="  com.wepie.ivy  "')
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual([x["rid"] for x in r["tree"]], ["padded"])

    def test_non_node_tag_skipped_whole_branch(self):
        """标签不是 `<node>` 的一律整枝跳过（`<hierarchy>` 里的 `window` / 注释等）。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/ok_first")
            + '<window index="1" package="com.wepie.ivy">'
            + _node(rid="com.wepie.ivy:id/inside_window", text=FAKE_NAME)
            + '</window>'
            + '<node index="2" text="" resource-id="com.wepie.ivy:id/ok_last" '
              'class="android.view.View" package="com.wepie.ivy" bounds="[0,0][10,10]" />'
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual([x["rid"] for x in r["tree"]], ["ok_first", "ok_last"])
        self.assertNotIn("inside_window", _dump(r))
        self.assertNotIn(FAKE_NAME, _dump(r))
        self.assertEqual(r["stats"]["nodes_skipped"], 1)

    def test_comment_inside_tree_not_counted(self):
        """注释不是元素，不该算进 seen/skipped（否则计数会骗人）。"""
        xml = _doc(
            _node(rid="com.wepie.ivy:id/with_comment", children=(
                '<!-- ' + FAKE_NAME + ' -->'
                + _node(rid="com.wepie.ivy:id/inner")
            )),
        )
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["stats"]["nodes_skipped"], 0)
        self.assertEqual([x["rid"] for x in r["tree"]], ["with_comment", "inner"])
        self.assertNotIn(FAKE_NAME, _dump(r))

    def test_root_level_missing_package_prunes_everything(self):
        """根子节点连 package 都没有 → 一律当外部元素，输出空树（宁可空，不可漏）。"""
        xml = _doc('<node index="0" text="' + FAKE_NAME + '" class="android.widget.TextView" '
                   'bounds="[0,0][10,10]" />')
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["tree"], [])
        self.assertNotIn(FAKE_NAME, _dump(r))


# ══════════════════════════════════════════════════════════════
# 4. rid / class 语法白名单
# ══════════════════════════════════════════════════════════════

class TestRidWhitelist(unittest.TestCase):

    def _rid_of(self, raw):
        xml = _doc(_node(rid=raw))
        r = probe(xml)
        self.assertTrue(r["ok"], r)
        return r, r["tree"][0]["rid"] if r["tree"] else None

    def test_accepts_lowercase_snake(self):
        for raw in ("com.wepie.ivy:id/moment_rv", "moment_rv", "a", "a1_b2",
                    "com.wepie.ivy:id/nickname_tv", "id/photo2", ":id/tag_tv"):
            with self.subTest(raw=raw):
                _, rid = self._rid_of(raw)
                self.assertIsNotNone(rid, raw)

    def test_rejects_uppercase(self):
        for raw in ("moment_RV", "MomentRv", "com.wepie.ivy:id/Moment_Rv"):
            with self.subTest(raw=raw):
                r, rid = self._rid_of(raw)
                self.assertIsNone(rid)
                self.assertEqual(r["stats"]["rid_rejected"], 1)

    def test_rejects_bad_chars(self):
        for raw in ("moment-rv", "moment rv", "moment.rv", "moment/rv/extra",
                    "_leading", "9leading", "moment__rv", "moment$rv"):
            with self.subTest(raw=raw):
                _, rid = self._rid_of(raw)
                self.assertIsNone(rid, raw)

    def test_rejects_too_long(self):
        self.assertIsNone(self._rid_of("a" * 41)[1])
        self.assertIsNotNone(self._rid_of("a" * 40)[1])

    def test_rejects_other_package_prefix(self):
        """别的包前缀的 rid 不能进输出（否则等于把别的 App 的控件名带出来）。"""
        for raw in ("com.android.systemui:id/status_bar", "com.tencent.mm:id/abc"):
            with self.subTest(raw=raw):
                _, rid = self._rid_of(raw)
                self.assertIsNone(rid, raw)

    def test_rid_rejected_counter(self):
        """rid 不合格的节点**还在树上**（骨架要完整），只是 rid 变 None。"""
        xml = _doc(_node(rid="BAD_RID") + _node(rid="good_rid") + _node(rid="x-y"))
        r = probe(xml)
        self.assertEqual(r["stats"]["rid_rejected"], 2)
        self.assertEqual([x["rid"] for x in r["tree"]], [None, "good_rid", None])
        self.assertEqual(len(r["tree"]), 3)


class TestClassWhitelist(unittest.TestCase):

    def test_short_names(self):
        for full, short in (
            ("android.widget.TextView", "TextView"),
            ("androidx.recyclerview.widget.RecyclerView", "RecyclerView"),
            ("android.view.View", "View"),
            ("TextView", "TextView"),
            ("android.widget.ImageView", "ImageView"),
        ):
            with self.subTest(full=full):
                r = probe(_doc(_node(cls=full)))
                self.assertEqual(r["tree"][0]["class"], short)

    def test_rejects_weird(self):
        for bad in ("android.widget.Text View", "a" * 200,
                    "android..widget.View", "1Bad.View", "android.widget.TextView;"):
            with self.subTest(bad=bad):
                r = probe(_doc(_node(cls=bad)))
                self.assertIsNone(r["tree"][0]["class"], bad)
                self.assertEqual(r["stats"]["class_rejected"], 1)

    def test_empty_class_not_counted_as_rejected(self):
        """`class=""` 就是「没有类名」，不算「不合格」—— 计到 rejected 里会让人误判。"""
        r = probe(_doc(_node(cls="")))
        self.assertIsNone(r["tree"][0]["class"])
        self.assertEqual(r["stats"]["class_rejected"], 0)

    def test_class_rejected_counter_ok(self):
        r = probe(_doc(_node(cls="android.widget.TextView")))
        self.assertEqual(r["stats"]["class_rejected"], 0)


class TestBoundsWhitelist(unittest.TestCase):

    def test_parsed(self):
        r = probe(_doc(_node(bounds="[12,34][56,78]")))
        self.assertEqual(r["tree"][0]["bounds"], [12, 34, 56, 78])

    def test_reversed_rejected(self):
        r = probe(_doc(_node(bounds="[56,78][12,34]")))
        self.assertIsNone(r["tree"][0]["bounds"])
        self.assertEqual(r["stats"]["bounds_rejected"], 1)

    def test_garbage_rejected(self):
        # 注意：样本里刻意不放能构成合法 XML 的引号/尖括号，避免把「解析失败」和
        # 「bounds 不合格」混为一谈（前者是 E_XML，后者才该是 bounds_rejected）。
        for bad in ("0,0,100,100", "[0,0]", "[0,0][100,100][1,1]",
                    "[a,b][c,d]", "[0,0][100,100", "[0,0] [100,100]",
                    "[0,0][100,100]x", "0 0 100 100"):
            with self.subTest(bad=bad):
                r = probe(_doc(_node(bounds=bad)))
                self.assertTrue(r["ok"], r)
                self.assertIsNone(r["tree"][0]["bounds"], bad)

    def test_absurd_number_rejected(self):
        r = probe(_doc(_node(bounds="[0,0][1234567,100]")))
        self.assertIsNone(r["tree"][0]["bounds"])


# ══════════════════════════════════════════════════════════════
# 5. ★ 上限与拒绝（整体拒绝，不给半截结果）
# ══════════════════════════════════════════════════════════════

class TestLimits(unittest.TestCase):

    def test_empty(self):
        for src in (b"", b"   \n\t ", "", "  \r\n "):
            with self.subTest(src=src):
                self.assertEqual(probe(src)["code"], "E_EMPTY")

    def test_not_bytes_like(self):
        for src in (None, 123, [], {}):
            with self.subTest(src=src):
                self.assertEqual(probe(src)["code"], "E_ARGS")

    def test_too_large(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        r = probe(xml, max_bytes=len(xml.encode()) - 1)
        self.assertEqual(r, {"ok": False, "code": "E_TOO_LARGE"})

    def test_exactly_at_limit_ok(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        n = len(xml.encode("utf-8"))
        self.assertTrue(probe(xml, max_bytes=n)["ok"])
        self.assertEqual(probe(xml, max_bytes=n - 1)["code"], "E_TOO_LARGE")

    def test_doctype(self):
        for head in ('<!DOCTYPE hierarchy SYSTEM "http://evil.example/x.dtd">',
                     '<!doctype hierarchy>', '<!ENTITY xxe SYSTEM "file:///etc/passwd">'):
            with self.subTest(head=head):
                xml = head + _doc(_node())
                self.assertEqual(probe(xml)["code"], "E_DOCTYPE", head[:48])

    def test_doctype_rejected_before_parse(self):
        """带 DOCTYPE 同时是畸形 XML 的，报 E_DOCTYPE 而不是 E_XML（先拦后解析）。"""
        self.assertEqual(probe('<!DOCTYPE x [<!ENTITY y "z">]><broken')["code"], "E_DOCTYPE")

    def test_billion_laughs_rejected(self):
        xml = ('<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol">'
               '<!ENTITY lol2 "&lol;&lol;&lol;">]><hierarchy>&lol2;</hierarchy>')
        self.assertEqual(probe(xml)["code"], "E_DOCTYPE")

    def test_truncated(self):
        full = _doc(_node(rid="com.wepie.ivy:id/a", children=_node(rid="com.wepie.ivy:id/b")))
        for cut in (len(full) // 2, len(full) - 5, len(full) - 20):
            with self.subTest(cut=cut):
                self.assertEqual(probe(full[:cut])["code"], "E_XML")

    def test_not_hierarchy_root(self):
        for root in ("<foo><node/></foo>", "<nodes/>", '<window><node/></window>'):
            with self.subTest(root=root):
                self.assertEqual(probe(root)["code"], "E_NOT_HIERARCHY")

    def test_bad_encoding(self):
        self.assertEqual(probe(b"<hierarchy>\xff\xfe\x00bad</hierarchy>")["code"], "E_ENCODING")

    def test_utf8_bom_ok(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        r = probe(b"\xef\xbb\xbf" + xml.encode("utf-8"))
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["tree"][0]["rid"], "a")

    def test_depth_limit(self):
        deep = _node(rid="com.wepie.ivy:id/l0")
        for i in range(1, 8):
            deep = f'<node index="0" text="" resource-id="com.wepie.ivy:id/l{i}" ' \
                   f'class="android.view.View" package="com.wepie.ivy" ' \
                   f'bounds="[0,0][10,10]">{deep}</node>'
        xml = _doc(deep)
        self.assertEqual(probe(xml, max_depth=5)["code"], "E_DEPTH")
        self.assertTrue(probe(xml, max_depth=7)["ok"])
        self.assertTrue(probe(xml, max_depth=100)["ok"])

    def test_node_limit(self):
        kids = "".join(_node(rid=f"com.wepie.ivy:id/k{i}") for i in range(10))
        xml = _doc(_node(rid="com.wepie.ivy:id/root", children=kids))
        self.assertEqual(probe(xml, max_nodes=5)["code"], "E_NODES")
        self.assertTrue(probe(xml, max_nodes=11)["ok"])
        # 边界：正好 11 个节点（1 父 + 10 子）
        self.assertEqual(probe(xml, max_nodes=10)["code"], "E_NODES")

    def test_limits_reject_whole_result(self):
        """超限时返回体里**没有** tree —— 不能给半截数据让人误以为完整。"""
        kids = "".join(_node(rid=f"com.wepie.ivy:id/k{i}") for i in range(30))
        r = probe(_doc(_node(rid="com.wepie.ivy:id/root", children=kids)), max_nodes=3)
        self.assertEqual(set(r), {"ok", "code"})
        self.assertNotIn("tree", r)

    def test_bad_limit_args(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        for kwargs in ({"max_bytes": 0}, {"max_bytes": -1}, {"max_depth": -1},
                       {"max_nodes": 0}):
            with self.subTest(kwargs=kwargs):
                self.assertEqual(probe(xml, **kwargs)["code"], "E_ARGS")

    def test_bad_screen_arg(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        for scr in ((0, 100), (100, 0), (-1, 100), ("a", "b")):
            with self.subTest(scr=scr):
                self.assertEqual(probe(xml, screen=scr)["code"], "E_ARGS")

    def test_deep_tree_no_recursion_error(self):
        """深树用迭代遍历，不会 RecursionError（也就不会把栈信息吐给调用方）。"""
        deep = '<node index="0" text="" class="android.view.View" ' \
               'package="com.wepie.ivy" bounds="[0,0][10,10]" />'
        # 包 200 层 → 根的直接子节点是 depth 0，最里面那层是 depth 200
        for _ in range(200):
            deep = '<node index="0" text="" class="android.view.View" ' \
                   'package="com.wepie.ivy" bounds="[0,0][10,10]">' + deep + "</node>"
        r = probe(_doc(deep), max_depth=500, max_nodes=5000)
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["stats"]["depth_max"], 200)
        self.assertEqual(r["stats"]["nodes_kept"], 201)
        # 默认上限（60 层）下，同一帧必须被拒，不能悄悄截断
        self.assertEqual(probe(_doc(deep))["code"], "E_DEPTH")


# ══════════════════════════════════════════════════════════════
# 6. 错误码不含输入片段
# ══════════════════════════════════════════════════════════════

class TestErrorsAreOpaque(unittest.TestCase):

    def test_error_payload_is_fixed(self):
        cases = [
            (b"", "E_EMPTY"),
            (FAKE_NAME.encode() * 100, "E_XML"),
            (b"<!DOCTYPE x><hierarchy/>", "E_DOCTYPE"),
            (b"<hierarchy><node text='" + FAKE_NAME.encode() + b"'></hierarchy>", "E_XML"),
            (b"<notahierarchy/>", "E_NOT_HIERARCHY"),
        ]
        for src, expect in cases:
            with self.subTest(expect=expect):
                r = probe(src)
                self.assertFalse(r["ok"])
                self.assertEqual(set(r), {"ok", "code"}, "错误返回体只允许 ok+code")
                self.assertEqual(r["code"], expect)
                out = _dump(r)
                self.assertNotIn(FAKE_NAME, out)
                self.assertTrue(re.match(r"\AE_[A-Z_]+\Z", r["code"]), r["code"])

    def test_internal_never_leaks(self):
        """即使内部抛了意外异常，也只回 E_INTERNAL，不带 msg/traceback。"""
        boom = types.SimpleNamespace()

        def raiser(*_a, **_k):
            raise RuntimeError("secret detail " + FAKE_NAME)

        saved = probe_mod.ET.fromstring
        probe_mod.ET.fromstring = raiser
        try:
            r = probe(_doc(_node(rid="com.wepie.ivy:id/a")))
        finally:
            probe_mod.ET.fromstring = saved
        self.assertEqual(r, {"ok": False, "code": "E_INTERNAL"})
        self.assertNotIn(FAKE_NAME, _dump(r))
        self.assertNotIn("secret", _dump(r))

    def test_no_stack_trace_on_stdout(self):
        """CLI 走完不该往 stdout 打 traceback。"""
        out, code = _run_cli(b"<hierarchy><broken/>")
        self.assertEqual(code, 1)
        self.assertNotIn("Traceback", out)
        self.assertEqual(json.loads(out), {"ok": False, "code": "E_XML"})


# ══════════════════════════════════════════════════════════════
# 7. CLI：只读 stdin、只写 stdout
# ══════════════════════════════════════════════════════════════

def _run_cli(data: bytes, argv=None):
    """在进程内跑 main()，把 stdin/stdout 换成内存对象。"""
    fake_stdin = types.SimpleNamespace(buffer=io.BytesIO(data))
    buf = io.StringIO()
    saved = sys.stdin
    sys.stdin = fake_stdin                      # type: ignore[assignment]
    try:
        with contextlib.redirect_stdout(buf):
            code = probe_mod.main(list(argv or []))
    finally:
        sys.stdin = saved
    return buf.getvalue(), code


class TestCli(unittest.TestCase):

    def test_success(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/moment_rv", text=FAKE_NAME))
        out, code = _run_cli(xml.encode(), ["--pretty"])
        self.assertEqual(code, 0)
        payload = json.loads(out)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["tree"][0]["rid"], "moment_rv")
        self.assertNotIn(FAKE_NAME, out)

    def test_show_limits_does_not_read_stdin(self):
        out, code = _run_cli(b"", ["--show-limits"])
        self.assertEqual(code, 0)
        payload = json.loads(out)
        self.assertEqual(payload["limits"]["max_bytes"], probe_mod.DEFAULT_MAX_BYTES)
        self.assertEqual(payload["limits"]["max_depth"], probe_mod.DEFAULT_MAX_DEPTH)
        self.assertEqual(payload["limits"]["max_nodes"], probe_mod.DEFAULT_MAX_NODES)

    def test_screen_flag(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a", bounds="[0,0][100,200]"))
        out, code = _run_cli(xml.encode(), ["--screen", "200x400"])
        self.assertEqual(code, 0)
        rec = json.loads(out)["tree"][0]
        self.assertEqual(rec["norm"], [0.25, 0.25])

    def test_max_bytes_flag(self):
        xml = _doc(_node(rid="com.wepie.ivy:id/a"))
        out, code = _run_cli(xml.encode(), ["--max-bytes", "10"])
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(out)["code"], "E_TOO_LARGE")

    def test_bad_screen_flag_exits_nonzero(self):
        with self.assertRaises(SystemExit) as ctx:
            with contextlib.redirect_stderr(io.StringIO()):
                probe_mod.main(["--screen", "nonsense"])
        self.assertNotEqual(ctx.exception.code, 0)

    def test_output_is_single_json_line(self):
        out, _ = _run_cli(_doc(_node(rid="com.wepie.ivy:id/a")).encode())
        self.assertEqual(len(out.strip().splitlines()), 1)
        json.loads(out)


# ══════════════════════════════════════════════════════════════
# 8. 工具自身的边界：不联网、不起进程、不读写文件
# ══════════════════════════════════════════════════════════════

class TestToolBoundary(unittest.TestCase):
    """
    用 **AST** 检查而不是字符串搜 —— 文档里会写 `adb exec-out uiautomator dump` 这种
    「用户怎么用」的示例，字符串搜会把它误判成工具自己在调 adb。AST 只看真正的代码。
    """

    SRC_PATH = os.path.join(HERE, "ivy_hierarchy_probe.py")

    def setUp(self):
        import ast
        with io.open(self.SRC_PATH, encoding="utf-8") as f:
            self.src = f.read()
        self.tree = ast.parse(self.src, filename=self.SRC_PATH)

    def test_only_stdlib_safe_imports(self):
        allowed = {"argparse", "json", "re", "sys", "typing", "__future__",
                   "xml.etree.ElementTree"}
        for node in ast_walk_imports(self.tree):
            with self.subTest(mod=node):
                self.assertIn(node, allowed, f"不该依赖 {node}")

    def test_no_process_network_or_file_calls(self):
        """真正的**调用**里不能出现起进程 / 联网 / 读写文件的 API。"""
        banned_modules = {"subprocess", "socket", "urllib", "http", "requests",
                          "shutil", "pathlib", "tempfile", "os"}
        banned_builtins = {"open", "exec", "eval", "compile", "__import__",
                           "input", "breakpoint"}
        # 这些模块的方法调用是安全的（re.compile / json.dumps 之类），
        # 只在「调用根是禁用模块」或「裸内建调用」时才判违规。
        for call in ast_walk_calls(self.tree):
            root = _call_root(call)
            name = _call_name(call)
            with self.subTest(call=f"{root}.{name}"):
                self.assertNotIn(root, banned_modules, f"不该调用 {root} 模块")
                if root == "":                  # 裸函数调用 = 内建
                    self.assertNotIn(name, banned_builtins, f"不该调用 {name}()")

    def test_no_hardcoded_adb_argv(self):
        """工具自己不带着 adb 命令（文档里的示例写在字符串/注释里，不算执行）。"""
        for call in ast_walk_calls(self.tree):
            with self.subTest(call=_call_name(call)):
                self.assertNotIn("adb", _call_root(call))

    def test_never_writes_files(self):
        """跑一次完整流程，期间工作目录里不该多出任何文件。"""
        before = set(os.listdir(HERE))
        probe(_doc(_node(rid="com.wepie.ivy:id/a", text=FAKE_ABOUT)))
        self.assertEqual(set(os.listdir(HERE)), before)

    def test_only_reads_stdin_and_writes_stdout(self):
        """CLI 里对 sys 的访问只允许 stdin / stdout / exit。"""
        allowed = {"stdin", "stdout", "exit"}
        for node in ast.walk(self.tree):
            if (isinstance(node, ast.Attribute)
                    and isinstance(node.value, ast.Name)
                    and node.value.id == "sys"):
                with self.subTest(attr=node.attr):
                    self.assertIn(node.attr, allowed, node.attr)


# ══════════════════════════════════════════════════════════════
# 9. 综合回归：一份「像真实 dump 的」合成帧
# ══════════════════════════════════════════════════════════════

def _realistic_frame() -> str:
    """按青藤村口页的骨架手搓一帧：外层 FrameLayout + RecyclerView + 若干卡片 + 底部 tab。"""
    card = (
        _node(rid="com.wepie.ivy:id/head_icon", cls="android.widget.ImageView",
              bounds="[40,300][160,420]")
        + _node(rid="com.wepie.ivy:id/nickname", text=FAKE_NAME, bounds="[180,300][500,350]")
        + _node(rid="com.wepie.ivy:id/user_other_info", text="01年 · 上海 · 同行",
                bounds="[180,360][700,400]")
        + _node(rid="com.wepie.ivy:id/content", text=FAKE_ABOUT, bounds="[40,430][1040,600]")
        + _node(rid="com.wepie.ivy:id/comment_click", cls="android.widget.LinearLayout",
                bounds="[900,620][1040,680]", children=(
                    _node(rid="com.wepie.ivy:id/comment_text", text="说点什么",
                          bounds="[920,630][1020,670]")))
        + _node(rid="com.wepie.ivy:id/gender", cls="android.widget.ImageView",
                bounds="[500,300][540,340]")
    )
    return _doc(
        _node(cls="android.widget.FrameLayout", bounds="[0,0][1080,2340]", children=(
            _node(rid="com.wepie.ivy:id/head_title", cls="android.widget.RelativeLayout",
                  bounds="[0,80][1080,200]", children=(
                      _node(rid="com.wepie.ivy:id/ivy_tab", text="村口",
                            bounds="[0,100][360,190]")
                      + _node(rid="com.wepie.ivy:id/ivy_tab", text="关注",
                              bounds="[360,100][720,190]")))
            + _node(rid="com.wepie.ivy:id/moment_rv",
                    cls="androidx.recyclerview.widget.RecyclerView",
                    bounds="[0,200][1080,2100]", children=(
                        _node(cls="android.widget.FrameLayout", bounds="[0,220][1080,700]",
                              children=card)
                        + _node(cls="android.widget.FrameLayout", bounds="[0,720][1080,1200]",
                                children=card)))
            + _node(rid="com.wepie.ivy:id/bottom_moment_tab",
                    cls="android.widget.LinearLayout", bounds="[0,2100][1080,2340]")
            # 系统悬浮层，必须被剪掉
            + _node(cls="android.widget.FrameLayout", pkg="com.android.systemui",
                    bounds="[0,0][1080,80]", children=(
                        _node(cls="android.widget.TextView", text=FAKE_SENDER,
                              pkg="com.android.systemui", bounds="[0,0][200,60]")))
        )),
    )


class TestRealisticSyntheticFrame(unittest.TestCase):

    def setUp(self):
        self.xml = _realistic_frame()
        self.result = probe(self.xml, screen=(1080, 2340))
        self.text = _dump(self.result)

    def test_ok_and_counts(self):
        r = self.result
        self.assertTrue(r["ok"], r)
        s = r["stats"]
        self.assertGreaterEqual(s["nodes_kept"], 20)
        self.assertEqual(s["nodes_skipped"], 1)
        self.assertEqual(s["rid_rejected"], 0)

    def test_no_leak(self):
        for s in SENSITIVE:
            self.assertNotIn(s, self.text, f"泄漏：{s}")

    def test_expected_rids_present(self):
        rids = {x["rid"] for x in self.result["tree"]}
        for want in ("moment_rv", "head_icon", "nickname", "user_other_info",
                     "content", "comment_click", "comment_text", "ivy_tab",
                     "bottom_moment_tab"):
            self.assertIn(want, rids, want)

    def test_tab_text_only_bool(self):
        """「村口」「关注」这两个 tab 的文案不能出现，只留 text_nonempty=True。"""
        tabs = [x for x in self.result["tree"] if x["rid"] == "ivy_tab"]
        self.assertEqual(len(tabs), 2)
        self.assertTrue(all(t["text_nonempty"] is True for t in tabs))
        self.assertNotIn("村口", self.text)
        self.assertNotIn("关注", self.text)

    def test_all_keys_whitelisted(self):
        for rec in self.result["tree"]:
            self.assertFalse(set(rec) - ALLOWED_KEYS, set(rec) - ALLOWED_KEYS)

    def test_deterministic(self):
        a = _dump(probe(self.xml, screen=(1080, 2340)))
        b = _dump(probe(self.xml, screen=(1080, 2340)))
        self.assertEqual(a, b)

    def test_flags_only_booleans_even_chinese(self):
        for rec in self.result["tree"]:
            self.assertIsInstance(rec["text_nonempty"], bool)
            self.assertIsInstance(rec["desc_nonempty"], bool)


if __name__ == "__main__":
    unittest.main(verbosity=2)
