#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VoiceLint 的**电脑端复刻**：给离线评估脚本用。

── 为什么要在 Python 里再写一遍 ──
App 里的 `VoiceLint.kt` 是唯一权威实现（真机上生效的就是它）。
但调提示词是一个「改一句 → 跑几十条样本 → 看多少条不合格」的循环，
每轮都装 APK 到手机上看日志是不现实的。

所以这里按 `VoiceLint.kt` 逐条复刻同一套判定，让评估脚本能
「读 takeover-tmp/prompts 里的提示词 → 调网关 → 用同一套规则判输出」。
**父任务要求：两条实现的阈值必须一致，改了一边要同步另一边。**

对应的 Kotlin 文件：`app/src/main/java/com/love/soulmate/llm/VoiceLint.kt`

── ★ 2026-11-28 第二轮：规则分两档 ──
第一版把 20 条全部当「命中即拒」，离线复测（`reply-compare.md` §三）暴露了：
  · R18 太极端 —— 自我介绍 / 约见面天然是两段式，被拦死 → 被迫降级 → 降级句答非所问
  · R19 在「她一问我一答」的正常节奏里误拦

── ★ 2026-11-28 第三轮（定向复测后）──
  · R17 从「我」开头扩成「我 / 刚」开头：复测里 14.8% 以「刚」开头，成了新模板
  · R16 跨人条款改为防群发：24 小时内**一字不差**发给 ≥3 个其他人才拦，不再用编辑距离
    （「你做什么工作」这类唯一答案题对不同人的回答几乎一样，旧规则会误拦 → 不回）
    同一个人不变：7 天内相同或编辑距离 ≤2 → 拦

现在：
  · HARD（硬性）17 条：命中就绝不能发
  · SOFT（软性）3 条（R17/R18/R19）：只用来在候选之间挑更好的，单独不否决
生成 3 次后按「硬性最少 → 软性最少」择优；最佳候选仍有硬性违规 → 不发。

用法（作为模块）：
    from voice_lint import Ctx, check_reply, pick_best
    bad = check_reply("这句话。", Ctx())
"""

import re
from dataclasses import dataclass, field
from enum import Enum
from typing import List, Optional, Tuple

# ---------- 阈值（与 VoiceLint.kt 一字对应）----------

MAX_LEN = 25                 # R2 回复长度上限
MAX_LEN_COMMENT = 20         # R2 评论长度上限
RESTATE_MIN = 6              # R13 复述：连续重合字数
ECHO_MIN = 8                 # R14 回声：连续重合字数
SIMILAR_DISTANCE = 2         # R15/R16(同人) 归一化编辑距离阈值
SEG_LOOKBACK = 1             # R18 两段式回看条数
HEAD_LOOKBACK = 3            # R17 「我/刚」开头回看条数
HEAD_REPEAT = 2              # R17 阈值
QUESTION_LOOKBACK = 1        # R19 连续问句回看条数

DUP_SAME_PEER_MS = 7 * 24 * 3600 * 1000     # R16 同 peer 窗口
DUP_ANY_PEER_MS = 24 * 3600 * 1000          # R16 防群发窗口
MASS_SEND_MIN_PEERS = 3                     # R16 防群发：一字不差发给 ≥N 个其他人

# ---------- 规则级别（与 Kotlin SOFT_IDS 一致）----------

class Level(str, Enum):
    HARD = "HARD"
    SOFT = "SOFT"


SOFT_IDS = {"R17", "R18", "R19"}


def is_soft(rule_id: str) -> bool:
    return rule_id in SOFT_IDS


# ---------- 词表（与 Kotlin 完全一致）----------

EMPATHY = [
    "我理解", "听起来", "确实不容易", "我懂", "能理解", "心疼",
    "辛苦你了", "抱抱", "别难过", "会好起来的", "感同身受",
]

FORMAL = [
    "或许", "较为", "非常", "很高兴认识", "很开心认识", "不妨",
    "想必", "颇为", "其实我觉得", "总体而言", "不得不说",
    "值得", "建议你", "个人认为",
]

OVERT = [
    "真的呀", "太棒了", "超喜欢", "哇塞", "好棒", "爱了爱了", "太厉害了",
]

BUDDY = [
    "兄弟", "狗托", "太菜了", "老铁", "哥们", "铁子", "家人们", "大佬",
    "牛逼", "卧槽", "他妈", "特么",
]

EXPLAIN_HEADS = ["看到", "因为", "所以", "本来想", "刚看到", "想着", "由于", "既然"]

Q_TAILS = "啊吗吧呢嘛"

RULE_IDS = [f"R{i}" for i in range(1, 21)]
HARD_RULE_IDS = [r for r in RULE_IDS if not is_soft(r)]
SOFT_RULE_IDS = [r for r in RULE_IDS if is_soft(r)]


@dataclass
class Violation:
    id: str
    label: str
    level: Level = Level.HARD

    def __str__(self) -> str:
        return f"{self.id}:{self.label}"


def _v(rule_id: str, label: str) -> Violation:
    """按编号自动定级别，避免手写漏标"""
    return Violation(rule_id, label, Level.SOFT if is_soft(rule_id) else Level.HARD)


@dataclass
class SentRecord:
    peer: str
    text: str
    at: int


@dataclass
class Ctx:
    peer: str = ""
    mine: List[str] = field(default_factory=list)
    her_msgs: List[str] = field(default_factory=list)
    answered_facts: List[str] = field(default_factory=list)
    recent_sent: List[SentRecord] = field(default_factory=list)


# ---------- 判定工具 ----------

def norm(s: str) -> str:
    """去掉空白和所有标点符号，只留汉字/字母/数字（与 Kotlin norm 一致）"""
    return "".join(c for c in s if c.isalnum() or "\u4e00" <= c <= "\u9fff")


def longest_common_run(a: str, b: str) -> int:
    """最长公共**连续**子串长度（滚动数组 DP，与 Kotlin 实现同构）"""
    if not a or not b:
        return 0
    best = 0
    prev = [0] * (len(b) + 1)
    for i in range(1, len(a) + 1):
        cur = [0] * (len(b) + 1)
        ai = a[i - 1]
        for j in range(1, len(b) + 1):
            if ai == b[j - 1]:
                cur[j] = prev[j - 1] + 1
                if cur[j] > best:
                    best = cur[j]
        prev = cur
    return best


def edit_distance(a: str, b: str, limit: Optional[int] = None) -> int:
    """Levenshtein 距离；给了 limit 就提前退出（返回 limit+1 表示超过）"""
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    inf = limit if limit is not None else 10 ** 9
    if abs(len(a) - len(b)) > inf:
        return inf + 1
    prev = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        cur = [i] + [0] * len(b)
        row_min = cur[0]
        for j in range(1, len(b) + 1):
            cost = 0 if a[i - 1] == b[j - 1] else 1
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            if cur[j] < row_min:
                row_min = cur[j]
        if row_min > inf:
            return inf + 1
        prev = cur
    return prev[len(b)]


def is_two_segment(s: str) -> bool:
    """恰好一个空格，两侧各 ≥2 字（审计的「A B」两段式判定）"""
    t = s.strip()
    if not t:
        return False
    parts = [p for p in t.split(" ") if p.strip()]
    if len(parts) != 2:
        return False
    return len(parts[0]) >= 2 and len(parts[1]) >= 2


def ends_with_question(s: str) -> bool:
    t = s.strip().rstrip("~～ ")
    return bool(t) and t[-1] in Q_TAILS


_EMOJI_RANGES = [
    (0x1F300, 0x1FAFF), (0x2600, 0x27BF), (0xFE0F, 0xFE0F),
    (0x1F000, 0x1F0FF), (0x2190, 0x21FF), (0x2B00, 0x2BFF),
]


def contains_emoji(s: str) -> bool:
    for ch in s:
        cp = ord(ch)
        for lo, hi in _EMOJI_RANGES:
            if lo <= cp <= hi:
                return True
    return False


# ---------- 主判定 ----------

def check_reply(
    text: str,
    ctx: Optional[Ctx] = None,
    now: int = 0,
    strict_structure: bool = True,
) -> List[Violation]:
    """
    与 Kotlin `VoiceLint.checkReply` 逐条对应。

    :param now: 当前毫秒时间戳。0 表示「用 recent_sent 里最大的 at」——
                离线跑样本时不用纠结时间戳。
    """
    ctx = ctx or Ctx()
    t = (text or "").strip()
    out: List[Violation] = []

    if not t:
        return [_v("R1", "输出是空的")]
    han = sum(1 for c in t if "\u4e00" <= c <= "\u9fff")
    if han == 0 and not any(c.isalnum() for c in t):
        return [_v("R1", "输出只有符号没有字")]

    if now <= 0:
        now = max((r.at for r in ctx.recent_sent), default=0)

    # R2 长度
    max_len = MAX_LEN if strict_structure else MAX_LEN_COMMENT
    if len(t) > max_len:
        out.append(_v("R2", f"太长（{len(t)} 字，上限 {max_len}）：砍到 2-8 字"))

    # R3 句号/感叹号
    if any(c in t for c in "。！!"):
        out.append(_v("R3", "有句号或感叹号，全部去掉"))

    # R4 问号
    if any(c in t for c in "？?"):
        out.append(_v("R4", "不要问号，疑问用「啊/吗/吧/呢/嘛」收尾"))

    # R5 省略号
    if "…" in t or "..." in t or "。。" in t:
        out.append(_v("R5", "不要省略号"))

    # R6 emoji
    if contains_emoji(t):
        out.append(_v("R6", "不要 emoji"))

    # R7 波浪号
    if sum(1 for c in t if c in "~～") > 1:
        out.append(_v("R7", "「~」一条最多一个"))

    # R8 共情套话
    for w in EMPATHY:
        if w in t:
            out.append(_v("R8", f"「{w}」是共情套话，不要写"))
            break

    # R9 书面语
    for w in FORMAL:
        if w in t:
            out.append(_v("R9", f"「{w}」是书面语，不要写"))
            break

    # R10 过度热情
    for w in OVERT:
        if w in t:
            out.append(_v("R10", f"「{w}」太热情了，他不用这种词"))
            break

    # R11 熟人词
    for w in BUDDY:
        if w in t:
            out.append(_v("R11", f"「{w}」是对熟人和群里才用的词，对刚认识的女生不用"))
            break

    # R12 解释自己
    for w in EXPLAIN_HEADS:
        if t.startswith(w):
            out.append(_v("R12", f"不要解释自己为什么发这条（「{w}…」）"))
            break

    t_norm = norm(t)

    # R13 复述她最后一条
    her_last = norm(ctx.her_msgs[-1]) if ctx.her_msgs else ""
    if her_last and t_norm:
        run = longest_common_run(t_norm, her_last)
        if run >= RESTATE_MIN:
            out.append(_v("R13", f"复述了她的话（连续 {run} 字和她最后一条一样），换个说法"))

    # R14 回声
    if t_norm:
        for h in ctx.her_msgs[:-1]:
            n = norm(h)
            if not n:
                continue
            run = longest_common_run(t_norm, n)
            if run >= ECHO_MIN:
                out.append(_v("R14", f"和她之前说过的某句重复了 {run} 字"))
                break

    # R15 本会话自我重复
    for m in ctx.mine:
        n = norm(m)
        if not n:
            continue
        if n == t_norm:
            out.append(_v("R15", f"这句你这次会话已经说过了：「{m[:12]}」"))
            break
        if edit_distance(n, t_norm, SIMILAR_DISTANCE) <= SIMILAR_DISTANCE:
            out.append(_v("R15", f"和你说过的「{m[:12]}」太像了，换个说法"))
            break

    # R16 全局重复
    #   ① 同一个人：7 天内（任一账号）相同或编辑距离 ≤2 → 拦
    #   ② 不同的人：只在 24 小时内把**一字不差**的同一句发给 ≥3 个其他人才拦（防群发），
    #     不再用编辑距离 ——★ 第三轮（2026-11-28）：「你做什么工作」「多大了」「哪里的」
    #     这类只有一个答案的问题，对不同人的回答几乎一样，旧规则会把正常的事实性回答
    #     当重复拦掉 → 整条不发（见 reply-compare.md 第三轮）。
    if t_norm:
        hit_same = False
        mass_peers = set()
        for r in ctx.recent_sent:
            rn = norm(r.text)
            if not rn:
                continue
            age = now - r.at
            if age < 0 or age > DUP_SAME_PEER_MS:
                continue
            if ctx.peer and r.peer == ctx.peer and (
                rn == t_norm
                or edit_distance(rn, t_norm, SIMILAR_DISTANCE) <= SIMILAR_DISTANCE
            ):
                hit_same = True
                if len(mass_peers) >= MASS_SEND_MIN_PEERS:
                    break
            if (age <= DUP_ANY_PEER_MS and rn == t_norm
                    and ctx.peer and r.peer != ctx.peer and r.peer):
                mass_peers.add(r.peer)
                if hit_same or len(mass_peers) >= MASS_SEND_MIN_PEERS:
                    break
        if hit_same:
            out.append(_v("R16", "这句 7 天内已经发给过她了，换一句"))
        elif len(mass_peers) >= MASS_SEND_MIN_PEERS:
            out.append(_v("R16", f"这句 24 小时内已经一字不差地发给 {len(mass_peers)} 个人了，换一句"))

    if not strict_structure:
        return out

    # ── 以下是 SOFT（软性）规则 ──
    #   ★ 2026-11-28 第二轮：这三条**不否决**回复，只用来在多个候选之间挑更好的。
    #     R18 会把「自我介绍 / 约见面」这种天然两截的话拦死；
    #     R19 在「她一问我一答」的正常节奏里也会误拦。

    # R17 「我/刚」开头
    #   ★ 第三轮（2026-11-28）：复测里 14.8% 的回复以「刚」开头（真实语料 0.2%），
    #     「刚」成了「我」之后的新模板，和「我」一起算。
    recent_heads = ctx.mine[-HEAD_LOOKBACK:] if HEAD_LOOKBACK else []
    my_head_count = sum(
        1 for x in recent_heads
        if x.strip().startswith("我") or x.strip().startswith("刚")
    )
    if (t.startswith("我") or t.startswith("刚")) and my_head_count >= HEAD_REPEAT:
        out.append(_v(
            "R17",
            f"你最近 {len(recent_heads)} 条里已经有 {my_head_count} 条以「我」或「刚」开头了，"
            "这条最好别再用这两个字开头",
        ))

    # R18 两段式
    if is_two_segment(t):
        prev_same = any(is_two_segment(x) for x in ctx.mine[-SEG_LOOKBACK:])
        if prev_same:
            out.append(_v(
                "R18",
                "上一句已经是「接话 + 空格 + 自曝」两段式了，这条最好换个结构"
                "（自我介绍、约见面这类需要分两句说的情况除外）",
            ))

    # R19 连续问句
    if ends_with_question(t):
        prev_q = any(ends_with_question(x) for x in ctx.mine[-QUESTION_LOOKBACK:])
        if prev_q:
            out.append(_v("R19", "上一条已经是个问题了，这条最好别再问，给内容不给问题"))

    # R20 问已答过的事
    if ends_with_question(t):
        for f in ctx.answered_facts:
            if len(f) >= 2 and f in t:
                out.append(_v("R20", f"「{f}」她已经答过了，不要再问"))
                break

    return out


def hard_of(violations: List[Violation]) -> List[Violation]:
    return [v for v in violations if v.level == Level.HARD]


def soft_of(violations: List[Violation]) -> List[Violation]:
    return [v for v in violations if v.level == Level.SOFT]


def pick_best(
    candidates: List[Tuple[str, List[Violation]]],
) -> Optional[Tuple[str, List[Violation]]]:
    """
    多候选择优：**硬性违规最少 → 软性违规最少**（与 Kotlin `VoiceLint.bestOf` 一致）。

    平手取先出现的（保持生成顺序的稳定性）。
    调用方仍要检查返回候选的硬性违规是否为空 —— 不为空就不能发。
    """
    if not candidates:
        return None
    best = None
    best_key = None
    for cand in candidates:
        key = (len(hard_of(cand[1])), len(soft_of(cand[1])))
        if best_key is None or key < best_key:
            best, best_key = cand, key
    return best


def select_or_none(
    candidates: List[Tuple[str, List[Violation]]],
) -> Optional[str]:
    """
    「能不能发」的最终裁决：取最佳候选，硬性违规为空才返回文本。

    这是 App 里 `Replier.generate` 尾段的等价实现：
      最佳候选仍有硬性违规 → None（不发）并记日志；否则返回文本（软性违规只记日志）。

    离线评估应该用这个函数判「实际会不会发出去」，而不是 `check_reply(...) == []`
    —— 后者会把「软性违规但会照发」误判成「不发」。
    """
    best = pick_best(candidates)
    if best is None:
        return None
    text, violations = best
    if hard_of(violations):
        return None
    return text


def duplicate_reason(peer: str, text: str, recent_sent: List[SentRecord], now: int = 0) -> Optional[str]:
    """与 Kotlin `VoiceLint.duplicateReason` 对应"""
    t_norm = norm(text)
    if not t_norm:
        return None
    if now <= 0:
        now = max((r.at for r in recent_sent), default=0)
    same_peer = None
    mass_peers = set()
    for r in recent_sent:
        rn = norm(r.text)
        if not rn:
            continue
        age = now - r.at
        if age < 0 or age > DUP_SAME_PEER_MS:
            continue
        if peer and r.peer == peer and same_peer is None and (
            rn == t_norm
            or edit_distance(rn, t_norm, SIMILAR_DISTANCE) <= SIMILAR_DISTANCE
        ):
            same_peer = r.text
        if (age <= DUP_ANY_PEER_MS and rn == t_norm
                and peer and r.peer != peer and r.peer):
            mass_peers.add(r.peer)
        if same_peer is not None and len(mass_peers) >= MASS_SEND_MIN_PEERS:
            break
    if same_peer is not None:
        return f"7 天内已经发给过她了：「{same_peer[:16]}」"
    if len(mass_peers) >= MASS_SEND_MIN_PEERS:
        return f"这句 24 小时内已经一字不差地发给 {len(mass_peers)} 个人了"
    return None


if __name__ == "__main__":
    # 自检：每条规则用一个**刚好只触发它**的上下文，避免互相掩盖。
    #
    # ★ 为什么不用一个大上下文跑所有样本：
    #   R17/R18/R19 都依赖「我最近说过什么」，共用一个上下文时，
    #   一条样本会同时命中好几条规则，反而看不出某条规则是不是坏了。

    # 最近 3 条里 2 条以「我」开头（触发 R17），且都不以疑问字收尾
    ctx_wo_head = Ctx(peer="甲", mine=["我追番 剧你推荐吧", "我也睡不着"])
    # 最近 2 条以「刚」开头（触发 R17 的「刚」分支）
    ctx_gang_head = Ctx(peer="甲", mine=["刚下班 地铁上呢", "刚到家"])
    # 我 / 刚 混着数也算（1 条「我」+ 1 条「刚」= 2 条）
    ctx_mixed_head = Ctx(peer="甲", mine=["我追番 剧你推荐吧", "刚到家"])
    # 上一条是两段式（触发 R18）
    ctx_two_seg = Ctx(peer="甲", mine=["先喝口水 我请你吃冰的"])
    # 上一条以问题收尾（触发 R19）；刻意用另一句话，否则会先命中 R15（自我重复）
    ctx_prev_q = Ctx(peer="甲", mine=["你明天有空吗"])
    # 她已答过职业/城市（触发 R20）
    ctx_answered = Ctx(peer="甲", answered_facts=["运营", "上海"])
    # 全局已发过同一句，同 peer 7 天内（触发 R16）
    ctx_dup = Ctx(
        peer="季潇潇",
        recent_sent=[SentRecord("季潇潇", "我每天两杯 不然撑不到下班", 1_700_000_000_000)],
    )
    # 她刚说了一句 8 字的话（触发 R13 复述）
    ctx_restate = Ctx(peer="甲", her_msgs=["他说今天要早点睡"])

    cases = [
        # ── R1 空输出 ──
        ("", Ctx(), {"R1"}),
        # ── R2 超长（26 字 > 25）──
        ("一" * 26, Ctx(), {"R2"}),
        # ── R3 句号 ──
        ("确实。", Ctx(), {"R3"}),
        # ── R4 问号 ──
        ("你玩什么？", Ctx(), {"R4"}),
        # ── R5 省略号 ──
        ("好像…", Ctx(), {"R5"}),
        # ── R6 emoji ──
        ("好累啊😄", Ctx(), {"R6"}),
        # ── R7 波浪号过量 ──
        ("行吧~~", Ctx(), {"R7"}),
        # ── R8 共情套话 ──
        ("我理解你的感受", Ctx(), {"R8"}),
        # ── R9 书面语 ──
        ("或许该多聊聊", Ctx(), {"R9"}),
        # ── R10 过度热情 ──
        ("太棒了吧", Ctx(), {"R10"}),
        # ── R11 熟人词 ──
        ("兄弟们 太菜了", Ctx(), {"R11"}),
        # ── R12 解释自己 ──
        ("看到你说喜欢爬山", Ctx(), {"R12"}),
        # ── R13 复述她最后一条（连续 8 字重合）──
        ("他说今天要早点睡的", ctx_restate, {"R13"}),
        # ── R14 回声（与她更早的话重合，不是最后一条）──
        ("那时候他说今天要早点睡", Ctx(her_msgs=["他说今天要早点睡", "嗯"]), {"R14"}),
        # ── R15 本会话自我重复 ──
        ("今天挺闲的", Ctx(peer="甲", mine=["今天挺闲的"]), {"R15"}),
        # ── R16 全局重复 ──
        ("我每天两杯 不然撑不到下班", ctx_dup, {"R16"}),
        # ── R17 「我」开头（最近 2 条都以我开头）──
        ("我八点起 全靠咖啡撑着", ctx_wo_head, {"R17"}),
        # ── R17 「刚」开头（最近 2 条都以刚开头 / 我刚混算）──
        ("刚把外卖拆开", ctx_gang_head, {"R17"}),
        ("刚躺下 瘫着呢", ctx_mixed_head, {"R17"}),
        # ── R18 两段式（上一条也是两段式）──
        ("酸你追星 我追bug", ctx_two_seg, {"R18"}),
        # ── R19 连续问句 ──
        ("你也玩这个啊", ctx_prev_q, {"R19"}),
        # ── R20 问已答过的事 ──
        ("你也是上海的啊", ctx_answered, {"R20"}),
        # ── 合格样本：短反应，什么都不该命中 ──
        ("真的假的", Ctx(), set()),
        ("那就一起吃饭", Ctx(), set()),
        ("确实", Ctx(), set()),
    ]
    fail = 0
    for s, c, expect in cases:
        bad = check_reply(s, c, now=1_700_000_100_000)
        got = {v.id for v in bad}
        ok = (got == expect)
        if not ok:
            fail += 1
        mark = "OK " if ok else "!! "
        label = repr(s) if len(s) <= 18 else repr(s[:18] + "…")
        print(f"{mark}{label:24} -> {','.join(sorted(got)) or 'OK':22} 期望 {','.join(sorted(expect)) or 'OK'}")

    # ── 边界：长度上限 ──
    assert "R2" in {v.id for v in check_reply("一" * 26, Ctx(), 1, True)}, "R2 回复 26 字应命中"
    assert "R2" not in {v.id for v in check_reply("你好啊", Ctx(), 1, True)}, "R2 短句不该命中"
    assert "R2" in {v.id for v in check_reply("一" * 21, Ctx(), 1, False)}, "R2 评论 21 字应命中"
    print("边界：R2 回复 25 / 评论 20 上限正确")

    # ── 边界：评论放宽结构类规则 ──
    two_seg = "先喝口水 我请你吃冰的"
    assert "R18" in {v.id for v in check_reply(two_seg, ctx_two_seg, 1, True)}, "回复应判两段式"
    assert "R18" not in {v.id for v in check_reply(two_seg, ctx_two_seg, 1, False)}, "评论应放宽两段式"
    print("边界：评论（strict_structure=False）跳过 R17/R18/R19")

    # ── 边界：R16（第三轮新语义）──
    #   跨人近似句（编辑距离 1）**不再拦** —— 唯一答案题对不同人的正常回答
    near = Ctx(peer="甲", recent_sent=[SentRecord("乙", "今天好无聊啊", 1_700_000_000_000)])
    assert "R16" not in {v.id for v in check_reply("今天好无聊呀", near, 1_700_000_100_000)}, \
        "跨人编辑距离 1 的近似句不该再拦"
    print("边界：跨人编辑距离 1 的近似句不再拦（唯一答案题修复）")

    #   跨人一字不差、24h 内已发给 3 个其他人 → 拦（防群发）
    mass3 = Ctx(peer="戊", recent_sent=[
        SentRecord("甲", "在忙啥", 1_700_000_000_000),
        SentRecord("乙", "在忙啥", 1_700_000_000_000),
        SentRecord("丙", "在忙啥", 1_700_000_000_000),
    ])
    assert "R16" in {v.id for v in check_reply("在忙啥", mass3, 1_700_000_100_000)}, \
        "一字不差发给 3 人应拦（防群发）"
    print("边界：24h 内一字不差发给 3 个人 → R16 拦（防群发）")

    #   只发给 2 个人 → 不拦
    mass2 = Ctx(peer="戊", recent_sent=[
        SentRecord("甲", "在忙啥", 1_700_000_000_000),
        SentRecord("乙", "在忙啥", 1_700_000_000_000),
    ])
    assert "R16" not in {v.id for v in check_reply("在忙啥", mass2, 1_700_000_100_000)}, \
        "只发给 2 个人不该拦"
    print("边界：24h 内一字不差发给 2 个人 → 不拦")

    #   跨人编辑距离 1 但字不差人数够 3 → 仍不拦（一字不差才算）
    mass3near = Ctx(peer="戊", recent_sent=[
        SentRecord("甲", "写代码的 程序员", 1_700_000_000_000),
        SentRecord("乙", "写代码的 程序员呀", 1_700_000_000_000),
        SentRecord("丙", "写代码的 程序员啦", 1_700_000_000_000),
    ])
    assert "R16" not in {v.id for v in check_reply("写代码的 程序员", mass3near, 1_700_000_100_000)}, \
        "近似但不全等的跨人句子不该拦"
    print("边界：跨人近似（非一字不差）即使 3 人也不拦")

    #   同一个人：编辑距离 1、7 天内 → 拦（同人规则不变）
    same7 = Ctx(peer="甲", recent_sent=[
        SentRecord("甲", "今天好无聊啊", 1_700_000_100_000 - 6 * 24 * 3600_000),
    ])
    assert "R16" in {v.id for v in check_reply("今天好无聊呀", same7, 1_700_000_100_000)}, \
        "同一人 7 天内编辑距离 1 应拦"
    print("边界：同一人 7 天内编辑距离 1 → R16 拦（同人规则不变）")

    #   同一个人：完全相同、超过 7 天 → 不拦
    same_old = Ctx(peer="甲", recent_sent=[
        SentRecord("甲", "今天好无聊啊", 1_700_000_100_000 - 8 * 24 * 3600_000),
    ])
    assert "R16" not in {v.id for v in check_reply("今天好无聊啊", same_old, 1_700_000_100_000)}, \
        "超过 7 天不该拦"
    print("边界：同一人超过 7 天 → 不拦")

    # ══════════════════════════════════════════════════════════
    # 分档核心语义（第二轮新增，这几条最容易改坏）
    # ══════════════════════════════════════════════════════════

    # 1) 软性规则单独出现时，**不能**导致「不发」
    soft_only = [("酸你追星 我追bug", check_reply("酸你追星 我追bug", ctx_two_seg, 1_700_000_100_000))]
    assert hard_of(soft_only[0][1]) == [], "两段式应只是软性"
    assert select_or_none(soft_only) == "酸你追星 我追bug", "只有软性违规时必须照发"
    print("语义：只有 R18 两段式（软性）→ 照发")

    # 2) 自我介绍两段式（synth:10 的真实形态）→ 必须能发
    intro = "小地方来的 现在在这边"
    intro_v = check_reply(intro, ctx_two_seg, 1_700_000_100_000)
    assert select_or_none([(intro, intro_v)]) == intro, "自我介绍两段式不能被拦"
    print(f"语义：自我介绍「{intro}」→ 照发（软性 {{}}）".format(
        ",".join(v.id for v in soft_of(intro_v)) or "无"))

    # 3) 硬性违规 → 一律不发
    bad_hard = [("确实。", check_reply("确实。", Ctx(), 1_700_000_100_000))]
    assert select_or_none(bad_hard) is None, "硬性违规不能发"
    print("语义：硬性违规（R3 句号）→ 不发")

    # 4) 择优：硬性优先于软性 —— 「硬性干净但有 2 条软性」要赢过「1 条硬性、0 软性」
    clean_but_soft = ("我爸是老师", [])  # 占位，下面用真实违规列表
    cand_soft = ("我爸是老师", [_v("R18", "两段式"), _v("R17", "我开头")])
    cand_hard = ("我爸是老师。", [_v("R3", "句号")])
    assert select_or_none([cand_hard, cand_soft]) == "我爸是老师", "应选硬性干净的候选"
    print("语义：择优按「硬性 → 软性」排序（硬性干净但软性 2 条的胜出）")

    # 5) 择优：硬性都为空时挑软性更少的
    c1 = ("甲甲甲", [_v("R18", "两段式"), _v("R19", "连续问句")])
    c2 = ("乙乙乙", [_v("R17", "我开头")])
    assert select_or_none([c1, c2]) == "乙乙乙", "应选软性更少的候选"
    print("语义：软性计数决定择优（1 条软性胜过 2 条软性）")

    # 6) 平手取先出现的
    c3 = ("丙丙丙", [_v("R18", "两段式")])
    c4 = ("丁丁丁", [_v("R18", "两段式")])
    assert select_or_none([c3, c4]) == "丙丙丙", "平手应取先出现的"
    print("语义：平手取先出现的候选")

    # 7) 全空候选 → None
    assert pick_best([]) is None and select_or_none([]) is None, "空候选应返回 None"
    print("语义：没有候选 → 不发")

    # 8) 规则分档条数
    assert len(HARD_RULE_IDS) == 17, f"硬性应为 17 条，实际 {len(HARD_RULE_IDS)}"
    assert SOFT_RULE_IDS == ["R17", "R18", "R19"], f"软性应为 R17/R18/R19，实际 {SOFT_RULE_IDS}"
    print(f"分档：硬性 {len(HARD_RULE_IDS)} 条 {HARD_RULE_IDS}")
    print(f"      软性 {len(SOFT_RULE_IDS)} 条 {SOFT_RULE_IDS}")

    print()
    print(f"规则总数 {len(RULE_IDS)}；逐条自检不符 {fail} 条")
    dupe = duplicate_reason(
        "季潇潇", "我每天两杯 不然撑不到下班",
        ctx_dup.recent_sent, now=1_700_000_100_000,
    )
    print(f"duplicate_reason 自检：{dupe}")


