# -*- coding: utf-8 -*-
"""
把开源「雾凇拼音」(rime-ice) 词库转成「轻输入」的紧凑二进制词典。

用法:
    python build_dict.py <rime-ice 目录> <输出 pinyin_dict.bin> [权重阈值, 默认 50]

词库取舍（均衡档）:
    - 8105.dict.yaml：全部 8757 条单字（含多音字），权重原样保留
    - base.dict.yaml：只保留 权重 >= 阈值（默认 50）的词条，约 39 万条
    - ext / tencent / others：不进入首版主词库（留给扩展词库机制）

输出格式（小端 int32）:
    magic 'LIME', version=1
    header: entryCount, keyCount, iniKeyCount, iniEntryCount, syllableCount,
            keyBlobLen, wordBlobLen, iniKeyBlobLen, sylBlobLen
    int 数组依次为:
        keyOff[keyCount+1], wordOff[entryCount+1], freq[entryCount],
        entryKeyStart[keyCount+1],
        iniKeyOff[iniKeyCount+1], iniEntryStart[iniKeyCount+1], iniEntryIdx[iniEntryCount],
        sylOff[syllableCount+1]
    bytes 块依次为: keyBlob, wordBlob, iniKeyBlob, sylBlob
"""
import io
import os
import struct
import sys

RAW_DIR = sys.argv[1] if len(sys.argv) > 1 else r"D:\Android\tmp\rime-ice"
OUT_PATH = sys.argv[2] if len(sys.argv) > 2 else r"D:\MyIME\app\src\main\assets\pinyin_dict.bin"
MIN_WEIGHT = int(sys.argv[3]) if len(sys.argv) > 3 else 50

MAX_INITIAL_ENTRIES = 120000
INITIAL_MIN_WEIGHT = 500


def read_dict(name):
    """返回 [(word, [tokens], weight), ...]"""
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
            if len(parts) != 3:
                continue
            word, py, w = parts[0].strip(), parts[1].strip(), parts[2].strip()
            if not word or not py or not w:
                continue
            try:
                weight = int(w)
            except ValueError:
                continue
            rows.append((word, py.split(" "), weight))
    return rows


def is_good_word(word):
    """只保留汉字/〇/间隔号·/ASCII 字母数字组成的词，过滤掉表情符号等。"""
    for ch in word:
        o = ord(ch)
        if 0x4E00 <= o <= 0x9FFF:
            continue
        if 0x3400 <= o <= 0x4DBF or 0x20000 <= o <= 0x2A6DF or 0x2A700 <= o <= 0x2EBEF or 0x30000 <= o <= 0x323AF:
            continue
        if ch in ("〇", "·"):
            continue
        if ch.isascii() and ch.isalnum():
            continue
        return False
    return True


def main():
    chars = read_dict("8105")
    base = read_dict("base")
    syllables = sorted({t for _, toks, _ in chars for t in toks})
    syllable_set = set(syllables)
    print("音节表: %d 个" % len(syllables))

    merged = {}   # (word, key) -> weight
    initials = {}  # (word, key) -> 简拼

    def add(word, tokens, weight):
        if not word or not tokens or not is_good_word(word):
            return
        if any(t not in syllable_set for t in tokens):
            return
        key = "".join(tokens)
        if not key or len(key) > 40 or len(word) > 32:
            return
        prev = merged.get((word, key))
        if prev is None or weight > prev:
            merged[(word, key)] = weight
        # 简拼：字数 == 音节数、2~6 字、权重够高
        if len(tokens) == len(word) and 2 <= len(word) <= 6 and weight >= INITIAL_MIN_WEIGHT:
            initials[(word, key)] = "".join(t[0] for t in tokens)

    for word, toks, w in chars:
        add(word, toks, w)

    kept_base = 0
    for word, toks, w in base:
        if w >= MIN_WEIGHT:
            add(word, toks, w)
            kept_base += 1
    print("base 总条数 %d，权重>=%d 保留 %d 条" % (len(base), MIN_WEIGHT, kept_base))

    rows = []
    for (word, key), w in merged.items():
        rows.append((key, -w, word, w))
    rows.sort(key=lambda r: (r[0], r[1], r[2]))
    entry_count = len(rows)

    keys = []
    key_start = []
    key_offsets = []
    key_blob = bytearray()
    word_offsets = []
    word_blob = bytearray()
    freqs = []
    last_key = None
    for key, negw, word, w in rows:
        if key != last_key:
            keys.append(key)
            key_start.append(len(freqs))
            key_offsets.append(len(key_blob))
            key_blob += key.encode("ascii")
            last_key = key
        word_offsets.append(len(word_blob))
        word_blob += word.encode("utf-8")
        freqs.append(w)
    key_offsets.append(len(key_blob))
    word_offsets.append(len(word_blob))
    key_start.append(entry_count)
    key_count = len(keys)

    ini_entries = []
    for idx, (key, negw, word, w) in enumerate(rows):
        ini = initials.get((word, key))
        if ini:
            ini_entries.append((ini, w, idx))
    if len(ini_entries) > MAX_INITIAL_ENTRIES:
        top = sorted(ini_entries, key=lambda x: (-x[1], x[0], x[2]))[:MAX_INITIAL_ENTRIES]
        ini_entries = sorted(top, key=lambda x: (x[0], -x[1], x[2]))
    else:
        ini_entries.sort(key=lambda x: (x[0], -x[1], x[2]))

    ini_keys = []
    ini_key_off = []
    ini_entry_start = []
    ini_entry_idx = []
    ini_blob = bytearray()
    last = None
    for ini, w, idx in ini_entries:
        if ini != last:
            ini_keys.append(ini)
            ini_key_off.append(len(ini_blob))
            ini_entry_start.append(len(ini_entry_idx))
            ini_blob += ini.encode("ascii")
            last = ini
        ini_entry_idx.append(idx)
    ini_key_off.append(len(ini_blob))
    ini_entry_start.append(len(ini_entry_idx))
    ini_key_count = len(ini_keys)
    ini_entry_count = len(ini_entry_idx)

    syl_blob = bytearray()
    syl_off = []
    for s in syllables:
        syl_off.append(len(syl_blob))
        syl_blob += s.encode("ascii")
    syl_off.append(len(syl_blob))

    out = bytearray()
    out += b"LIME"
    out += struct.pack(
        "<10i",
        1,
        entry_count,
        key_count,
        ini_key_count,
        ini_entry_count,
        len(syllables),
        len(key_blob),
        len(word_blob),
        len(ini_blob),
        len(syl_blob),
    )
    out += struct.pack("<%di" % len(key_offsets), *key_offsets)
    out += struct.pack("<%di" % len(word_offsets), *word_offsets)
    out += struct.pack("<%di" % len(freqs), *freqs)
    out += struct.pack("<%di" % len(key_start), *key_start)
    out += struct.pack("<%di" % len(ini_key_off), *ini_key_off)
    out += struct.pack("<%di" % len(ini_entry_start), *ini_entry_start)
    out += struct.pack("<%di" % len(ini_entry_idx), *ini_entry_idx)
    out += struct.pack("<%di" % len(syl_off), *syl_off)
    out += key_blob
    out += word_blob
    out += ini_blob
    out += syl_blob

    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, "wb") as f:
        f.write(out)

    print("entries=%d keys=%d iniKeys=%d iniEntries=%d syllables=%d" % (
        entry_count, key_count, ini_key_count, ini_entry_count, len(syllables)))
    print("blob sizes: key=%d word=%d ini=%d syl=%d; total=%.2f MB" % (
        len(key_blob), len(word_blob), len(ini_blob), len(syl_blob), len(out) / 1048576.0))
    print("output:", OUT_PATH)
    for sample in ("nihao", "woaini", "zhongguo", "xian", "shijie", "zhongguoren"):
        i = 0
        while i < key_count and keys[i] != sample:
            i += 1
        if i < key_count:
            s, e = key_start[i], key_start[i + 1]
            print("  %-12s -> %s" % (sample, " ".join(rows[j][2] for j in range(s, min(e, s + 8)))))
        else:
            print("  %-12s -> (no exact key)" % sample)


if __name__ == "__main__":
    main()