# -*- coding: utf-8 -*-
"""生成 app/src/main/assets/phrases.tsv（三列：全拼 \t 首字母 \t 词）。

语料：
- corpus/jieba_dict.txt  结巴词库（词 词频 词性），取纯汉字 2-6 字、词频达标的高频词
- corpus/idiom.json      成语词典（含 4 字成语）

用 pypinyin 逐字取拼音：全拼连写 + 各字首字母。
同音按「词频降序」排，候选栏里常见词排前面。
"""
import json
import re
import sys
from pathlib import Path

from pypinyin import lazy_pinyin

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app" / "src" / "main" / "assets" / "phrases.tsv"
CORPUS = Path(__file__).resolve().parent / "corpus"

HAN = re.compile(r"^[\u4e00-\u9fff]+$")
MIN_FREQ = 12


def main() -> None:
    entries = {}  # (full, initials) -> {phrase: freq}

    def add(phrase: str, freq: int) -> None:
        if not HAN.match(phrase) or not (2 <= len(phrase) <= 6):
            return
        sylls = lazy_pinyin(phrase)
        if len(sylls) != len(phrase):
            return
        full = "".join(sylls)
        if not full.isalpha():
            return
        initials = "".join(s[0] for s in sylls)
        if len(initials) != len(phrase):
            return
        slot = entries.setdefault((full, initials), {})
        if phrase not in slot or slot[phrase] < freq:
            slot[phrase] = freq

    # 结巴词库
    for line in (CORPUS / "jieba_dict.txt").read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) < 2:
            continue
        word, freq = parts[0], parts[1]
        if not freq.isdigit() or int(freq) < MIN_FREQ:
            continue
        add(word, int(freq))

    # 影视标题（首字母搜索的主场景：lldq → 流浪地球），给最高优先级
    for line in (CORPUS / "titles.txt").read_text(encoding="utf-8").splitlines():
        add(line.strip(), 1_000_000)

    # 成语（freq 给个中等值，排在高频词后面）
    idioms = json.loads((CORPUS / "idiom.json").read_text(encoding="utf-8"))
    for it in idioms:
        word = it.get("word") or it.get("chengyu") or ""
        add(word, 1)

    out = []
    for (full, initials), words in entries.items():
        for phrase in sorted(words, key=lambda w: -words[w]):
            out.append((full, initials, phrase))
    out.sort(key=lambda r: r[0])

    with ASSETS.open("w", encoding="utf-8", newline="\n") as f:
        for full, initials, phrase in out:
            f.write(f"{full}\t{initials}\t{phrase}\n")

    print(f"phrases: {len(out)} entries -> {ASSETS}")
    for probe in ("liulang", "liulangdiqiu", "lldq"):
        hits = [r for r in out if r[0] == probe or r[1] == probe]
        print(f"  {probe}: {hits[:5]}")


if __name__ == "__main__":
    sys.exit(main())
