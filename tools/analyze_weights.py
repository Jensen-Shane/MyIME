# -*- coding: utf-8 -*-
"""统计 base / ext 词库权重与长度分布，帮助确定「均衡档」取舍。"""
import collections
import io
import os

RAW_DIR = r"D:\Android\tmp\rime-ice"


def load(name):
    path = os.path.join(RAW_DIR, name + ".dict.yaml")
    rows = []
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
            if len(parts) == 3:
                rows.append((parts[0], parts[1], int(parts[2])))
            elif len(parts) == 2:
                rows.append((parts[0], parts[1], None))
    return rows


for name in ["base", "ext"]:
    rows = load(name)
    weights = [r[2] for r in rows]
    buckets = collections.Counter()
    for w in weights:
        if w == 1:
            buckets["=1"] += 1
        elif w < 10:
            buckets["2-9"] += 1
        elif w < 100:
            buckets["10-99"] += 1
        elif w < 1000:
            buckets["100-999"] += 1
        elif w < 10000:
            buckets["1k-9k"] += 1
        elif w < 100000:
            buckets["10k-99k"] += 1
        else:
            buckets[">=100k"] += 1
    lens = collections.Counter(len(r[0]) for r in rows)
    print("=====", name, "total", len(rows))
    print("  weight buckets:", dict(buckets))
    print("  length buckets:", dict(sorted(lens.items())))
    # 不同权重阈值剩余条数
    for th in [2, 10, 50, 100, 500, 1000, 5000]:
        print("   weight >= %-5d : %d" % (th, sum(1 for w in weights if w >= th)))
    # 检查异常拼音字符
    bad = [r for r in rows if any(not t.isascii() or not t.isalpha() or not t.islower() for t in r[1].split(" "))]
    print("  non-ascii pinyin entries:", len(bad), bad[:3])
    two = [r for r in rows if len(r[0]) == 2]
    two.sort(key=lambda x: -x[2])
    print("  top 2-char:", two[:8])
    print("  sample len1:", [r for r in rows if len(r[0]) == 1][:3])