"""跨端互操作夹具：准备与校验 Android ↔ PC 的加密备份交换样本。

为什么需要这个工具
------------------
「两端格式一致」不能靠两边各自读同一份文档来证明。要真证明，只有一个办法：
**A 端真的产出一个文件，交给 B 端去读**。这里就负责造这份文件、并把两个方向
串起来。

两端各自的产物

* 明文夹具（由本工具生成，内容确定）
  `pc/tests/fixtures/interop-plain.db`
  → 同时复制到 `android/app/src/test/resources/interop-plain.db`

* PC → Android 方向（由本工具生成）
  `android/app/src/test/resources/pc-generated.cwbackup`
  → Android 侧 JVM 测试 `BackupCryptoInteropTest.decryptsBackupProducedByPcSide`

* Android → PC 方向（由 Android 侧测试产出，落 Android 的 build 目录，不进源码树）
  `android/app/build/interop/android-generated.cwbackup`
  → 本工具的 `verify` 子命令 + PC 侧 `tests/test_interop.py`

用法
----
    python tools/interop_fixture.py prepare    # 造明文夹具 + PC 侧密文，然后去跑 Android 测试
    python tools/interop_fixture.py verify     # 校验 Android 侧产出的文件（PC 是否读得懂）
    python tools/interop_fixture.py status     # 看哪些样本已就位

完整回归流程：

    python tools/interop_fixture.py prepare
    cd ../android && gradle :app:testDebugUnitTest --tests "*BackupCryptoInterop*"
    cd ../pc && python tools/interop_fixture.py verify
    python -m pytest tests/test_interop.py -q
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
ANDROID_ROOT = os.path.join(REPO_ROOT, "android")

FIXTURE_DIR = os.path.join(PC_ROOT, "tests", "fixtures")
PLAIN_DB = os.path.join(FIXTURE_DIR, "interop-plain.db")
ANDROID_RES_DIR = os.path.join(ANDROID_ROOT, "app", "src", "test", "resources")
ANDROID_RES_PLAIN = os.path.join(ANDROID_RES_DIR, "interop-plain.db")
ANDROID_RES_PC_BACKUP = os.path.join(ANDROID_RES_DIR, "pc-generated.cwbackup")
ANDROID_BUILD_INTEROP = os.path.join(ANDROID_ROOT, "app", "build", "interop")
ANDROID_GENERATED = os.path.join(ANDROID_BUILD_INTEROP, "android-generated.cwbackup")
ANDROID_GENERATED_CUSTOM = os.path.join(
    ANDROID_BUILD_INTEROP, "android-generated-custom-kdf.cwbackup")

PASSWORD = "interop-test-password"
# 明文数据库里塞进这个字符串，用来断言密文里不会泄漏明文片段
MARKER = "interop-marker"

#: 夹具建库所用的版本。CardWallet 只有 v1：不再有迁移链可跑，
#: 夹具就是「一个结构正确、有代表性的 v1 库」，两端各自按自己的方式读它。
#: （早期为了顺带验证迁移，这里刻意建在 v20 上；那条链连同旧的 `N.json` 都已归档，
#:   现在直接建在当前结构的第一版上。）
BASE_VERSION = 1
SCHEMA_DIR = os.path.join(
    ANDROID_ROOT, "app", "schemas", "xyz.mlxkj.cradwallet.data.database.AppDatabase")

sys.path.insert(0, PC_ROOT)


def _schema_statements(version: int) -> list[str]:
    """第 N 版结构的建表 + 建索引语句，直接取自 Room 导出的 `N.json`。"""
    import json

    path = os.path.join(SCHEMA_DIR, f"{version}.json")
    with open(path, encoding="utf-8") as fh:
        room = json.load(fh)["database"]
    out: list[str] = []
    for entity in room["entities"]:
        table = entity["tableName"]
        out.append(entity["createSql"].replace("${TABLE_NAME}", table))
        for idx in entity.get("indices") or []:
            out.append(idx["createSql"].replace("${TABLE_NAME}", table))
    return out


def build_plain_database(path: str) -> None:
    """造一个有代表性的 CardWallet v1 库。

    内容固定（不用 now()、不随机），这样「逐字节比对」才是有意义的断言。
    塞进中文、简繁字形、跨币种金额、冲正行，覆盖各条转换路径。

    按 `1.json` 建表而不是直接用 `open_database`：这样夹具的形状来自
    **Room 导出的实体定义**（Android 的真相源），两端一旦结构分叉，
    `prepare` 这一步就会红，而不是等到解密完才发现读不出东西。
    """
    import sqlite3

    if os.path.exists(path):
        os.remove(path)
    os.makedirs(os.path.dirname(path), exist_ok=True)

    conn = sqlite3.connect(path, isolation_level=None)
    try:
        for stmt in _schema_statements(BASE_VERSION):
            conn.execute(stmt)
        conn.execute(f"PRAGMA user_version = {BASE_VERSION}")
        _fill_plain_database(conn)
    finally:
        conn.close()

    # 用正常打开流程复核一遍：能打开、能读、版本对
    from cardwallet_pc.data import db as dbmod
    conn2, info2 = dbmod.open_database(path, backup_dir=os.path.join(FIXTURE_DIR, "backups"))
    try:
        assert conn2.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
        assert conn2.execute("SELECT COUNT(*) FROM cards").fetchone()[0] == 2
    finally:
        conn2.close()
    # 夹具是 v1，打开时必须恰好跑一步 v1→v2（删汇率缓存表）。
    # 一步都没有说明迁移链没接上；多出步骤说明链上多了不该有的东西。
    assert info2["from"] == BASE_VERSION, (
        f"夹具应当是 v{BASE_VERSION}，实际 from={info2['from']}")
    assert info2["to"] == dbmod.TARGET_VERSION, (
        f"打开后应当是 v{dbmod.TARGET_VERSION}，实际 to={info2['to']}")
    assert len(info2["migrated"]) == 1, (
        f"v{BASE_VERSION}→v{dbmod.TARGET_VERSION} 只该有一步，实际：{info2['migrated']}")


def _fill_plain_database(conn) -> None:
    """往 v1 结构的库里塞固定内容。列必须是 **v1 就有**的那些。"""
    bank = ("INSERT INTO banks (code, displayName, horizontalLogoSvg, smallLogoSvg,"
            " brandColor, createdAt, updatedAt) VALUES (?,?,?,?,?,?,?)")
    conn.execute(bank, ("BOC", "中国银行", "", "", "#a30000", 0, 0))
    conn.execute(bank, ("CMB", "招商银行", "", "", "#c1121f", 0, 0))

    # 卡片**不持有金额**，只持有归属账户与年费之类的合同条款。
    # 账单日 / 还款日在**账户**上，卡上没有那两列（读的时候从账户投影）。
    account = ("INSERT INTO financial_accounts (institutionCode, institutionName,"
               " name, accountType, baseCurrency, billingDay, repaymentDay, status,"
               " createdAt, updatedAt) VALUES (?,?,?,?,?,?,?,?,?,?)")
    credit_account_id = conn.execute(
        account, ("BOC", "中国银行", "中银长城国际卡账户", "CREDIT", "CNY", 5, 25,
                  "ACTIVE", 0, 0)).lastrowid
    debit_account_id = conn.execute(
        account, ("CMB", "招商银行", "招行一卡通账户", "DEBIT", "CNY", None, None,
                  "ACTIVE", 0, 0)).lastrowid

    card = ("INSERT INTO cards (institutionCode, institution, cardType, baseCurrency,"
            " lifecycleStatus, sortOrder, notes, createdAt, updatedAt, accountId)"
            " VALUES (?,?,?,?,?,?,?,?,?,?)")
    credit_card_id = conn.execute(
        card, ("BOC", "中国银行", "CREDIT", "CNY", "ACTIVE", 1, MARKER, 0, 0,
               credit_account_id)).lastrowid
    debit_card_id = conn.execute(
        card, ("CMB", "招商银行", "DEBIT", "CNY", "ACTIVE", 2, None, 0, 0,
               debit_account_id)).lastrowid

    # 卡号 / 卡种名 / 卡组织在**卡面**上（v1 与 1 代一致）。
    face = ("INSERT INTO card_faces (cardId, cardNumber, cardName, cardOrganization,"
            " cardLevel, cardFaceType, isSupplementary, sortOrder, createdAt,"
            " updatedAt) VALUES (?,?,?,?,?,?,?,?,?,?)")
    conn.execute(face, (credit_card_id, "6259080000001234", "中银长城国际卡",
                        "UNIONPAY", "PLATINUM", "SOLID", 0, 1, 0, 0))
    conn.execute(face, (debit_card_id, "6225880000005678", "招行一卡通",
                        "UNIONPAY", None, "SOLID", 0, 1, 0, 0))

    # 金额只在 account_positions：注意第二行 amountMinor 为 NULL + confirmed=0，
    # 表达「未知」，绝不是 0。
    position = ("INSERT INTO account_positions (accountId, positionType, currency,"
                " amountMinor, confirmed, label, updatedAt)"
                " VALUES (?,?,?,?,?,?,?)")
    conn.execute(position, (debit_account_id, "DEPOSIT", "CNY", 12_345_678, 1,
                            "人民币活期", 0))
    conn.execute(position, (credit_account_id, "DEBT", "USD", None, 0, "美元欠款", 0))

    # 账单挂在**账户**上（accountId 非空）；金额是最小单位（520.00 USD = 52000）。
    stmt = ("INSERT INTO credit_card_statements (cardId, accountId,"
            " cardNameSnapshot, institutionSnapshot, cardTailSnapshot, billingMonth,"
            " statementDate, currency, amountMinor, notes, status, dueDate, paidAt,"
            " debtAdjustmentStatus, debtAdjustedAmountMinor, paidAmountMinor,"
            " minimumPaymentMinor, createdAt, updatedAt)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
    statement_id = conn.execute(
        stmt, (credit_card_id, credit_account_id, "中银长城国际卡", "BOC", "1234",
               "2026-09", 1789000000000, "USD", 52_000, "", "UNPAID",
               1791000000000, None, "NONE", 0, 0, None, 0, 0)).lastrowid

    # 购汇 + 冲正：覆盖 TEXT 列与负金额两条路径
    purchase = ("INSERT INTO fx_purchase_records (statementId, bankCode,"
                " foreignCurrency, foreignAmount, cnyPaid, executedRate, feeCny,"
                " discountCny, purchasedAt, notes, usedForRepayment, reversalOfId,"
                " createdAt) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")
    first = conn.execute(purchase, (statement_id, "BOC", "USD", "300.00", "2130.00",
                                    "7.10", "0", "0", 1789100000000, "", 0, None,
                                    0)).lastrowid
    conn.execute(purchase, (statement_id, "BOC", "USD", "-100.00", "-710.00", "7.10",
                            "0", "0", 1789200000000, "", 0, first, 0))

    # 报价：三口径各一条，确保枚举字符串跨端一致。
    # 注意唯一索引只覆盖 (bankCode, baseCurrency, foreignCurrency, quotedAt)，
    # **不含 quoteType**——所以同一时刻只能存一条同币种报价，必须把时间错开。
    quote = ("INSERT INTO bank_fx_quotes (bankCode, baseCurrency, foreignCurrency,"
             " rawRate, quoteUnit, normalizedRate, quoteType, source, quotedAt,"
             " fetchedAt, manual) VALUES (?,?,?,?,?,?,?,?,?,?,?)")
    for offset, (rate, kind, source) in enumerate(
            (("7.1234", "BANK_SPOT_SELL", "BOCHINA_OFFICIAL"),
             ("7.1100", "VALUATION_MID", "GENERIC_API"),
             ("7.0800", "ACTUAL_EXECUTED", "MANUAL"))):
        stamp = 1789300000000 + offset * 1000
        conn.execute(quote, ("BOC", "CNY", "USD", str(float(rate) * 100), 100, rate,
                             kind, source, stamp, stamp, 0))

    # 投资：简繁混写的名称，验证简繁归一化跨端一致。
    # `costMinor` 是**投入成本**（合同条款），当前估值是 INVESTMENT_VALUE 头寸——
    # 净资产只按头寸算一次，两者绝不会相加。
    conn.execute(
        "INSERT INTO investments (bankCode, bankName, costMinor, currency, notes,"
        " maturityDate, settled, createdAt, updatedAt, accountId)"
        " VALUES (?,?,?,?,?,?,?,?,?,?)",
        ("CMB", "招商银行", 10_000_000, "CNY", "興銀理財穩利…56號B",
         1795000000000, 0, 0, 0, debit_account_id))

    conn.execute("PRAGMA user_version = {}".format(BASE_VERSION))
    conn.commit()


def cmd_prepare(_args) -> int:
    build_plain_database(PLAIN_DB)
    print(f"明文夹具：{PLAIN_DB}　{os.path.getsize(PLAIN_DB)} 字节")

    os.makedirs(ANDROID_RES_DIR, exist_ok=True)
    shutil.copy2(PLAIN_DB, ANDROID_RES_PLAIN)
    print(f"→ 已复制到 Android 测试资源：{ANDROID_RES_PLAIN}")

    from cardwallet_pc.sync import crypto

    crypto.encrypt_file(PLAIN_DB, ANDROID_RES_PC_BACKUP, PASSWORD)
    print(f"PC → Android 样本：{ANDROID_RES_PC_BACKUP}"
          f"　{os.path.getsize(ANDROID_RES_PC_BACKUP)} 字节")
    print()
    print("下一步：")
    print("  cd ../android && gradle :app:testDebugUnitTest "
          "--tests \"*BackupCryptoInteropTest*\"")
    print("  cd ../pc && python tools/interop_fixture.py verify")
    return 0


def _compare(blob_path: str, label: str) -> bool:
    """解密 dir 方向样本并和明文逐字节比对。"""
    from cardwallet_pc.sync import crypto

    print(f"---- {label}：{os.path.basename(blob_path)} ----")
    blob = open(blob_path, "rb").read()
    header = crypto.read_header(blob)
    print(f"  magic={header['magic']}　迭代次数={header['iterations']}"
          f"　salt={header['salt_hex'][:8]}…　iv={header['iv_hex'][:8]}…"
          f"　密文={header['ciphertext_bytes']} 字节")
    plaintext = crypto.decrypt_bytes(blob, PASSWORD)
    expected = open(PLAIN_DB, "rb").read()
    if plaintext != expected:
        print(f"  ✗ 解密结果与明文夹具不一致"
              f"（得到 {len(plaintext)} 字节，期望 {len(expected)} 字节）")
        return False
    print(f"  ✓ 解密后与明文逐字节一致（{len(plaintext)} 字节）")
    return True


def _verify_opens_as_database(plaintext_path: str) -> bool:
    """再确认解出来的东西真的是个能打开的库，而不只是一坨相等的字节。

    夹具是 v1，打开时会跑一步 v1→v2（删汇率缓存表）——这条路径也顺便验到。
    """
    import tempfile

    from cardwallet_pc.data import db as dbmod
    from cardwallet_pc.data.repositories import Repository

    tmp_dir = tempfile.mkdtemp(prefix="interop-verify-")
    target = os.path.join(tmp_dir, dbmod.APP_DATABASE_NAME)
    shutil.copy2(plaintext_path, target)
    conn, info = dbmod.open_database(target, backup_dir=os.path.join(tmp_dir, "backups"))
    try:
        repo = Repository(conn)
        cards = repo.cards()
        statements = repo.statements()
        purchases = repo.fx_purchases()
        print(f"  动作={info['action']}　user_version={info['to']}"
              f"　卡片={len(cards)}　账单={len(statements)}　购汇={len(purchases)}")
        ok = (info["to"] == dbmod.TARGET_VERSION and len(cards) == 2 and len(purchases) == 2)
        print("  ✓ 解密结果可以作为数据库正常打开" if ok else "  ✗ 打开后数据不符")
        return ok
    finally:
        conn.close()


def cmd_verify(_args) -> int:
    ok = True
    candidates = [ANDROID_GENERATED, ANDROID_GENERATED_CUSTOM]
    found = [p for p in candidates if os.path.exists(p)]
    if not found:
        print("还没有 Android 侧产出的样本。先跑：")
        print("  cd ../android && gradle :app:testDebugUnitTest "
              "--tests \"*BackupCryptoInteropTest*\"")
        print(f"（样本会落在 {ANDROID_BUILD_INTEROP}）")
        return 2

    if not os.path.exists(PLAIN_DB):
        print(f"缺少明文夹具 {PLAIN_DB}，先跑 prepare")
        return 2

    import tempfile

    for path in found:
        label = "非默认 KDF 参数" if "custom-kdf" in path else "默认参数"
        if not _compare(path, label):
            ok = False
            continue
        if "custom-kdf" in path:
            from cardwallet_pc.sync import crypto
            iterations = crypto.read_header(open(path, "rb").read())["iterations"]
            if iterations != 150_000:
                print(f"  ✗ 迭代次数应为 150000，实际 {iterations}")
                ok = False
            else:
                print("  ✓ 按文件头记录的迭代次数成功解密（不是硬编码 210000）")
        else:
            tmp = tempfile.mkdtemp(prefix="interop-plain-")
            out = os.path.join(tmp, "plain.db")
            from cardwallet_pc.sync import crypto
            crypto.decrypt_file(path, out, PASSWORD)
            if not _verify_opens_as_database(out):
                ok = False

    print()
    print("跨端互操作校验：" + ("全部通过" if ok else "存在失败项"))
    return 0 if ok else 1


def cmd_status(_args) -> int:
    from cardwallet_pc.sync import crypto

    rows = [
        ("明文夹具", PLAIN_DB),
        ("Android 测试资源（明文）", ANDROID_RES_PLAIN),
        ("PC → Android 样本", ANDROID_RES_PC_BACKUP),
        ("Android → PC 样本（默认参数）", ANDROID_GENERATED),
        ("Android → PC 样本（自定义 KDF）", ANDROID_GENERATED_CUSTOM),
    ]
    for label, path in rows:
        if not os.path.exists(path):
            print(f"{label:<34} 缺失　{path}")
            continue
        note = f"{os.path.getsize(path)} 字节"
        if path.endswith(".cwbackup"):
            try:
                header = crypto.read_header(open(path, "rb").read())
                note += f"　迭代={header['iterations']}"
            except Exception as exc:  # noqa: BLE001
                note += f"　（头部异常：{exc}）"
        print(f"{label:<34} 就绪　{note}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="跨端加密备份互操作夹具")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("prepare", help="生成明文夹具与 PC→Android 样本")
    sub.add_parser("verify", help="校验 Android 产出的样本 PC 是否能读")
    sub.add_parser("status", help="查看各样本是否就位")
    args = parser.parse_args(argv)
    return {"prepare": cmd_prepare, "verify": cmd_verify, "status": cmd_status}[
        args.command](args)


if __name__ == "__main__":
    raise SystemExit(main())
