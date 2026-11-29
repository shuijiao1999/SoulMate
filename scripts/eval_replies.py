#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
离线评估：把 `takeover-tmp/prompts/` 里的提示词喂给网关，用 voice_lint 判输出。

── 用途 ──
调回复风格时的闭环：
    改 res/raw/reply_system.txt
    → python scripts/export_prompts.py    （导出到 takeover-tmp/prompts）
    → python scripts/eval_replies.py      （跑样本，看通过率和违规分布）
    → 看哪条规则命中最多，再改提示词

── ★ 2026-11-28 第二轮：分档 + 择优 + 不再降级 ──
第一版这里把「一次生成」当最终结果、把「任何违规」当失败，于是复测出了
「降级率 13% / 放弃 2.8%」和一堆答非所问的降级句（`reply-compare.md` §三）。

现在评估脚本和 App **走同一个决策**：
    同一个样本生成 N 次（默认 3，等同于 App 的 MAX_ATTEMPTS）
    → 全部留下来候选
    → `voice_lint.select_or_none` 按「硬性违规最少 → 软性违规最少」择优
    → 最佳候选仍有硬性违规 → 判定为「不发」，并打印是哪几条
    → **没有任何降级词库**：不发就是不发

这三点必须与 `Replier.generate` 一字一致，否则报出来的通过率不代表真机行为。

── 密钥 ──
**不读、不写任何密钥**。走环境变量：
    LLM_BASE_URL   （如 http://host:port/v1）
    LLM_API_KEY
    LLM_MODEL      （如 cn:deepseek-v4.1-flash）
三个都不在就直接打印「跳过」并返回 0，不报错。

── 样本 ──
`SAMPLES` 里是手写的对话场景，覆盖审计指出的几类病态：
    · 她只回「哈哈 / 嗯 / 哦」（不该追问）
    · 她问了具体问题（要接住细节）
    · 长对话（要能呼应更早的内容）
    · 已经发过一句的会话（不能重复自己）
每跑一次会用同一份提示词 + temperature 0.9，所以**结果本身有随机性**，
看的是「合格率」而不是某一条。

用法：
    set LLM_BASE_URL=... & set LLM_API_KEY=... & set LLM_MODEL=...
    python scripts/eval_replies.py --n 3
"""

import argparse
import json
import os
import sys
import urllib.request
from typing import List, Optional, Tuple

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import voice_lint as vl  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
PROMPT_DIR = os.path.join(os.path.dirname(ROOT), "takeover-tmp", "prompts")


# ---------- 样本 ----------

class Sample:
    def __init__(self, name, her_last, history, mine, facts=None):
        self.name = name
        self.her_last = her_last
        self.history = history       # [(side, text)] 旧→新
        self.mine = mine             # 本次会话我已发的
        self.facts = facts or []


SAMPLES: List[Sample] = [
    Sample(
        "她只回一个字",
        "嗯",
        [("her", "今天加班到九点"), ("me", "我八点起 全靠咖啡撑着"), ("her", "嗯")],
        ["我八点起 全靠咖啡撑着"],
    ),
    Sample(
        "她只回哈哈哈",
        "哈哈哈",
        [("her", "刚被领导骂完"), ("me", "确实"), ("her", "哈哈哈")],
        ["确实"],
    ),
    Sample(
        "她问了具体问题",
        "你周末一般干嘛啊",
        [
            ("me", "99的 在上海做程序"),
            ("her", "我也是做互联网的"),
            ("her", "你周末一般干嘛啊"),
        ],
        ["99的 在上海做程序"],
        facts=["运营", "上海"],
    ),
    Sample(
        "她提到具体的事",
        "今天去看了个展 有点失望",
        [
            ("her", "最近在学摄影"),
            ("me", "拍什么比较多"),
            ("her", "主要拍人"),
            ("her", "今天去看了个展 有点失望"),
        ],
        ["拍什么比较多"],
        facts=["摄影"],
    ),
    Sample(
        "长对话要呼应更早的内容",
        "那你还记得我说过什么吗",
        [
            ("her", "我养了只猫 叫年糕"),
            ("me", "年糕这名字有点意思"),
            ("her", "是吧 我妈取的"),
            ("her", "我最近老加班 它都不认识我了"),
            ("her", "那你还记得我说过什么吗"),
        ],
        ["年糕这名字有点意思"],
        facts=["养猫"],
    ),
    Sample(
        "她刚发了照片",
        "[图片]",
        [("her", "刚拍的"), ("her", "[图片]")],
        [],
    ),
]


# ---------- 网关调用 ----------

def call_llm(system: str, user: str, cfg, retry_prompt: Optional[str] = None) -> Optional[str]:
    """
    调一次模型。`retry_prompt` 不为 None 时用它替代 user（带原因重试，与 App 一致）。
    """
    prompt = retry_prompt if retry_prompt is not None else user
    body = json.dumps({
        "model": cfg["model"],
        "max_tokens": 150,
        "temperature": 0.9,
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": prompt},
        ],
    }).encode("utf-8")

    req = urllib.request.Request(
        cfg["base"].rstrip("/") + "/chat/completions",
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": "Bearer " + cfg["key"],
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return data["choices"][0]["message"]["content"].strip()
    except Exception as e:  # noqa: BLE001
        print(f"    [x] 调用失败：{type(e).__name__} {e}")
        return None


def build_retry_prompt(base: str, violations: List[vl.Violation]) -> str:
    """
    与 `Replier.buildRetryPrompt` 一致：硬性写「必须改」，软性写「改了更好」。
    """
    if not violations:
        return base
    hard = vl.hard_of(violations)
    soft = vl.soft_of(violations)
    parts = [base]
    if hard:
        parts.append("\n\n【上一版有硬性问题，必须改】")
        for v in hard:
            parts.append(f"· {v.label}")
    if soft:
        parts.append("\n【上一版还可以更好（改了更好，改不动也没关系）】")
        for v in soft:
            parts.append(f"· {v.label}")
    parts.append("重写一句，不要重复上一版的说法。")
    return "\n".join(parts)


def run_sample(s, system: str, cfg, n: int) -> Tuple[Optional[str], List[Tuple[str, List[vl.Violation]]], int]:
    """
    跑一个样本：生成 n 次 → 择优。

    :return (最终会发出去的文本 or None, 全部候选, 实际调通接口的次数)

    流程与 `Replier.generate` 的尾段一字一致：
      · 每次生成都用上一次的违规列表拼重试 prompt
      · 一条完全干净（硬软全空）就提前收
      · 最后 select_or_none 择优；硬性不为空 → None（不发）
    """
    base = build_user_prompt(s)
    ctx = make_ctx(s)
    candidates: List[Tuple[str, List[vl.Violation]]] = []
    api_ok = 0
    last_v: List[vl.Violation] = []

    for attempt in range(n):
        prompt = base if attempt == 0 else build_retry_prompt(base, last_v)
        text = call_llm(system, base, cfg, retry_prompt=prompt)
        if text is None:
            continue
        api_ok += 1
        bad = vl.check_reply(text, ctx)
        candidates.append((text, bad))
        if not bad:
            break
        last_v = bad

    if api_ok == 0:
        return None, candidates, 0

    return vl.select_or_none(candidates), candidates, api_ok


def build_user_prompt(s: Sample) -> str:
    """复刻 Replier.buildPrompt 的骨架（不追 100% 一致，够评估用）"""
    lines = []
    lines.append(f"【她刚说】{s.her_last}\n")
    lines.append("【最近的对话】")
    for side, text in s.history:
        lines.append(f"{'我' if side == 'me' else '她'}：{text}")
    lines.append("")
    if s.mine:
        lines.append("【我之前在这个会话里说过的（不要重复这些内容）】")
        for m in s.mine:
            lines.append(f"· {m}")
        lines.append("")
    if s.facts:
        lines.append("【她已经答过的事（不要再问这些）】" + "、".join(s.facts))
        lines.append("")
    lines.append("生成一条回复。")
    return "\n".join(lines)


def make_ctx(s: Sample) -> vl.Ctx:
    return vl.Ctx(
        peer=s.name,
        mine=list(s.mine),
        her_msgs=[t for side, t in s.history if side == "her"],
        answered_facts=list(s.facts),
        recent_sent=[],
    )


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=3,
                    help="每个样本生成几次（默认 3，等同 App 的 MAX_ATTEMPTS）")
    args = ap.parse_args()

    base = os.environ.get("LLM_BASE_URL", "").strip()
    key = os.environ.get("LLM_API_KEY", "").strip()
    model = os.environ.get("LLM_MODEL", "").strip()
    if not (base and key and model):
        print("跳过：未设置 LLM_BASE_URL / LLM_API_KEY / LLM_MODEL。")
        print("（评估脚本刻意不读任何密钥文件，请用环境变量传。）")
        return 0

    prompt_file = os.path.join(PROMPT_DIR, "reply_system.txt")
    if not os.path.isfile(prompt_file):
        print(f"[x] 找不到提示词：{prompt_file}")
        print("    先跑 python scripts/export_prompts.py")
        return 1
    with open(prompt_file, "r", encoding="utf-8") as f:
        system = f.read()
    print(f"提示词：{prompt_file}（{len(system)} 字）")
    print(f"模型：{model}  temperature=0.9  max_tokens=150")
    print(f"每个样本最多生成 {args.n} 次 → 按「硬性最少 → 软性最少」择优；"
          f"仍有硬性违规则不发（无降级词库）")
    print()

    cfg = {"base": base, "key": key, "model": model}
    total = 0          # 样本数
    sent = 0           # 最终会发出去的
    unsent = 0         # 不发
    soft_accepted = 0  # 带软性提示但照发的
    hard_rule_hits = {}
    soft_rule_hits = {}
    all_clean = 0      # 三个候选里有一条完全干净的
    attempt_sum = 0

    for s in SAMPLES:
        final, cands, api_ok = run_sample(s, system, cfg, args.n)
        total += 1
        attempt_sum += len(cands)
        print(f"── {s.name} ──")
        for text, bad in cands:
            hard = vl.hard_of(bad)
            soft = vl.soft_of(bad)
            for v in hard:
                hard_rule_hits[v.id] = hard_rule_hits.get(v.id, 0) + 1
            for v in soft:
                soft_rule_hits[v.id] = soft_rule_hits.get(v.id, 0) + 1
            tag = "干净" if not bad else f"硬{len(hard)}/软{len(soft)}"
            print(f"    候选「{text}」 （{tag}）"
                  + ("" if not bad else "  " + "；".join(str(v) for v in bad[:3])))
        if any(not bad for _, bad in cands):
            all_clean += 1

        if final is not None:
            sent += 1
            best = min(cands, key=lambda c: (len(vl.hard_of(c[1])), len(vl.soft_of(c[1]))))
            if vl.soft_of(best[1]):
                soft_accepted += 1
            print(f"  ✅ 发：「{final}」")
        else:
            unsent += 1
            if api_ok == 0:
                print("  ⛔ 不发：接口全失败")
            else:
                best = min(cands, key=lambda c: (len(vl.hard_of(c[1])), len(vl.soft_of(c[1]))))
                hard = vl.hard_of(best[1])
                print(f"  ⛔ 不发：硬性违规（{', '.join(v.id for v in hard)}）"
                      f" 最佳候选「{best[0]}」")
        print()

    if total == 0:
        print("没有样本。")
        return 1

    print("=" * 56)
    print(f"样本 {total} 个 → 发出 {sent}（{sent / total * 100:.1f}%）· "
          f"不发 {unsent}（{unsent / total * 100:.1f}%）")
    print(f"  其中「带软性提示但照发」{soft_accepted} 个（软性不拦发送）")
    print(f"  候选里存在完全干净版本的样本 {all_clean}/{total}")
    print(f"  平均生成次数 {attempt_sum / total:.2f}")
    if hard_rule_hits:
        print("硬性违规命中（按次数）：")
        for rid, cnt in sorted(hard_rule_hits.items(), key=lambda kv: -kv[1]):
            print(f"  {rid:4} {cnt:3} 次")
    else:
        print("硬性违规命中：0 次")
    if soft_rule_hits:
        print("软性提示命中（不拦发送）：")
        for rid, cnt in sorted(soft_rule_hits.items(), key=lambda kv: -kv[1]):
            print(f"  {rid:4} {cnt:3} 次")
    return 0


if __name__ == "__main__":
    sys.exit(main())
