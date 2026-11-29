#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把 App 里的提示词模板**原样**导到电脑上，供离线评估用。

── 为什么需要它 ──
Android 把 res/raw/*.txt 打进 APK 时不会改变内容，但电脑上的评估脚本
不该去读 APK 或反编，而应该读同一份源文件。所以这里直接读工作区里的
`app/src/main/res/raw/*.txt`，原字节复制到 `takeover-tmp/prompts/`。

── 关键约束 ──
· **不手抄**。这个脚本只做「读 → 写」，正文一个字都不改。
· 字节级一致：用 utf-8 读、utf-8 写，不做 trim / 不做换行转换。
· 只读 res/raw，不碰任何密钥/配置。

用法：
    python export_prompts.py
"""

import hashlib
import os
import shutil
import sys

# 脚本所在的仓库根（本文件放在 scripts/ 下）
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

SRC_DIR = os.path.join(ROOT, "app", "src", "main", "res", "raw")
OUT_DIR = os.path.join(
    os.path.dirname(ROOT), "takeover-tmp", "prompts"
)

# 参与导出的文件（回复 / 评论）
FILES = ["reply_system.txt", "comment_system.txt"]


def main() -> int:
    if not os.path.isdir(SRC_DIR):
        print(f"[x] 源目录不存在：{SRC_DIR}")
        return 1

    os.makedirs(OUT_DIR, exist_ok=True)

    ok = 0
    for name in FILES:
        src = os.path.join(SRC_DIR, name)
        if not os.path.isfile(src):
            print(f"[x] 缺少模板：{src}")
            continue
        dst = os.path.join(OUT_DIR, name)
        # 原字节复制（不用 text 模式，避免换行/编码被改写）
        with open(src, "rb") as f:
            data = f.read()
        with open(dst, "wb") as f:
            f.write(data)

        h = hashlib.sha256(data).hexdigest()[:16]
        chars = len(data.decode("utf-8"))
        print(f"[+] {name}  {len(data)} bytes / {chars} chars  sha256:{h}")
        print(f"    -> {dst}")
        ok += 1

    if ok == 0:
        print("[x] 一个都没导出")
        return 1

    print(f"\n完成：{ok}/{len(FILES)} 个模板已导出到 {OUT_DIR}")
    print("评估脚本应直接读这个目录下的文件，保证和 App 用的完全一致。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
