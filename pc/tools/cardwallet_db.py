#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""CardWallet 数据库工具的命令行入口。

放在这里而不是塞进 GUI：用户遇到「库版本不对 / 库里一堆没用的东西」时，
往往正是 **App 打不开** 的时候，那时根本轮不到 GUI 出场。

    python tools/cardwallet_db.py inspect <db>
    python tools/cardwallet_db.py clean   <db> -o clean.db
    python tools/cardwallet_db.py export  <db> -o copy.db
    python tools/cardwallet_db.py convert <db> -o cardwallet2.db

真正的实现在 `cardwallet_pc.data.dbtool`，这里只负责把包路径补上。
"""
from __future__ import annotations

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from cardwallet_pc.data.dbtool import run  # noqa: E402

if __name__ == "__main__":
    raise SystemExit(run(sys.argv[1:]))
