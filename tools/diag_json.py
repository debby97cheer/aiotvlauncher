# -*- coding: utf-8 -*-
"""诊断宽松 JSON 解析失败的源：找出到底卡在哪一步。

清洗策略按「TVBox 实际实现（fastjson/org.json 的宽松模式 + 少数作者手写）」逐级尝试：
  L1 原样
  L2 去 BOM + 行首 // 注释（只删整行注释，不碰字符串里的 //）
  L3 L2 + /* */ 块注释
  L4 L3 + 尾逗号
  L5 L4 + 去掉字符串外的控制字符（\r\n\t 当空白）
每次失败打印 JSONDecodeError 的 pos 与上下文，便于定位是注释还是别的问题。
"""
import json
import re
import ssl
import urllib.request

TARGETS = [
    ("小盒子4K", "http://xhztv.top/4k.json"),
    ("宝盒VIP", "https://raw.githubusercontent.com/guot55/YGBH/main/vip2.json"),
    ("真心", "https://www.252035.xyz/z/FongMi.json"),
    ("苹果CMS资源站", "https://pastebin.com/raw/gtbKvnE1"),
]

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE
OP = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                urllib.request.HTTPSHandler(context=CTX))


def fetch(u):
    r = OP.open(urllib.request.Request(u, headers={"User-Agent": "okhttp/3.15"}), timeout=25)
    return r.read().decode("utf-8", "ignore")


def clean(text, line_comments=True, block_comments=True, trailing=True, ctrl=True):
    s = text.lstrip("\ufeff")
    # 只保留第一个 { 到最后一个 } —— pastebin 之类可能带说明文字
    i, j = s.find("{"), s.rfind("}")
    if i >= 0 and j > i:
        s = s[:i] + s[i:j + 1]
    if line_comments:
        # 整行注释：行首（仅空白）后是 //
        s = re.sub(r'(?m)^\s*//[^\n]*$', '', s)
        # 行尾注释：字符串外、前一个非空字符不是 : 的 "//..."
        s = re.sub(r'(?m)(?<![:\\])//[^\n]*$', '', s)
    if block_comments:
        s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    if trailing:
        s = re.sub(r",(\s*[}\]])", r"\1", s)
    if ctrl:
        s = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", "", s)
    return s


def main():
    for name, u in TARGETS:
        print(f"\n=== {name} {u}")
        try:
            t = fetch(u)
        except Exception as e:
            print(f"  fetch 失败: {type(e).__name__}: {e}")
            continue
        print(f"  长度 {len(t)}  开头 {t[:60]!r}")
        for label, kwargs in [
            ("L1 原样", dict(line_comments=False, block_comments=False, trailing=False, ctrl=False)),
            ("L2 +行注释", dict(line_comments=True, block_comments=False, trailing=False, ctrl=False)),
            ("L3 +块注释", dict(line_comments=True, block_comments=True, trailing=False, ctrl=False)),
            ("L4 +尾逗号", dict(line_comments=True, block_comments=True, trailing=True, ctrl=False)),
            ("L5 +控制符", dict(line_comments=True, block_comments=True, trailing=True, ctrl=True)),
        ]:
            s = clean(t, **kwargs)
            try:
                o = json.loads(s)
                sites = o.get("sites") or []
                types = {}
                for x in sites:
                    types[str(x.get("type"))] = types.get(str(x.get("type")), 0) + 1
                print(f"  {label}: OK sites={len(sites)} types={types} "
                      f"direct={sum(1 for x in sites if str(x.get('type')) == '0' and x.get('api'))} "
                      f"spider={str(o.get('spider'))[:60]}")
                break
            except json.JSONDecodeError as e:
                ctx = s[max(0, e.pos - 70):e.pos + 40].replace("\n", "\\n")
                print(f"  {label}: FAIL {e.msg} @{e.pos} … {ctx}")


if __name__ == "__main__":
    main()
