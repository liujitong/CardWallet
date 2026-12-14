"""把「国家开发银行」横版 SVG logo 复制进 Android 资源目录。

目录重构后 Android 工程位于 android/，路径已同步更新。
用法： python tools/copy_cdb.py <源 svg 路径>
不传参时回落到默认下载目录。
"""
import os
import shutil
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DST = os.path.join(REPO, "android", "app", "src", "main", "assets", "cdb_horizontal.svg")
DEFAULT_SRC = os.path.join(os.path.expanduser("~"), "Downloads", "国家开发银行横.svg")


def main() -> int:
    src = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SRC
    if not os.path.exists(src):
        print(f"source not found: {src}")
        return 1
    os.makedirs(os.path.dirname(DST), exist_ok=True)
    shutil.copy2(src, DST)
    print(f"copied -> {DST} ({os.path.getsize(DST)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
