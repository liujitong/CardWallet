"""生成发布产物的 SHA-256 清单。

为什么要一个脚本而不是手敲：发布规则要求 `.sha256` 必须是
`<hash> *<文件名>` 格式（`sha256sum -c` 才认得），而且清单里的每个哈希
都必须是**当场算的**——「我记得上次是这个哈希」正是发布事故的来源。
"""
from __future__ import annotations

import glob
import hashlib
import os
import sys

DIST = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "dist")


def _private_paths() -> list[str]:
    """私有交付物按**通配符**发现，不写死某个文件名。

    写死过一次（`CardWallet-1.2-20261005-import.db`），结果换了交付库之后
    脚本直接「缺少文件」退出，等于把清单卡在上一轮。读者还会以为那份旧库
    就是当前交付物——比缺一条更糟，因为它看起来是对的。
    """
    hits = sorted(
        glob.glob(os.path.join(DIST, "private", "CardWallet-*-import.db"))
        + glob.glob(os.path.join(DIST, "private", "*.db"))
    )
    paths = [os.path.relpath(p, DIST).replace("\\", "/") for p in hits]
    for extra in ("conversion-report.md",):
        candidate = os.path.join(DIST, "private", extra)
        if os.path.exists(candidate):
            paths.append(os.path.relpath(candidate, DIST).replace("\\", "/"))
    seen: list[str] = []
    for p in paths:
        if p not in seen:
            seen.append(p)
    return seen


GROUPS = [
    ("Android（dist/current/android/）", ["current/android"]),
    ("PC（dist/current/pc/）", ["current/pc"]),
    # 结构脚本也是交付物：用户可能拿 `v2_to_v3.sql` 去改自己的库，
    # 对不上号的脚本比没有更糟——所以一并进清单。
    ("数据库脚本（dist/current/sql/）", ["current/sql"]),
    ("私有交付（dist/private/，不进 Git、不进公开发布包）", _private_paths()),
]


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    lines = ["# CardWallet 发布产物 SHA-256 清单",
             "# 校验：在对应目录里 sha256sum -c <文件名>.sha256", ""]
    for title, rels in GROUPS:
        lines.append(f"## {title}")
        for rel in rels:
            base = os.path.join(DIST, rel)
            if os.path.isdir(base):
                for name in sorted(os.listdir(base)):
                    p = os.path.join(base, name)
                    if os.path.isfile(p) and not name.endswith(".sha256"):
                        rel_path = os.path.relpath(p, DIST).replace("\\", "/")
                        lines.append(f"{sha256(p)}  {rel_path}")
            elif os.path.exists(base):
                rel_path = os.path.relpath(base, DIST).replace("\\", "/")
                lines.append(f"{sha256(base)}  {rel_path}")
            else:
                print(f"缺少：{base}", file=sys.stderr)
                return 1
        lines.append("")
    out = os.path.join(DIST, "reports", "RELEASE-SHA256.txt")
    with open(out, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("\n".join(lines))
    print("\n".join(lines))
    return 0


if __name__ == "__main__":
    sys.exit(main())
