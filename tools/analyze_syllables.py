# -*- coding: utf-8 -*-
"""检查 8105 字表里出现的音节集合，以及 base 中未覆盖的音节。"""
import collections
import io
import os

RAW_DIR = r"D:\Android\tmp\rime-ice"


def tokens_of(name):
    path = os.path.join(RAW_DIR, name + ".dict.yaml")
    started = False
    all_tokens = collections.Counter()
    char_tokens = collections.Counter()
    weird_words = []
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
            if len(parts) < 3:
                continue
            word, py, w = parts[0], parts[1], int(parts[2])
            toks = py.split(" ")
            for t in toks:
                all_tokens[t] += 1
                if len(word) == 1:
                    char_tokens[t] += 1
            if len(toks) != len(word):
                weird_words.append((word, py, w))
    return all_tokens, char_tokens, weird_words


syll_8105, _, _ = tokens_of("8105")
base_tokens, _, weird = tokens_of("base")
print("8105 syllables:", len(syll_8105))
print(" ".join(sorted(syll_8105)))
extra = sorted(set(base_tokens) - set(syll_8105))
print("base-only syllables:", len(extra), extra[:100])
print("weird token/char count mismatch in base:", len(weird), weird[:15])
nonalpha = sorted(t for t in set(syll_8105) | set(base_tokens) if not t.isalpha() or not t.islower() or not t.isascii())
print("non-alpha tokens:", nonalpha[:50])
print("max syllable len:", max(len(t) for t in syll_8105))
# 女 etc.
for ch in "女绿略嗯呣哼":
    pass