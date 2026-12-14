"""交付库转换工具（`tools/prepare_import_db.py`）的行为测试。

这个工具**物理删行**，所以要钉死四件事：

1. **授权闸门**：带非零金额的遗留统一账户，没有 `--authorize-account` 就不许删——
   用户对「账户 23 的 18.70 元」的删除授权不扩展成其他银行非零债务的任意清零授权；
2. **最小改动**：除了这几类，别的行一个都不能少（尤其墓碑行、历史账单、还款流水）；
3. **幂等 + 不动源库**：跑两次业务结果一致，源库 SHA-256 前后不变；
4. **schema 升级**：v1 源库迁到 v2 时，`user_version` 与 Room 身份哈希必须
   一起换——只换版本号的话，导入闸门（先校验版本、再校验哈希）会拒收。
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import sys

import pytest

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
SCRIPT = os.path.join(REPO_ROOT, "tools", "prepare_import_db.py")

from cardwallet_pc.data import db as dbmod  # noqa: E402
from cardwallet_pc.data.migrations import IDENTITY_HASHES  # noqa: E402

NOW = 1_700_000_000_000
OUT_NAME = "CardWallet-1.2-20261005-import.db"
REPORT_JSON = "CardWallet-20261005-import-report.json"


def _sha(path: str) -> str:
    with open(path, "rb") as fh:
        return hashlib.sha256(fh.read()).hexdigest()


@pytest.fixture()
def source(tmp_path):
    """一个够小的 v1 源库：一个带钱的遗留壳 + 两条零外币欠款 + 一条墓碑头寸。"""
    path = str(tmp_path / "src.db")
    conn = sqlite3.connect(path)
    dbmod.create_schema(conn)
    for code, name, mode in (("BOC", "中国银行", "PER_CARD"), ("ICBC", "中国工商银行", "PER_CARD")):
        conn.execute(
            "INSERT INTO banks VALUES (?,?,'','','#000000',NULL,NULL,NULL,NULL,?,?,?)",
            (code, name, NOW, NOW, mode),
        )
    for account_id, code, institution, name, account_type in (
        (7, "BOC", "中国银行", "长城BOC-AI信用卡", "CREDIT"),
        (8, "BOC", "中国银行", "长城万事达金卡数字版", "CREDIT"),
        (11, "ICBC", "中国工商银行", "World奋斗卡统一账户", "CREDIT"),
        (23, "BOC", "中国银行", "中国银行个人消费账户", "CREDIT"),
    ):
        conn.execute(
            "INSERT INTO financial_accounts (id,institutionCode,institutionName,name,accountType,"
            "baseCurrency,status,createdAt,updatedAt,deletedAt) "
            "VALUES (?,?,?,?,?,'CNY','ACTIVE',?,?,NULL)",
            (account_id, code, institution, name, account_type, NOW, NOW),
        )
    for card_id, account_id in ((5, 7), (6, 8), (8, 11)):
        conn.execute(
            "INSERT INTO cards (id,institutionCode,institution,cardType,baseCurrency,"
            "annualFeeCycleStartMonth,annualFeeWaiverOperator,lifecycleStatus,sortOrder,createdAt,"
            "updatedAt,accountId,deletedAt) VALUES (?,'BOC','中国银行','CREDIT','CNY',1,'AND',"
            "'ACTIVE',0,?,?,?,NULL)", (card_id, NOW, NOW, account_id),
        )
    positions = [
        ("accountId=", 7, "DEBT", "CNY", 1870, 1, None),
        ("accountId=", 8, "DEBT", "CNY", 28274, 1, None),
        ("accountId=", 11, "DEBT", "CNY", 0, 1, None),
        ("accountId=", 11, "DEBT", "JPY", 0, 1, None),
        ("accountId=", 11, "DEBT", "USD", 0, 1, None),
        ("accountId=", 23, "DEBT", "CNY", 1870, 1, None),
        # 一条墓碑头寸：工具**不该**把它当垃圾顺手删掉（那是 clean 的口径）。
        ("accountId=", 11, "DEPOSIT", "HKD", 500, 1, NOW),
    ]
    for _, account_id, position_type, currency, amount, confirmed, deleted in positions:
        conn.execute(
            "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,confirmed,"
            "label,updatedAt,deletedAt) VALUES (?,?,?,?,?,'',?,?)",
            (account_id, position_type, currency, amount, confirmed, NOW, deleted),
        )
    conn.execute(
        "INSERT INTO credit_card_statements "
        "(id,cardId,accountId,cardNameSnapshot,institutionSnapshot,cardTailSnapshot,billingMonth,"
        "statementDate,currency,amountMinor,notes,status,dueDate,debtAdjustmentStatus,"
        "debtAdjustedAmountMinor,paidAmountMinor,createdAt,updatedAt) "
        "VALUES (1,8,11,'World奋斗','中国工商银行','2807','2026-09',?,'JPY',2860,'','PAID',?"
        ",'APPLIED',2860,2860,?,?)", (NOW, NOW, NOW, NOW),
    )
    conn.execute(
        "INSERT INTO statement_payments (id,statementId,amountMinor,currency,paidAt,adjustedDebt,"
        "adjustedAmountMinor,notes,createdAt) VALUES (1,1,2860,'JPY',?,1,2860,'',?)", (NOW, NOW),
    )
    conn.commit()
    conn.isolation_level = None
    conn.execute("VACUUM")
    conn.close()
    return path


def _run(source: str, out_dir: str, *extra: str):
    cmd = [
        sys.executable, SCRIPT,
        "--source", source,
        "--out-dir", out_dir,
        "--out-name", OUT_NAME,
        "--tag", "20261005",
        *extra,
    ]
    return subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")


def _cnv_debt(path: str) -> int:
    conn = sqlite3.connect(path)
    try:
        return conn.execute(
            "SELECT IFNULL(SUM(p.amountMinor), 0) FROM account_positions p "
            "JOIN financial_accounts a ON a.id = p.accountId "
            "WHERE p.deletedAt IS NULL AND p.positionType = 'DEBT' AND p.currency = 'CNY'"
        ).fetchone()[0]
    finally:
        conn.close()


def test_authorized_legacy_account_is_deleted_and_archived(source, tmp_path):
    out_dir = str(tmp_path / "out")
    before = _cnv_debt(source)
    src_hash = _sha(source)
    proc = _run(source, out_dir, "--authorize-account", "23")
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = os.path.join(out_dir, OUT_NAME)

    assert _cnv_debt(out) == before - 1870, "只该少掉被授权的 1870"
    conn = sqlite3.connect(out)
    try:
        assert conn.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 23").fetchone()[0] == 0
        assert conn.execute(
            "SELECT COUNT(*) FROM account_positions WHERE accountId = 23").fetchone()[0] == 0
        # 零外币欠款也清掉了，但墓碑行与历史账单/流水一条不少。
        assert conn.execute(
            "SELECT COUNT(*) FROM account_positions "
            "WHERE deletedAt IS NULL AND positionType = 'DEBT' AND amountMinor = 0 "
            "AND currency <> 'CNY'").fetchone()[0] == 0
        assert conn.execute(
            "SELECT COUNT(*) FROM account_positions WHERE deletedAt IS NOT NULL"
        ).fetchone()[0] == 1, "墓碑行不是这次该动的对象"
        assert conn.execute(
            "SELECT COUNT(*) FROM credit_card_statements").fetchone()[0] == 1
        assert conn.execute(
            "SELECT COUNT(*) FROM statement_payments").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM cards").fetchone()[0] == 3
        assert conn.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
        assert conn.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
    finally:
        conn.close()

    assert _sha(source) == src_hash, "源库一个字节都不许动"
    # 归档必须留证据：原始账户行 + 它那条头寸。
    archive = os.path.join(out_dir, "archive", "import-20261005-removed.json")
    data = json.loads(open(archive, encoding="utf-8").read())
    archived = data["legacyUnifiedAccounts"]
    assert [a["account"][0]["id"] for a in archived] == [23]
    assert archived[0]["positions"][0]["amountMinor"] == 1870
    assert archived[0]["authorized"] is True


def test_money_bearing_legacy_account_survives_without_authorization(source, tmp_path):
    """没有显式授权就不许删带钱的壳——这是「别的银行非零债务」的保护线。"""
    out_dir = str(tmp_path / "out")
    before = _cnv_debt(source)
    proc = _run(source, out_dir)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = os.path.join(out_dir, OUT_NAME)
    assert _cnv_debt(out) == before, "未授权时一分钱都不能少"
    conn = sqlite3.connect(out)
    try:
        assert conn.execute(
            "SELECT amountMinor FROM account_positions WHERE accountId = 23"
        ).fetchone()[0] == 1870, "账户 23 保留原样，等用户决定"
    finally:
        conn.close()

    report = json.loads(
        open(os.path.join(out_dir, REPORT_JSON), encoding="utf-8").read()
    )
    assert report["keptLegacyAccountsWithMoney"] == [23], "报告里必须明确列为待核对"


def test_authorizing_a_non_legacy_account_is_refused(source, tmp_path):
    """打错 id 要停下，而不是把别的账户删掉。"""
    proc = _run(source, str(tmp_path / "out"), "--authorize-account", "11")
    assert proc.returncode == 2
    assert "拒绝删除" in proc.stdout


def test_rerun_is_idempotent(source, tmp_path):
    out_dir = str(tmp_path / "out")
    first = _run(source, out_dir, "--authorize-account", "23")
    assert first.returncode == 0, first.stdout + first.stderr
    out = os.path.join(out_dir, OUT_NAME)
    totals_first = _cnv_debt(out)

    # 反复转换：对**源库**再来一次（产物会被覆盖），业务结果必须一模一样。
    second = _run(source, out_dir, "--authorize-account", "23")
    assert second.returncode == 0, second.stdout + second.stderr
    assert _cnv_debt(out) == totals_first
    report = json.loads(
        open(os.path.join(out_dir, REPORT_JSON), encoding="utf-8").read()
    )
    assert [label for label, ok in
            ((c["label"], c["ok"]) for c in report["checks"]) if not ok] == []

    # 对**已经处理过的产物**再跑一次：库里已经没有账户 23 了，过期授权必须被
    # 停下来并说清原因，而不是静默通过（静默通过会让「产物到底处理过没有」变得不可知）。
    # 注意这仍然是幂等：拒绝不改动任何文件，业务结果与第一次完全一致。
    # 源库另存一份：产物与源库不能同路径（同路径会被原始备份覆盖，工具直接拒绝）。
    processed_copy = os.path.join(out_dir, "processed-copy.db")
    shutil.copy2(out, processed_copy)
    third = _run(processed_copy, out_dir, "--authorize-account", "23")
    assert third.returncode == 2
    assert "拒绝删除" in third.stdout
    assert _cnv_debt(out) == totals_first, "被拒绝的那次不许改动任何东西"


def test_source_and_output_same_file_is_refused(source, tmp_path):
    """源库与产物同路径会把原始备份覆盖掉，必须拒绝并说清原因。"""
    out_dir = str(tmp_path / "out")
    os.makedirs(out_dir, exist_ok=True)
    same = os.path.join(out_dir, OUT_NAME)
    shutil.copy2(source, same)
    before = _sha(same)
    proc = _run(same, out_dir, "--authorize-account", "23")
    assert proc.returncode == 2
    assert "同一个文件" in proc.stdout
    assert _sha(same) == before, "被拒绝时一个字节都不许动"


def test_wrong_version_source_is_refused(tmp_path):
    path = str(tmp_path / "v30.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE cards (id INTEGER)")
    conn.execute("PRAGMA user_version = 30")
    conn.commit()
    conn.close()
    proc = _run(path, str(tmp_path / "out"))
    assert proc.returncode == 2
    assert "user_version" in proc.stdout


# --------------------------------------------------------------------------
# 1.3 新增的四步：schema 升级 v1 → v2（用户 2026-10-14 的真实交付路径）
# --------------------------------------------------------------------------

def _build_v1_source(path: str) -> None:
    """按 `schema_v1.sql` 造一个 v1 源库：带 fx 缓存表与 v1 身份哈希。

    形状对齐用户手上那份 1.2 备份：`user_version = 1`、汇率缓存表还在、
    `room_master_table` 里是 v1 的哈希。
    """
    conn = sqlite3.connect(path, isolation_level=None)
    try:
        for stmt in dbmod.schema_statements(1):
            conn.execute(stmt)
        conn.execute("PRAGMA user_version = 1")
        dbmod.apply_room_identity_hash(conn, 1)
        # 几行业务行：证明迁移只动该动的，账目一条不少。
        conn.execute(
            "INSERT INTO banks VALUES ('BOC','中国银行','','','#a30000',NULL,NULL,"
            "NULL,NULL,?,?,'PER_CARD')", (NOW, NOW))
        conn.execute(
            "INSERT INTO financial_accounts (id,institutionCode,institutionName,name,"
            "accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
            "VALUES (7,'BOC','中国银行','长城BOC-AI信用卡','CREDIT','CNY','ACTIVE',?,?,NULL)",
            (NOW, NOW))
        conn.execute(
            "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,"
            "confirmed,label,updatedAt,deletedAt) VALUES (7,'DEBT','CNY',1870,1,'',?,NULL)",
            (NOW,))
    finally:
        conn.close()


def test_v1_source_is_migrated_with_new_identity_hash(tmp_path):
    """真实交付路径：v1 备份 → v2 可导入库，版本与身份哈希必须一起换。"""
    source = str(tmp_path / "v1-src.db")
    _build_v1_source(source)
    src_hash = _sha(source)

    out_dir = str(tmp_path / "out")
    proc = _run(source, out_dir)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = os.path.join(out_dir, OUT_NAME)

    conn = sqlite3.connect(out)
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
        # 只换版本号不换哈希的库「结构对、就是导不进去」——导入闸门两个都校验。
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[dbmod.TARGET_VERSION]
        names = {r[0] for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table'")}
        assert "fx_rates" not in names, "汇率缓存表必须真的删掉"
        assert "fx_pair_states" not in names
        # 迁移不碰业务行。
        assert conn.execute("SELECT COUNT(*) FROM banks").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM financial_accounts").fetchone()[0] == 1
        assert conn.execute("SELECT amountMinor FROM account_positions").fetchone()[0] == 1870
        assert conn.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
    finally:
        conn.close()

    assert _sha(source) == src_hash, "源库一个字节都不许动"
    report = json.loads(
        open(os.path.join(out_dir, REPORT_JSON), encoding="utf-8").read()
    )
    assert [c for c in report["checks"] if not c["ok"]] == []
    assert report["userVersion"] == dbmod.TARGET_VERSION
    assert report["identityHash"] == IDENTITY_HASHES[dbmod.TARGET_VERSION]
    archive = json.loads(open(
        os.path.join(out_dir, "archive", "import-20261005-removed.json"),
        encoding="utf-8").read())
    assert archive["schemaMigration"]["from"] == 1
    assert archive["schemaMigration"]["to"] == dbmod.TARGET_VERSION


# --------------------------------------------------------------------------
# 借记卡账户改名 / 账单归属归位（用户 2026-10-14 的第 3、4 条）
# --------------------------------------------------------------------------

@pytest.fixture()
def rename_source(tmp_path):
    """一个够小的源库：招行 UNIFIED（两卡共账户 6）+ 两个借记卡账户。

    账户 12 是「中国银行存款账户」（等着改成卡片名）；账户 18 叫「工资卡」——
    用户自己改过名的，规则不许碰。
    """
    path = str(tmp_path / "src-rename.db")
    conn = sqlite3.connect(path)
    dbmod.create_schema(conn)
    conn.execute(
        "INSERT INTO banks VALUES ('CMB','招商银行','','','#c1121f',NULL,NULL,"
        "NULL,NULL,?,?,'UNIFIED')", (NOW, NOW))
    conn.execute(
        "INSERT INTO banks VALUES ('BOC','中国银行','','','#a30000',NULL,NULL,"
        "NULL,NULL,?,?,'PER_CARD')", (NOW, NOW))
    for account_id, code, institution, name, account_type in (
        (6, "CMB", "招商银行", "招商银行个人消费账户", "CREDIT"),
        (12, "BOC", "中国银行", "中国银行存款账户", "DEPOSIT"),
        (18, "BOC", "中国银行", "工资卡", "DEPOSIT"),
    ):
        conn.execute(
            "INSERT INTO financial_accounts (id,institutionCode,institutionName,name,"
            "accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
            "VALUES (?,?,?,?,?,'CNY','ACTIVE',?,?,NULL)",
            (account_id, code, institution, name, account_type, NOW, NOW))
    for card_id, account_id, institution, card_type in (
        (12, 6, "招商银行", "CREDIT"),
        (13, 6, "招商银行", "CREDIT"),
        (1, 12, "中国银行", "DEBIT"),
        (15, 18, "中国银行", "DEBIT"),
    ):
        conn.execute(
            "INSERT INTO cards (id,institutionCode,institution,cardType,baseCurrency,"
            "annualFeeCycleStartMonth,annualFeeWaiverOperator,lifecycleStatus,sortOrder,"
            "createdAt,updatedAt,accountId,deletedAt) VALUES (?,?,?,?,'CNY',1,'AND',"
            "'ACTIVE',0,?,?,?,NULL)",
            (card_id, "CMB" if institution == "招商银行" else "BOC", institution,
             card_type, NOW, NOW, account_id))
    for face_id, card_id, card_name in (
        (12, 12, "招商银行运通工程师卡"),
        (13, 13, "VISA全币种国际信用卡"),
        (1, 1, "哈尔滨第九届亚冬会联名卡"),
        (15, 15, "哔哩哔哩2233联名借记IC卡（万事达版）"),
    ):
        conn.execute(
            "INSERT INTO card_faces (id,cardId,cardNumber,cardName,cardOrganization,"
            "cardLevel,cardFaceType,isSupplementary,sortOrder,createdAt,updatedAt,"
            "deletedAt) VALUES (?,?,'',?,?,NULL,'SOLID',0,0,?,?,NULL)",
            (face_id, card_id, card_name, "UNIONPAY", NOW, NOW))
    # 账单 100 出账卡是 12（现在在统一账户 6），却挂在账户 12 名下——该归位。
    # 账单 101 出账卡是 1（按卡管理的账户 12），本来就对——不许动。
    for stmt_id, card_id, account_id, card_name in (
        (100, 12, 12, "招商银行运通工程师卡"),
        (101, 1, 12, "哈尔滨第九届亚冬会联名卡"),
    ):
        conn.execute(
            "INSERT INTO credit_card_statements "
            "(id,cardId,accountId,cardNameSnapshot,institutionSnapshot,cardTailSnapshot,"
            "billingMonth,statementDate,currency,amountMinor,notes,status,dueDate,"
            "debtAdjustmentStatus,debtAdjustedAmountMinor,paidAmountMinor,createdAt,"
            "updatedAt) VALUES (?,?,?,?,'招商银行','2807','2026-09',?,'CNY',1000,'',"
            "'PAID',?,'APPLIED',1000,1000,?,?)",
            (stmt_id, card_id, account_id, card_name, NOW, NOW, NOW, NOW))
    conn.commit()
    conn.close()
    return path


def test_deposit_accounts_renamed_and_statements_repointed(rename_source, tmp_path):
    """借记卡账户改成卡片名（只认旧命名）；账单只往统一账户归位。"""
    out_dir = str(tmp_path / "out")
    proc = _run(rename_source, out_dir)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = os.path.join(out_dir, OUT_NAME)

    conn = sqlite3.connect(out)
    try:
        names = dict(conn.execute("SELECT id, name FROM financial_accounts").fetchall())
        assert names[12] == "哈尔滨第九届亚冬会联名卡", "借记卡账户名与卡片名一致"
        assert names[18] == "工资卡", "用户自己改过名的账户不许碰"
        owners = dict(conn.execute(
            "SELECT id, accountId FROM credit_card_statements").fetchall())
        assert owners[100] == 6, "卡在统一账户里，账单跟着归位"
        assert owners[101] == 12, "按卡管理的账户之间不搬，历史归属不改写"
    finally:
        conn.close()

    archive = json.loads(open(
        os.path.join(out_dir, "archive", "import-20261005-removed.json"),
        encoding="utf-8").read())
    renames = archive["depositAccountRenames"]
    assert [(r["accountId"], r["newName"]) for r in renames] == [
        (12, "哈尔滨第九届亚冬会联名卡")]
    repoints = archive["statementAccountRepoints"]
    assert [(r["id"], r["cardAccountId"]) for r in repoints] == [(100, 6)]


def test_renames_are_idempotent_on_processed_db(rename_source, tmp_path):
    """处理过的库再当源库：没有可改名的行，清单为空、不许报错。"""
    out_dir = str(tmp_path / "out")
    first = _run(rename_source, out_dir)
    assert first.returncode == 0, first.stdout + first.stderr
    out = os.path.join(out_dir, OUT_NAME)

    processed_copy = os.path.join(out_dir, "processed-copy.db")
    shutil.copy2(out, processed_copy)
    second = _run(processed_copy, out_dir)
    assert second.returncode == 0, second.stdout + second.stderr
    report = json.loads(
        open(os.path.join(out_dir, REPORT_JSON), encoding="utf-8").read()
    )
    assert report["checks"] and all(c["ok"] for c in report["checks"])
    conn = sqlite3.connect(out)
    try:
        assert conn.execute(
            "SELECT name FROM financial_accounts WHERE id = 12").fetchone()[0] == (
            "哈尔滨第九届亚冬会联名卡")
        assert conn.execute(
            "SELECT accountId FROM credit_card_statements WHERE id = 100"
        ).fetchone()[0] == 6
    finally:
        conn.close()
