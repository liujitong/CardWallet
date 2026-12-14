"""PyInstaller 打包入口（**不要**改用 `cardwallet_pc/__main__.py`）。

`__main__.py` 里是 `from .app import main` 这样的相对导入——`python -m cardwallet_pc`
时 `__package__` 是 `cardwallet_pc`，没问题；但 PyInstaller 是把入口文件当**顶层
脚本**执行的，那时没有父包，相对导入会直接抛
`ImportError: attempted relative import with no known parent package`。
所以打包必须走这个绝对导入的启动器。
"""
from __future__ import annotations

import multiprocessing
import sys


def _main() -> int:
    from cardwallet_pc.app import main

    return main()


if __name__ == "__main__":
    # 冻结后若不声明，子进程（若有）会重新拉起整个 GUI
    multiprocessing.freeze_support()
    sys.exit(_main())
