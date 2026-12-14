"""桌面应用入口：命令行解析 + QApplication 启动 + 主窗口。

支持：
* `--data-dir` 指定数据目录（便携模式也可用程序目录下的 `portable.flag`）；
* `--db` 直接打开某个数据库文件（例如从 Android 拷过来的 `card_wallet.db`）；
* `--theme light|dark`、`--scale 1.15` 临时覆盖界面偏好；
* `--self-test` 无界面自检（创建/打开数据库、跑一遍聚合与加密向量），
  用于打包后验证依赖是否齐全。
"""
from __future__ import annotations

import argparse
import os
import sys

from . import __version__


def ensure_utf8_console() -> None:
    """让命令行输出走 UTF-8，否则中文 Windows 上 `--self-test` 会直接崩。

    实测坑：控制台默认代码页是 GBK，而 `format_amount()` 用的是 U+00A5（¥），
    GBK 里没有这个码位（GBK 的全角￥是 U+FFE5），`print` 会抛
    `UnicodeEncodeError: 'gbk' codec can't encode character '\\xa5'`。
    源码运行没事，是因为开发环境的 stdout 恰好是 UTF-8——一打包就暴露。

    处理：先把控制台代码页切成 65001，再把标准流重新配置成 UTF-8
    （`errors="replace"` 兜底，宁可个别字符变 ? 也不能整个命令挂掉）。
    """
    if os.name == "nt":
        try:
            import ctypes

            ctypes.windll.kernel32.SetConsoleOutputCP(65001)
        except Exception:  # noqa: BLE001 - 没有控制台（GUI 启动）时正常失败
            pass
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is None:
            continue
        try:
            reconfigure(encoding="utf-8", errors="replace")
        except (ValueError, OSError):
            pass


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="cardwallet-pc", description=f"CardWallet PC 端 {__version__}")
    parser.add_argument("--data-dir", help="数据目录（默认按平台约定）")
    parser.add_argument("--db", help="直接打开的数据库文件路径")
    parser.add_argument("--theme", choices=["light", "dark"], help="覆盖主题")
    parser.add_argument("--scale", type=float, help="覆盖字体缩放，例如 1.15")
    parser.add_argument("--self-test", action="store_true",
                        help="无界面自检后退出（打包验证用）")
    parser.add_argument("--version", action="version",
                        version=f"CardWallet PC {__version__}")
    return parser


def run_self_test(data_dir: str | None, db_path: str | None) -> int:
    """无界面自检：验证 Qt DLL、数据层与加密向量。"""
    # 必须真正加载 QtCore/QtWidgets。过去只测数据层，导致不兼容 Qt DLL 被打进
    # 正式包后仍显示“冻结自检通过”，直到用户双击才暴露。
    from PySide6.QtCore import qVersion
    from .data import db as dbmod
    from .data.repositories import Repository
    from .domain import analytics
    from .domain.money import format_amount
    from .sync import crypto

    if data_dir:
        work = data_dir
    else:
        # 自检也遵守 3.1 的便携目录约束，不能借 tempfile 写入 AppData。
        runtime_dir = (os.path.dirname(sys.executable) if getattr(sys, "frozen", False)
                       else os.getcwd())
        work = os.path.join(runtime_dir, "CardWalletData", "self-test")
    os.makedirs(work, exist_ok=True)
    target = db_path or os.path.join(work, dbmod.APP_DATABASE_NAME)
    # `--db` 是**用户指定的文件**，只读打开：自检是拿它当端到端证据用的，
    # 绝不能把这份库（可能已经发布过 sha256）改成 WAL 或就地迁移。
    conn, info = dbmod.open_database(target, backup_dir=os.path.join(work, "backups"),
                                     read_only=bool(db_path))
    repo = Repository(conn)
    overview = analytics.build_overview(repo, {"CNY": 1})
    print(f"数据库：{target}")
    print(f"动作：{info['action']}　user_version={info['to']}")
    print(f"建表语句数：{len(dbmod.schema_statements())}")
    print(f"Qt Core：{qVersion()}　DLL：可用")
    # 矢量渲染是否真的进了包。
    #
    # 这一行是**打包验证的关键证据**：GUI 冒烟只看「窗口能不能起来」，
    # 而 SVG 渲染缺了**不会报错**——卡面上的银行横版 Logo 与卡组织 Logo 会
    # 静默退化成「品牌色色块 + 首字」，导航图标则整片消失。界面照样起得来，
    # 所以冒烟通过完全不能证明 QtSvg 被打进去了。必须让冻结产物自己报出来。
    #
    # （4.0 删掉 qfluentwidgets 之后，QtSvg 从「Fluent 的意外依赖」变成
    # 我们自己的正式依赖：银行与卡组织的 Logo 在数据库里就是 SVG 文本。）
    from .ui import icons
    svg_ok = icons.available()
    print(f"矢量渲染：{'可用' if svg_ok else '不可用（卡面 Logo 与导航图标会缺失）'}")
    print(f"净资产：{format_amount(overview.net_worth_cny)}")

    # 加密格式自检：固定 salt/IV 下往返 + 头部字段，不依赖随机源
    salt = bytes(range(16))
    iv = bytes(range(12))
    blob = crypto.encrypt_bytes(b"cardwallet-selftest", "self-test-password",
                                salt=salt, iv=iv)
    header = crypto.read_header(blob)
    roundtrip = crypto.decrypt_bytes(blob, "self-test-password")
    ok = (blob[:9] == b"CWBACKUP3"
          and header["iterations"] == 210_000
          and header["salt_hex"] == salt.hex()
          and header["iv_hex"] == iv.hex()
          and roundtrip == b"cardwallet-selftest")
    wrong_password_rejected = False
    try:
        crypto.decrypt_bytes(blob, "wrong-password-xx")
    except crypto.BackupCryptoError:
        wrong_password_rejected = True
    print(f"加密格式自检：{'通过' if ok else '不一致'}"
          f"　错误密码拒绝：{'是' if wrong_password_rejected else '否'}")
    conn.close()
    print("自检完成。")
    return 0 if ok and wrong_password_rejected else 1


def main(argv: list[str] | None = None) -> int:
    ensure_utf8_console()
    args = build_parser().parse_args(argv)

    if args.self_test:
        return run_self_test(args.data_dir, args.db)

    from PySide6.QtCore import Qt
    from PySide6.QtWidgets import QApplication, QMessageBox

    # 高 DPI：Qt6 默认启用，这里只关闭分数缩放的圆整，让界面更贴近系统设置
    QApplication.setHighDpiScaleFactorRoundingPolicy(
        Qt.HighDpiScaleFactorRoundingPolicy.PassThrough)

    app = QApplication(sys.argv[:1] + [])
    app.setApplicationName("CardWallet")
    app.setApplicationVersion(__version__)
    app.setOrganizationName("CardWallet")

    from .ui.context import AppContext
    from .ui.main_window import MainWindow

    if args.data_dir:
        os.environ.setdefault("CARDWALLET_DATA_DIR", args.data_dir)

    ctx = AppContext(args.data_dir)
    if args.db:
        try:
            # 用户指定的那份文件**只读打开**：它可能是他唯一的备份，
            # 打开看一眼不该把它的 journal_mode 改掉、更不该就地迁移。
            ctx.open_database(args.db, read_only=True)
        except Exception as exc:  # noqa: BLE001
            QMessageBox.critical(None, "无法打开数据库",
                                 f"{exc}\n\n程序将改用默认数据库继续启动。")
            ctx.open_database(ctx.db_path)
    if args.theme:
        ctx.prefs.theme = args.theme
    if args.scale:
        ctx.prefs.font_scale = float(args.scale)

    window = MainWindow(ctx)
    window.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
