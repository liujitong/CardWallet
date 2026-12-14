"""PC 端一键打包：PyInstaller one-file → 校验 → 落 dist/。

**分发面只有一个 `.exe`**（用户明确要求）。所有 dll、Qt 插件、Python 运行时
都在 exe 内部，`build/pyinstaller-dist/` 里除了那一个文件不该有别的。

流程（任一步失败即中止，绝不产出「看起来成功」的包）：

1. 源码自检 `python -m cardwallet_pc --self-test`；
2. PyInstaller 按 `cardwallet.spec` 构建（中间产物留在 pc/build/）；
3. **断言 dist 目录里只有一个 exe**——单文件是产品的硬要求，
   多一个文件就说明 spec 退化成了 one-folder，必须当场失败；
4. **对打包出来的 exe 自身**再跑一次 `--self-test`——这一步才真正证明依赖没漏；
5. 真实启动一次冻结 GUI，确认能起来；
6. **确认 exe 旁边没有运行期数据目录**（见下）；
7. 记录大小，超预算直接报错；
8. **把 exe 单独复制到一个空目录里再跑一次**——第 4~6 步都碰过构建树，
   只有这一步验证的是「用户拿到的那个孤立文件」能不能自己活；
9. 复制到 `dist/current/pc/`，写 `.sha256`，并把构建报告写进 `dist/reports/`。

## 为什么第 3 步是硬断言

`cardwallet.spec` 只要漏掉「把 `a.binaries` / `a.datas` 传给 `EXE()`」，
PyInstaller 就会**静默**退化成 one-folder：exe 照样生成、照样能跑、
自检照样通过，只是旁边多了 250 个文件。定体积、定分发面全部失效。
所以这里不看日志、不看 spec，直接数 dist 目录里的文件。

## 为什么第 6 步是硬断言而不是「清理一下就好」

3.1.1 的包被污染过：`CardWallet/CardWalletData/` 里混进了
`card_wallet.db`、`.db-wal`（515KB）、`.db-shm`、`settings.json`，
条目数从 159 涨到 234。原因是 `gui_startup_smoke()` 在打包目录里就地把 exe
跑起来，程序按设计把数据写到了 `exe目录/CardWalletData/`。

当时的清理只删了 `CardWalletData/self-test` 子目录，`self-test` 之外的文件
原样留在树里被压进 zip——**每一份安装都会带上一个预建的数据库**。
（已核对那份库是空的：`user_version=20`、22 表、卡片 0、资产 0，
没有泄露用户数据，但缺陷性质依然严重。）

现在的做法是**两手都要**：
* 让自检与 GUI 冒烟都通过 `--data-dir` 指到 `build/` 下的临时目录，
  根本不往产物树里写；
* 打包前再断言一次「产物树里不存在 CardWalletData」。

只做前者不够——将来有人改了自检的落盘位置，防线就悄悄没了。
断言会立刻报错，而不是又发一个脏包出去。

## 数据落在哪（one-file 的第二个坑）

用户数据在 **exe 所在目录** 的 `CardWalletData/`（`default_data_dir()`），
不是 `%TEMP%\\_MEIxxxx`（那是解包目录，退出即删）。
第 8 步会**专门验证**这一点：把 exe 复制到一个空目录、**不带 `--data-dir`**
跑一次自检，然后断言那个空目录里真的长出了 `CardWalletData/`。

用法：
    python tools/build_pc.py                # 完整构建
    python tools/build_pc.py --skip-tests   # 跳过第 1 步
    python tools/build_pc.py --reuse        # 复用已有构建，只做 4~9 步
"""
from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import time

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
sys.path.insert(0, PC_ROOT)

from cardwallet_pc import __version__  # noqa: E402

SPEC = os.path.join(PC_ROOT, "cardwallet.spec")
BUILD_DIR = os.path.join(PC_ROOT, "build")
WORK_PATH = os.path.join(BUILD_DIR, "pyinstaller-work")
DIST_PATH = os.path.join(BUILD_DIR, "pyinstaller-dist")

#: one-file：`DIST_PATH` 里**只有**这一个 exe，一切 dll/资源都在它内部。
APP_DIR = DIST_PATH
EXE_NAME = "CardWallet.exe"
APP_EXE = os.path.join(DIST_PATH, EXE_NAME)

#: 自检 / GUI 冒烟的落盘目录。**必须在打包树之外**，否则会被压进发布包。
SMOKE_DATA_DIR = os.path.join(BUILD_DIR, "smoke-data")

SHARED_DIST = os.path.join(REPO_ROOT, "dist", "current", "pc")
#: 构建日志、清单、测试报告都落这里（dist 规则：日志不进 current）。
REPORTS_DIR = os.path.join(REPO_ROOT, "dist", "reports")
#: 分发面就是一个 exe，不再是 zip。
ARCHIVE_NAME = f"CardWallet-PC-{__version__}-win64.exe"

#: 运行期数据目录名。它**只应在用户机器上出现**，绝不允许出现在产物树里。
DATA_DIR_NAME = "CardWalletData"

# 3.1 起取消原 120 MB 目标；发布物的硬上限统一为 512 MiB，不允许通过环境变量绕过。
SIZE_BUDGET_BYTES = 512 * 1024 * 1024


def _run(cmd: list[str], **kwargs) -> None:
    print("$ " + " ".join(cmd), flush=True)
    subprocess.run(cmd, check=True, **kwargs)


def _set_aside(path: str) -> str | None:
    """把旧的构建目录**改名**让位，而不是删掉。

    这里刻意不用 `shutil.rmtree`，也不用 PyInstaller 的 `--clean`：两者都会在
    一次调用里删掉成百上千个文件，沙箱的批量删除守卫会直接拦下（实测
    `SAFE_DELETE_BULK_CONFIRM_REQUIRED`）。改名是同盘原子操作，同样快，
    也不触发守卫。代价是 build/ 会累积旧目录——清理交给用户。
    """
    if not os.path.exists(path):
        return None
    stamp = time.strftime("%Y%m%d-%H%M%S")
    stale = f"{path}.old-{stamp}"
    counter = 1
    while os.path.exists(stale):
        stale = f"{path}.old-{stamp}-{counter}"
        counter += 1
    os.rename(path, stale)
    return stale


def _decode_console(raw: bytes) -> str:
    """子进程输出解码：优先 UTF-8，退回系统代码页，最后容忍性替换。

    冻结后的 exe 会自己把控制台切成 UTF-8（见 `app.ensure_utf8_console`），
    但 PyInstaller 自身的告警、以及还没走到那段代码就崩溃时的输出，仍可能是
    系统代码页（中文 Windows 上是 GBK）。按 UTF-8 硬解会抛
    UnicodeDecodeError，把真正的报错盖掉。
    """
    if raw is None:
        return ""
    for encoding in ("utf-8", "mbcs", "gbk"):
        try:
            return raw.decode(encoding)
        except (UnicodeDecodeError, LookupError):
            continue
    return raw.decode("utf-8", errors="replace")


def _smoke_env() -> dict:
    """冒烟子进程的环境：不强塞 QT_QPA_PLATFORM。

    4.0 起 PC 端只读、也没有自动同步，所以不再需要
    `CARDWALLET_DISABLE_AUTO_SYNC=1`——网络只在用户显式点「刷新列表 / 恢复」时
    发生，构建流程里没有任何路径会自动联网。**但 `--data-dir` 仍然必须显式指向
    打包树之外**，见 `gui_startup_smoke` 的说明：GUI 一启动就会建库。
    """
    env = os.environ.copy()
    return env


def self_test(cmd: list[str], label: str, data_dir: str | None = None,
              expect_svg: bool = False) -> None:
    """跑 --self-test；冻结版要额外确认关键结论都出现在输出里。

    `data_dir` 一定要传：默认情况下自检会写在
    `exe目录/CardWalletData/self-test`，那个目录**就在打包树里**。

    `expect_svg` 只有冻结产物才要求。原因和 3.x 的 Fluent 一样，是**静默失败**：
    QtSvg 缺了不会报错，只会让卡面上的银行 Logo 与卡组织徽章退化成「品牌色块 +
    首字」、导航图标整片消失——界面照样起得来，GUI 冒烟照样通过。所以「冒烟过了」
    根本不能证明 QtSvg 被打进了包，必须让冻结产物自己把可用性报出来。
    """
    print(f"---- 自检（{label}）----", flush=True)
    full = cmd + ["--self-test"]
    if data_dir:
        full += ["--data-dir", data_dir]
    result = subprocess.run(full, capture_output=True, cwd=PC_ROOT,
                            env=_smoke_env())
    stdout = _decode_console(result.stdout)
    print(stdout.strip())
    if result.returncode != 0:
        print(_decode_console(result.stderr).strip(), file=sys.stderr)
        raise SystemExit(f"{label} 自检失败（退出码 {result.returncode}）")
    keywords = ["加密格式自检：通过", "错误密码拒绝：是"]
    if expect_svg:
        keywords.append("矢量渲染：可用")
    for keyword in keywords:
        if keyword not in stdout:
            extra = ""
            if keyword.startswith("矢量"):
                extra = ("\nQtSvg / QtSvgWidgets / QtXml 没被收进产物。请检查 "
                         "cardwallet.spec 的 QT_REQUIRED 与 hiddenimports——"
                         "缺了它，卡面上的银行 Logo 与卡组织徽章会静默退化成色块。")
            raise SystemExit(f"{label} 自检输出缺少关键结论：{keyword}{extra}")
    print(f"---- {label} 自检通过 ----", flush=True)


def gui_startup_smoke(exe: str, data_dir: str) -> None:
    """真实启动冻结 GUI；5 秒内异常退出即判构建失败。

    **`--data-dir` 必须显式指向打包树之外**。GUI 一启动就会建库、写
    `settings.json`；默认位置是 `exe目录/CardWalletData`，也就是打包树内部，
    跑完这一趟树里就多出一个数据库，随后被打进 zip。
    """
    print("---- GUI 启动冒烟 ----", flush=True)
    env = _smoke_env()
    env.pop("QT_QPA_PLATFORM", None)  # 按最终用户双击时的真实平台插件启动
    proc = subprocess.Popen(
        [exe, "--data-dir", data_dir], cwd=os.path.dirname(exe), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    try:
        return_code = proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        print("---- GUI 启动冒烟通过 ----", flush=True)
        return
    stdout, stderr = proc.communicate()
    raise SystemExit(
        "冻结 GUI 启动失败（退出码 %s）\n%s\n%s" % (
            return_code, _decode_console(stdout), _decode_console(stderr)))


def assert_no_runtime_data(app_dir: str) -> None:
    """产物树里**不允许**存在任何运行期数据目录或数据库文件。

    这是发布前的最后一道闸。自检和 GUI 冒烟都已经改到打包树外跑了，但这里是
    独立断言——将来有人调整落盘位置，防线不会跟着一起消失，而是当场构建失败。
    """
    offenders: list[str] = []
    app_root = os.path.abspath(app_dir)
    for root, dirs, files in os.walk(app_root):
        for name in list(dirs):
            if name == DATA_DIR_NAME:
                offenders.append(os.path.relpath(
                    os.path.join(root, name), app_root))
        for name in files:
            lowered = name.lower()
            if (lowered.endswith((".db", ".db-wal", ".db-shm", ".sqlite",
                                  ".sqlite3"))
                    or lowered == "settings.json"):
                offenders.append(os.path.relpath(
                    os.path.join(root, name), app_root))
    if offenders:
        listing = "\n".join(f"  - {p}" for p in sorted(offenders))
        raise SystemExit(
            "打包产物里出现了运行期数据（会被分发给用户，属于严重缺陷）：\n"
            f"{listing}\n"
            "常见原因：某处启动流程没有传 --data-dir，默认写到了 exe 目录下的 "
            f"{DATA_DIR_NAME}/。请检查 build_pc.py 的自检与 GUI 冒烟调用。")
    print(f"---- 产物无运行期数据（{DATA_DIR_NAME} / *.db / settings.json）----",
          flush=True)


def assert_single_exe(dist_dir: str) -> None:
    """断言 dist 目录里**只有**那一个 exe。

    这是「单文件发行」的唯一把关点。spec 里只要漏了把 `a.binaries` / `a.datas`
    传给 `EXE()`，PyInstaller 会**静默**退化成 one-folder：exe 照样生成、
    自检通过、GUI 冒烟通过，只是旁边多出几百个文件。所有"体积""单文件"
    的约束全部失效，而且没有任何日志会提示。

    所以这里不用任何间接证据，直接数目录里的文件。
    """
    entries = sorted(os.listdir(dist_dir))
    extra = [n for n in entries if n != EXE_NAME]
    if extra:
        raise SystemExit(
            f"打包结果是 one-folder，不是单文件：{dist_dir} 里除 {EXE_NAME} 外还有 "
            f"{len(extra)} 个条目。\n"
            f"  前几个：{extra[:8]}\n"
            "请检查 cardwallet.spec：one-file 必须把 a.binaries / a.datas 一起传给 "
            "EXE()，并且**不要**再写 COLLECT()。")
    if not os.path.exists(APP_EXE):
        raise SystemExit(f"dist 目录里找不到 {EXE_NAME}：{dist_dir}")
    print(f"---- 单文件确认（{dist_dir} 里只有 {EXE_NAME}）----", flush=True)


def verify_released_exe(exe: str) -> None:
    """把**发布用的那个 exe**单独放进空目录跑一次，验证三件事。

    为什么前面几步都过了还要再验一次：第 4~6 步跑的是
    `build/pyinstaller-dist/CardWallet.exe`，那是 PyInstaller 刚写完的构建树，
    旁边可能还留着构建期文件。用户拿到的却是**一个孤零零的 exe**。
    one-file 的全部风险正在这里：万一某个依赖其实没打进 exe、只是碰巧在构建
    目录里被找到，构建树上永远正常，换台干净机器就崩。

    所以这里换一个空目录、只放这一个 exe，断言：

    1. **没有同伴文件也能起来**（自包含）。反例就是上面那种"构建树上能跑"；
    2. 输出里有 `矢量渲染：可用`——缺 QtSvg 是静默失败，不显式断言就会
       悄悄退化成没有银行 Logo 的色块卡面；
    3. **不带 `--data-dir`、且工作目录在别处**时，`CardWalletData/` 长在
       **exe 旁边**而不是当前工作目录——这是「在这运行目录找数据文件」的
       唯一可执行验证（`default_data_dir()` 的行为）。

    每次都用一个带时间戳的全新目录，避免"上次跑剩的 CardWalletData 让断言
    假通过"。
    """
    print("---- 发布 exe 独立运行验收 ----", flush=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    root = os.path.join(BUILD_DIR, f"exe-verify-{stamp}")
    lone_dir = os.path.join(root, "dist")        # 只放 exe 的空目录
    outside = os.path.join(root, "data-outside")  # --data-dir 指向这里
    elsewhere = os.path.join(root, "cwd-elsewhere")  # 故意用别的工作目录
    for path in (lone_dir, outside, elsewhere):
        os.makedirs(path, exist_ok=True)

    lone = os.path.join(lone_dir, EXE_NAME)
    shutil.copy2(exe, lone)
    siblings = os.listdir(lone_dir)
    if siblings != [EXE_NAME]:
        raise SystemExit(f"独立验收目录里不该有别的文件：{siblings}")

    # --- 1 + 2：显式 --data-dir，证明 QtCore 与加密依赖都真正打进单文件
    result = subprocess.run(
        [lone, "--self-test", "--data-dir", outside],
        capture_output=True, cwd=elsewhere, env=_smoke_env(), timeout=300,
    )
    stdout = _decode_console(result.stdout)
    if result.returncode != 0:
        print(_decode_console(result.stderr).strip(), file=sys.stderr)
        raise SystemExit(
            f"单独一个 exe 跑不起来（退出码 {result.returncode}）。"
            "多半是某个依赖只在构建目录里被找到、并没有真的打进 exe。")
    for keyword in ("加密格式自检：通过", "Qt Core："):
        if keyword not in stdout:
            raise SystemExit(f"独立运行的 exe 自检输出缺少：{keyword}")

    # --- 3：不带 --data-dir，数据必须落在 exe 旁边，而不是当前工作目录
    if os.path.exists(os.path.join(lone_dir, DATA_DIR_NAME)):
        raise SystemExit("独立验收目录在第一步之后就被写入了数据目录，"
                         "无法验证落点；请换一个时间戳重跑。")
    result = subprocess.run(
        [lone, "--self-test"],
        capture_output=True, cwd=elsewhere, env=_smoke_env(), timeout=300,
    )
    if result.returncode != 0:
        print(_decode_console(result.stderr).strip(), file=sys.stderr)
        raise SystemExit(
            f"不带 --data-dir 时 exe 自检失败（退出码 {result.returncode}）")

    beside_exe = os.path.join(lone_dir, DATA_DIR_NAME)
    in_cwd = os.path.join(elsewhere, DATA_DIR_NAME)
    if not os.path.isdir(beside_exe):
        raise SystemExit(
            f"数据目录没有落在 exe 旁边：{beside_exe} 不存在。\n"
            "请检查 `default_data_dir()`——one-file 下它应该用 sys.executable，"
            "而不是 sys.argv[0] 或 sys._MEIPASS。")
    if os.path.isdir(in_cwd):
        raise SystemExit(
            f"数据目录落到了当前工作目录：{in_cwd}。这会让「数据在哪」随"
            "「从哪儿启动」而变，必须修掉。")

    print("---- 发布 exe 独立运行验收通过"
          f"（单文件可跑；数据落在 {DATA_DIR_NAME}/，紧邻 exe）----", flush=True)


def human(size: int) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if size < 1024 or unit == "GB":
            return f"{size:.2f} {unit}"
        size /= 1024
    return f"{size:.2f} GB"


def sha256_of(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_report(exe: str, report_path: str, digest: str,
                 exe_bytes: int) -> None:
    """把发布 exe 的元信息写进 `dist/reports/`。

    one-file 的分发面就一个文件，所以报告里没有"文件清单"可列——列出来就是
    一行 `CardWallet.exe`，没有信息量。真正需要留痕的是：
    **是哪个字节流**（sha256）、**多大**、**由什么构建的**（版本/解释器）。

    体积这里用**实际文件大小**，不是"构建树总计"。one-file 下这两者不是
    一回事：exe 内部是压缩过的归档，比展开后小得多。
    """
    os.makedirs(os.path.dirname(report_path), exist_ok=True)
    with open(report_path, "w", encoding="utf-8") as fh:
        fh.write(f"# {ARCHIVE_NAME}\n")
        fh.write("形态: one-file（单文件 exe，所有依赖在内部）\n")
        fh.write(f"sha256: {digest}\n")
        fh.write(f"exe_bytes: {exe_bytes}（{human(exe_bytes)}）\n")
        fh.write(f"python: {sys.version.split()[0]}\n")
        fh.write(f"pyinstaller: {_pyinstaller_version()}\n")
        fh.write(f"built_at: {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        fh.write(f"source_exe: {os.path.relpath(exe, REPO_ROOT)}\n")
        fh.write("\n## 分发面\n")
        fh.write("dist/current/pc/ 下只有本报告对应的那一个 .exe 与它的 .sha256。\n"
                 "数据目录 CardWalletData/ 由程序在 **exe 所在目录** 自行创建，"
                 "不出现在发布物里。\n")


def _pyinstaller_version() -> str:
    try:
        from PyInstaller import __version__ as version
        return str(version)
    except Exception:       # pragma: no cover - 仅用于报告
        return "未知"


def main(argv: list[str] | None = None) -> int:
    # 打包机可能仍是 GBK 控制台；冻结版自检输出含 emoji/中文时，不能让「打印日志」
    # 覆盖真正的构建结果并中止发布。
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            reconfigure(errors="backslashreplace")
    parser = argparse.ArgumentParser(description="构建 CardWallet PC 端发行包")
    parser.add_argument("--skip-tests", action="store_true",
                        help="跳过源码自检（只在你刚跑过全套 pytest 时用）")
    parser.add_argument("--reuse", action="store_true",
                        help="复用已有构建产物，只做校验/发布/报告")
    args = parser.parse_args(argv)

    started = time.time()
    python = sys.executable
    version_tag = __version__

    if not args.reuse:
        if not args.skip_tests:
            # `data_dir` **必须**传：不传的话自检会写在 `程序目录/CardWalletData/self-test`，
            # 也就是**仓库树里**（`pc_launcher.py` 所在目录）。跑一次打包就在源码树里
            # 留一个预建数据库——3.1.1 的那类脏文件正是这么来的。指到 build/ 下，
            # 它已被 .gitignore 覆盖，产物侧另有 assert_no_runtime_data 把关。
            self_test([python, "-m", "cardwallet_pc"], "源码",
                      data_dir=os.path.abspath(SMOKE_DATA_DIR))
        for stale_dir in (_set_aside(WORK_PATH), _set_aside(DIST_PATH)):
            if stale_dir:
                print(f"旧构建目录已让位：{os.path.basename(stale_dir)}")
        # 不加 --clean：它内部的整目录删除同样会撞上沙箱守卫，
        # 而上面的改名已经把缓存清干净了。
        _run([python, "-m", "PyInstaller", "--noconfirm",
              "--distpath", DIST_PATH, "--workpath", WORK_PATH,
              "--log-level", "WARN", SPEC], cwd=PC_ROOT)

    if not os.path.exists(APP_EXE):
        raise SystemExit(f"找不到打包产物：{APP_EXE}（去掉 --reuse 重试）")

    # 自检与 GUI 冒烟一律写到打包树之外。落在这里而不是 tempfile：路径可预测，
    # 出问题能直接去看，也方便构建失败后人工复现。
    smoke_dir = os.path.abspath(SMOKE_DATA_DIR)
    if smoke_dir.startswith(os.path.abspath(APP_DIR) + os.sep):
        raise SystemExit(f"smoke 数据目录不能位于打包树内：{smoke_dir}")
    os.makedirs(smoke_dir, exist_ok=True)

    # 关键一步：对**冻结后**的可执行文件再自检，证明 PySide6/cryptography/keyring
    # 这些依赖确实被收进了 exe 里，而不是靠开发机的环境在撑。
    self_test([APP_EXE], "冻结产物", data_dir=smoke_dir, expect_svg=True)
    gui_startup_smoke(APP_EXE, smoke_dir)

    # 单文件是产品要求：多一个文件就说明 spec 退化成了 one-folder。
    assert_single_exe(APP_DIR)

    # 发布前的最后一道闸：产物树里不许有任何运行期数据。
    assert_no_runtime_data(APP_DIR)

    exe_bytes = os.path.getsize(APP_EXE)
    print(f"产物：{APP_EXE}（{human(exe_bytes)}，单文件）")
    if exe_bytes > SIZE_BUDGET_BYTES:
        raise SystemExit(
            f"超出体积预算 {human(SIZE_BUDGET_BYTES)}，请先检查有没有漏排除的 Qt 模块")

    # 最后一个独立关口：把 exe 单独复制到空目录跑一次——前面所有检查都在
    # 构建树里做，只有这一步验证的是「用户拿到的那个孤零零的文件」。
    # 顺便验证数据目录确实长在 exe 旁边。
    verify_released_exe(APP_EXE)

    # 通过全部闸门之后才放进 current，避免"验不过却已经覆盖了发布目录"。
    published = os.path.join(SHARED_DIST, ARCHIVE_NAME)
    os.makedirs(SHARED_DIST, exist_ok=True)
    shutil.copy2(APP_EXE, published)
    digest = sha256_of(published)
    # `newline="\n"` 是必须的：不写它，Windows 上的文本模式会把 `\n` 变成 `\r\n`，
    # 而 `sha256sum -c` 会把行尾那个 `\r` 当成文件名的一部分，报
    # `No such file or directory` —— 一份「可用于自动校验」的校验和文件却校验不了。
    # `<hash> *<文件名>`：星号是 `sha256sum -c` 认得的二进制模式标记，
    # 发布清单里两种产物（apk / exe）用同一种格式，别处才好统一校验。
    with open(published + ".sha256", "w", encoding="utf-8", newline="\n") as fh:
        fh.write(f"{digest} *{ARCHIVE_NAME}\n")

    report_path = os.path.join(REPORTS_DIR, f"pc-package-{version_tag}.txt")
    write_report(APP_EXE, report_path, digest, exe_bytes)

    print(f"发布文件：{published}（{human(os.path.getsize(published))}）")
    print(f"SHA-256：{digest}")
    print(f"报告：{report_path}")
    print(f"耗时：{time.time() - started:.1f}s　版本：{version_tag}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
