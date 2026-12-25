# -*- coding: utf-8 -*-
"""分析 rime-ice 词库文件结构（仅供构建词库前参考）。"""
import collections
import io
import os

RAW_DIR = r"D:\Android\tmp\rime-ice"

for name in ["8105", "base", "ext", "tencent", "others"]:
    path = os.path.join(RAW_DIR, name + ".dict.yaml")
    n = 0
    cols = collections.Counter()
    samples = []
    started = False
    with io.open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.strip() == "...":
                started = True
                continue
            if not started:
                continue
            if not line.strip() or line.startswith("#"):
                continue
            parts = line.split("\t")
            cols[len(parts)] += 1
            n += 1
            if len(samples) < 8:
                samples.append(parts)
    print(name, "entries=", n, "cols=", dict(cols))
    for s in samples:
        print("   ", s)