# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller 打包配置：one-file（单文件）发行。

设计取舍：
* **one-file**（用户明确要求「最后打包只输出一个 .exe」）。代价要说清楚：
  每次启动都要把约 130MB 的内容解到 `%TEMP%\\_MEIxxxx`，**冷启动会慢**
  （首次 3~8 秒，视磁盘与杀软而定）。换来的是分发面只有**一个文件**，
  不会出现「解压后少了个 dll」这类问题。
* **激进裁剪 Qt**：本应用只 import 了 QtCore / QtGui / QtWidgets，其余
  （WebEngine / Quick / QML / 3D / Charts / Multimedia / Sql / Test …）全部排除，
  否则光 PySide6 就能顶到 300MB+。
* **保留 Qt 平台插件**：`platforms/qwindows.dll` 必须留，否则 Windows 上起不来。

产物：`dist/CardWallet.exe`（单文件）。

## 数据目录与 one-file 的关系（重要）

one-file 下有两套"目录"，绝不要搞混：

| 名字 | 位置 | 用途 |
| --- | --- | --- |
| `sys._MEIPASS` | `%TEMP%\\_MEIxxxx`，**每次启动不同、退出即删** | PyInstaller 解包运行时的地方 |
| exe 所在目录 | 用户把 .exe 放在哪就在哪 | **用户数据**（`CardWalletData/`） |

`default_data_dir()` 走的是后者（`sys.executable` 的父目录），
**绝不能**写成 `_MEIPASS`，否则数据一退出就消失。
"""
import os

PC_ROOT = os.path.abspath(os.path.dirname(SPEC))
PKG = os.path.join(PC_ROOT, "cardwallet_pc")

# 建表脚本的文件名**从代码里派生，绝不写死**。
#
# 2026-09-17 打包时抓到：这里原本写着 `schema_v21.sql`，而
# `cardwallet_pc/data/db.py` 是 `f"schema_v{TARGET_VERSION}.sql"`（当时已是 22）。
# 后果是**源码自检通过、冻结产物自检失败**：
#     FileNotFoundError: '...\_MEI00003a382\cardwallet_pc\sql\schema_v22.sql'
# 因为打进包里的还是 v21 那份文件，运行时按常量去找 v22。同一次改动让两个数字
# 分头更新，只有一处被改到——与 §4「版本号只准有一个来源」是同一类缺陷，
# 只是这份副本藏在打包配置里，更容易漏。
#
# 现在从 `dbmod.TARGET_VERSION` 读，改数据库版本时这里自动跟随；下面的断言保证
# 文件真的存在，而不是把错误推迟到用户第一次启动。
import sys
sys.path.insert(0, PC_ROOT)
from cardwallet_pc.data import db as _dbmod          # noqa: E402

SCHEMA_FILE = f"schema_v{_dbmod.TARGET_VERSION}.sql"
SCHEMA_PATH = os.path.join(PKG, "sql", SCHEMA_FILE)
if not os.path.exists(SCHEMA_PATH):
    raise SystemExit(
        f"cardwallet.spec：建表脚本缺失 {SCHEMA_PATH}\n"
        f"（TARGET_VERSION={_dbmod.TARGET_VERSION}，"
        f"sql 目录下现有：{sorted(os.listdir(os.path.join(PKG, 'sql'))) }）")

# 迁移脚本同样从版本号派生，并且**必须真的打进包里**：
# `data/migrations.py` 的 `_load_migration_script()` 在 import 期就会读它，
# 漏了不是「迁移跑一半」，而是 PC 端**启动即崩**（FileNotFoundError）。
MIGRATION_FILE = f"v{_dbmod.TARGET_VERSION - 1}_to_v{_dbmod.TARGET_VERSION}.sql"
MIGRATION_PATH = os.path.join(PKG, "sql", MIGRATION_FILE)
if not os.path.exists(MIGRATION_PATH):
    raise SystemExit(
        f"cardwallet.spec：迁移脚本缺失 {MIGRATION_PATH}\n"
        f"（先跑 python tools/gen_room_baseline.py --write）")

datas = [
    # 运行时唯一需要的资源：建表脚本与迁移脚本。JSON 只是构建期中间产物，不打进去。
    (SCHEMA_PATH, os.path.join("cardwallet_pc", "sql")),
    (MIGRATION_PATH, os.path.join("cardwallet_pc", "sql")),
    (os.path.join(PKG, "assets", "cardwallet.ico"),
     os.path.join("cardwallet_pc", "assets")),
]

# Qt6Core 依赖 ICU，而 ICU 在 one-file 解包根目录加载；其 MSVC 运行库也必须位于
# 同一搜索目录。仅让 PyInstaller 把这些 DLL 放进 PySide6/ 子目录会导致
# ``ImportError: DLL load failed while importing QtCore``。
PYSIDE_ROOT = os.path.dirname(__import__("PySide6").__file__)
binaries = [
    (os.path.join(PYSIDE_ROOT, name), ".")
    for name in (
        "msvcp140.dll", "msvcp140_1.dll", "msvcp140_2.dll",
        "vcruntime140.dll", "vcruntime140_1.dll", "concrt140.dll",
    )
]

# 只留这三个 Qt 命名空间，其余一律排除
QT_KEEP = {"QtCore", "QtGui", "QtWidgets"}

# 矢量渲染是我们**自己的正式依赖**，不是谁的附带品：
#   cardwallet_pc/ui/cardface.py -> QSvgRenderer 画银行横版 Logo 与卡组织 Logo
#   cardwallet_pc/ui/icons.py    -> QSvgRenderer 画导航图标
#
# 银行与卡组织的 Logo 在数据库里大量以 **SVG 文本**存放
# （`banks.horizontalLogoSvg` / `card_organization_logos.svgData`），
# 所以只读可视化端离不开它。
#
# 它是**静默失败**的那一类：缺了不会报错，只会让卡面上的银行 Logo 退化成
# 「品牌色色块 + 首字」、导航图标整片消失——界面照样起得来，冒烟能过，
# 极难在发布前发现。所以 `--self-test` 会专门打印一行矢量渲染探针。
#
# 三个加起来约 1MB（Qt6Svg 609KB + Qt6Xml ~100KB + 两个 .pyd），
# 对比 WebEngine 的 194MB 完全可以忽略。所以从 QT_ALL 里摘出来，不进 excludes。
#
# 3.x 这三个是给 qfluentwidgets 用的（它 `common/icon.py` 在模块级 import
# QSvgRenderer），4.0 删掉那个依赖之后它们保留下来，改由我们自己使用。
QT_REQUIRED = {"QtSvg", "QtSvgWidgets", "QtXml"}

QT_ALL = [
    "Qt3DAnimation", "Qt3DCore", "Qt3DExtras", "Qt3DInput", "Qt3DLogic",
    "Qt3DRender", "QtAxContainer", "QtBluetooth", "QtCharts", "QtConcurrent",
    "QtDataVisualization", "QtDBus", "QtDesigner", "QtDesignerComponents",
    "QtGraphs", "QtGraphsWidgets", "QtHelp", "QtHttpServer", "QtLocation",
    "QtMultimedia", "QtMultimediaWidgets", "QtNetwork", "QtNetworkAuth",
    "QtNfc", "QtOpcUa", "QtOpenGL", "QtOpenGLWidgets", "QtPdf", "QtPdfWidgets",
    "QtPositioning", "QtPrintSupport", "QtQml", "QtQuick", "QtQuick3D",
    "QtQuickControls2", "QtQuickTest", "QtQuickWidgets", "QtRemoteObjects",
    "QtScxml", "QtSensors", "QtSerialBus", "QtSerialPort", "QtSpatialAudio",
    "QtSql", "QtStateMachine", "QtSvg", "QtSvgWidgets", "QtTest", "QtTextToSpeech",
    "QtUiTools", "QtWebChannel", "QtWebEngineCore", "QtWebEngineQuick",
    "QtWebEngineWidgets", "QtWebSockets", "QtXml",
]
excludes = [f"PySide6.{name}" for name in QT_ALL
            if name not in QT_KEEP and name not in QT_REQUIRED]
excludes += [
    "PySide6.scripts",
    # 科学计算/图形栈：本应用一个都不用
    "numpy", "scipy", "pandas", "matplotlib", "PIL", "cv2", "IPython",
    # 打包/测试期依赖
    "pytest", "_pytest", "PyInstaller",
    "tkinter",
    # 非 Windows 平台的钥匙串后端（本机只用 Windows 凭据管理器）
    "secretstorage", "jeepney", "dbus",
    "keyring.backends.libsecret", "keyring.backends.SecretService",
    "keyring.backends.kwallet", "keyring.backends.macOS",
]
# 注意：不要排除 setuptools / distutils / pkg_resources / unittest。
# PyInstaller 自带的 hook-distutils 会把 setuptools._distutils 别名成 distutils，
# 若 distutils 已被标成 ExcludedModule，这一步会直接抛
# `ValueError: Target module "distutils" already imported as ...`。

a = Analysis(
    # 用 pc_launcher.py 而不是 cardwallet_pc/__main__.py：后者是相对导入，
    # PyInstaller 当顶层脚本跑时会 ImportError。
    [os.path.join(PC_ROOT, "pc_launcher.py")],
    pathex=[PC_ROOT],
    binaries=binaries,
    datas=datas,
    hiddenimports=[
        # keyring 的后端是运行时按名字导入的，静态分析看不见
        "keyring.backends.Windows",
        # SVG 渲染（见上面 QT_REQUIRED 的说明）。这三个是**运行时按类型**使用的，
        # PyInstaller 的静态分析不总能从 `from PySide6.QtSvg import QSvgRenderer`
        # 推出整个命名空间，显式列出来更稳妥。
        "PySide6.QtSvg",
        "PySide6.QtSvgWidgets",
        "PySide6.QtXml",
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=excludes,
    noarchive=False,
    optimize=0,
)

# Qt 6.11.1 在 Windows 上链接系统 ICU 转发库 ``System32/icuuc.dll``。
# 构建环境 PATH 里另有 Poppler 的同名 ICU 78，PyInstaller 会误收它，虽然文件名
# 一样但导出 ABI 不同，最终表现为 ``import QtCore: DLL load failed``。不要把这个
# 外来 ICU 打进包，让 Windows 正常解析自己的系统 ICU。
a.binaries = type(a.binaries)(
    item for item in a.binaries
    if os.path.basename(item[0]).lower() not in {"icuuc.dll", "icudt78.dll"}
)

pyz = PYZ(a.pure)

# one-file：把 a.binaries / a.datas 一并交给 EXE，并且**不要**再写 COLLECT。
# 少了这一步就退化成 one-folder（exe 旁边一堆 dll），分发面不再是单文件。
# 不设 runtime_tmpdir（走默认）：解包到系统临时目录，`%TEMP%\_MEIxxxx`，
# 退出时自动清理——不要去动它，更不能把用户数据写进去。
exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name="CardWallet",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    upx_exclude=[],
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=os.path.join(PKG, "assets", "cardwallet.ico"),
)
