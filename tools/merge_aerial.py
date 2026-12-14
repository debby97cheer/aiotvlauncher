"""把 aerial-tv 1.86 -> 1.99 的上游增量合并进我们的 fork（aerial-upstream/app/src）。

三方合并：base=1.86 上游，other=1.99 上游，current=我们的 fork。
fork 里只真实改过 4 个文件，其余位置直接取上游 1.99 的内容。
统一输出 CRLF，与 fork 已有的行尾保持一致（否则 git 与后续 diff 全是噪音）。
"""
import filecmp
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE = os.path.join(ROOT, ".tmp/a186/aerial-tv-1.86/app/src")
UP = os.path.join(ROOT, ".tmp/aerial199/aerial-tv-1.99/app/src")
OURS = os.path.join(ROOT, "aerial-upstream/app/src")
TMP = os.path.join(ROOT, ".tmp/aerial_merge")


def read(p):
    with open(p, "rb") as f:
        return f.read()


def norm(b):
    return b.replace(b"\r\n", b"\n")


def same(a, b):
    return norm(read(a)) == norm(read(b))


def write_crlf(path, data):
    data = norm(data).replace(b"\n", b"\r\n")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(data)


def rel_files(base):
    out = []
    for dirpath, _, names in os.walk(base):
        for n in names:
            full = os.path.join(dirpath, n)
            out.append(os.path.relpath(full, base).replace("\\", "/"))
    return out


def main():
    apply = "--apply" in sys.argv
    os.makedirs(TMP, exist_ok=True)
    added, replaced, merged, conflicts, skipped = [], [], [], [], []

    for rel in sorted(rel_files(UP)):
        up = os.path.join(UP, rel)
        base = os.path.join(BASE, rel)
        ours = os.path.join(OURS, rel)

        if rel.startswith("test/") or rel.startswith("standard/"):
            skipped.append(rel)
            continue

        if not os.path.exists(base):
            added.append(rel)
            if apply:
                write_crlf(ours, read(up))
            continue

        if same(base, up):
            continue  # 上游没动

        if not os.path.exists(ours):
            added.append(rel)
            if apply:
                write_crlf(ours, read(up))
            continue

        if same(base, ours):
            replaced.append(rel)
            if apply:
                write_crlf(ours, read(up))
            continue

        # 三方合并
        cur_t = os.path.join(TMP, "cur")
        base_t = os.path.join(TMP, "base")
        other_t = os.path.join(TMP, "other")
        for p, src in ((cur_t, ours), (base_t, base), (other_t, up)):
            with open(p, "wb") as f:
                f.write(norm(read(src)))
        r = subprocess.run(
            ["git", "merge-file", "-p", "--marker-size=7", cur_t, base_t, other_t],
            capture_output=True,
        )
        out = r.stdout
        if b"<<<<<<<" in out:
            conflicts.append(rel)
            if apply:
                with open(os.path.join(TMP, "conflict_" + rel.replace("/", "_")), "wb") as f:
                    f.write(out)
        else:
            merged.append(rel)
            if apply:
                write_crlf(ours, out)

    print(f"新增 {len(added)}  直接替换 {len(replaced)}  自动合并 {len(merged)}  冲突 {len(conflicts)}")
    for r in added:
        print("  + " + r)
    for r in merged:
        print("  ~ " + r)
    for r in conflicts:
        print("  ! " + r)
    if not apply:
        print("\n(dry-run，加 --apply 才写盘)")


if __name__ == "__main__":
    main()
