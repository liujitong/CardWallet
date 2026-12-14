"""数据库清理工具的行为测试。

工具会**物理删行**，所以每一条规则都必须有对应的守卫：删了墓碑不许误伤有效数据，
孤儿必须跟着父行一起走，空壳账户要删但「余额为 0 的活账户」必须留下，
以及最要紧的一条——**源库一个字节都不许动**。
"""
from __future__ import annotations

import hashlib
import json
import os
import sqlite3

import pytest

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data import dbtool

NOW = 1_700_000_000_000


def _sha(path: str) -> str:
    with open(path, "rb") as fh:
        return hashlib.sha256(fh.read()).hexdigest()


@pytest.fixture()
def source(tmp_path):
    """一张「用过一段时间」的库：有墓碑、有孤儿、有空壳、有一笔归属漂了的账单。"""
    path = str(tmp_path / "card_wallet2.db")
    conn = sqlite3.connect(path)
    dbmod.create_schema(conn)
    conn.execute(
        "INSERT INTO banks VALUES ('CMB','招商银行','','','#000000',NULL,NULL,NULL,NULL,?,?,'UNIFIED')", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO financial_accounts "
        "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (1,'CMB','招商银行','招商银行个人消费账户','CREDIT','CNY','ACTIVE',?,?,NULL)", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO financial_accounts "
        "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (2,'CMB','招商银行','招商银行个人消费账户（空壳）','CREDIT','CNY','ACTIVE',?,?,NULL)", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO financial_accounts "
        "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (3,'CMB','招商银行','已注销的统一账户','CREDIT','CNY','ACTIVE',?,?,?)", (NOW, NOW, NOW)
    )
    # 金额为 0 的空壳：只剩一条 0 元负债撑着
    conn.execute(
        "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,confirmed,label,updatedAt) "
        "VALUES (2,'DEBT','CNY',0,1,'',?)", (NOW,)
    )
    conn.execute(
        "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,confirmed,label,updatedAt) "
        "VALUES (3,'DEBT','CNY',0,1,'',?)", (NOW,)
    )
    conn.execute(
        "INSERT INTO cards "
        "(id,institutionCode,institution,cardType,baseCurrency,annualFeeCycleStartMonth,"
        "annualFeeWaiverOperator,lifecycleStatus,sortOrder,createdAt,updatedAt,accountId,deletedAt) "
        "VALUES (10,'CMB','招商银行','CREDIT','CNY',1,'AND','ACTIVE',0,?,?,1,NULL)", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO cards "
        "(id,institutionCode,institution,cardType,baseCurrency,annualFeeCycleStartMonth,"
        "annualFeeWaiverOperator,lifecycleStatus,sortOrder,createdAt,updatedAt,accountId,deletedAt) "
        "VALUES (11,'CMB','招商银行','CREDIT','CNY',1,'AND','ACTIVE',0,?,?,1,?)", (NOW, NOW, NOW)
    )
    conn.execute(
        "INSERT INTO card_faces "
        "(id,cardId,cardNumber,cardName,cardOrganization,cardFaceType,isSupplementary,sortOrder,createdAt,updatedAt) "
        "VALUES (100,10,'6225','主卡','UNIONPAY','MAIN',0,0,?,?)", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO card_faces "
        "(id,cardId,cardNumber,cardName,cardOrganization,cardFaceType,isSupplementary,sortOrder,createdAt,updatedAt,deletedAt) "
        "VALUES (101,11,'6226','副卡','UNIONPAY','MAIN',0,0,?,?,?)", (NOW, NOW, NOW)
    )
    conn.execute(
        "INSERT INTO credit_card_statements "
        "(id,cardId,accountId,cardNameSnapshot,institutionSnapshot,cardTailSnapshot,billingMonth,"
        "statementDate,currency,amountMinor,notes,status,dueDate,debtAdjustmentStatus,"
        "debtAdjustedAmountMinor,paidAmountMinor,createdAt,updatedAt) "
        "VALUES (200,10,1,'主卡','招商银行','6225','2026-09',?,'CNY',10000,'','UNPAID',?,'NONE',0,0,?,?)",
        (NOW, NOW, NOW, NOW)
    )
    conn.execute(
        "INSERT INTO credit_card_statements "
        "(id,cardId,accountId,cardNameSnapshot,institutionSnapshot,cardTailSnapshot,billingMonth,"
        "statementDate,currency,amountMinor,notes,status,dueDate,debtAdjustmentStatus,"
        "debtAdjustedAmountMinor,paidAmountMinor,createdAt,updatedAt,deletedAt) "
        "VALUES (201,10,1,'主卡','招商银行','6225','2026-08',?,'CNY',8000,'','PAID',?,'NONE',0,8000,?,?,?)",
        (NOW, NOW, NOW, NOW, NOW)
    )
    conn.execute(
        "INSERT INTO statement_payments "
        "(id,statementId,amountMinor,currency,paidAt,adjustedDebt,adjustedAmountMinor,notes,createdAt) "
        "VALUES (300,200,2000,'CNY',?,1,2000,'',?)", (NOW, NOW)
    )
    conn.execute(
        "INSERT INTO statement_payments "
        "(id,statementId,amountMinor,currency,paidAt,adjustedDebt,adjustedAmountMinor,notes,createdAt,deletedAt) "
        "VALUES (301,201,8000,'CNY',?,1,8000,'',?,?)", (NOW, NOW, NOW)
    )
    conn.commit()
    conn.isolation_level = None
    conn.execute("VACUUM")
    conn.close()
    return path


def test_source_is_never_modified(source, tmp_path):
    before = _sha(source)
    dbtool.clean(source, str(tmp_path / "clean.db"))
    assert _sha(source) == before


def test_tombstones_are_gone_and_live_rows_survive(source, tmp_path):
    out = str(tmp_path / "clean.db")
    dbtool.clean(source, out)
    conn = sqlite3.connect(out)
    try:
        for table in dbtool.tombstone_tables(conn):
            rows = len(conn.execute(
                f"SELECT 1 FROM {table} WHERE {dbtool.TOMBSTONE_COLUMN} IS NOT NULL").fetchall())
            assert rows == 0, f"{table} 还有墓碑行"
        assert conn.execute("SELECT COUNT(*) FROM cards").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM card_faces").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM credit_card_statements").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM statement_payments").fetchone()[0] == 1
    finally:
        conn.close()


def test_children_of_removed_parents_do_not_survive(source, tmp_path):
    """墓碑账单的还款流水、墓碑卡片的卡面必须跟着走——留下来就是孤儿。"""
    out = str(tmp_path / "clean.db")
    report = dbtool.clean(source, out)
    conn = sqlite3.connect(out)
    try:
        assert conn.execute("PRAGMA foreign_key_check").fetchall() == []
        assert conn.execute(
            "SELECT COUNT(*) FROM statement_payments WHERE statementId NOT IN "
            "(SELECT id FROM credit_card_statements)").fetchone()[0] == 0
    finally:
        conn.close()
    kinds = {(s["step"], s["table"]) for s in report["steps"]}
    assert ("删除墓碑父行的从属数据", "statement_payments") in kinds
    assert ("删除墓碑父行的从属数据", "card_faces") in kinds


def test_zero_balance_shells_are_dropped_but_real_accounts_stay(source, tmp_path):
    out = str(tmp_path / "clean.db")
    report = dbtool.clean(source, out)
    dropped = {a["id"] for a in report["emptyAccounts"]}
    # 2 是「只有 0 元负债」的空壳；1 有真实账单和卡片必须留下；3 自己是墓碑
    assert dropped == {2}
    conn = sqlite3.connect(out)
    try:
        assert [r[0] for r in conn.execute("SELECT id FROM financial_accounts ORDER BY id")] == [1]
        assert conn.execute("SELECT COUNT(*) FROM account_positions WHERE accountId = 1").fetchone()[0] == 0
    finally:
        conn.close()


def test_orphan_positions_are_removed(source, tmp_path):
    """账户被删之后它的头寸必须一起消失——外键级联要真的落在产物上。"""
    out = str(tmp_path / "clean.db")
    dbtool.clean(source, out)
    conn = sqlite3.connect(out)
    try:
        assert conn.execute("SELECT COUNT(*) FROM account_positions").fetchone()[0] == 0
    finally:
        conn.close()


def test_inspect_reports_conflicts_and_shells(source):
    report = dbtool.inspect(source)
    assert report["usable"] is True
    assert report["version"] == dbmod.TARGET_VERSION
    assert [a["id"] for a in report["emptyAccounts"]] == [2]


def test_statement_owner_conflict_is_reported_and_fixed(source, tmp_path):
    """账单的出账卡在账户 1，账单却被挂到了账户 2 名下——归属要跟着那张卡走回来。"""
    path = source
    conn = sqlite3.connect(path)
    conn.execute("UPDATE credit_card_statements SET accountId = 2 WHERE id = 200")
    conn.commit()
    conn.close()

    probe = sqlite3.connect(path)
    probe.row_factory = sqlite3.Row
    conflicts = dbtool.statement_owner_conflicts(probe)
    probe.close()
    assert [c["id"] for c in conflicts] == [200]
    assert conflicts[0]["cardAccountId"] == 1

    out = str(tmp_path / "clean.db")
    dbtool.clean(path, out, fix_statement_owner=True)
    check = sqlite3.connect(out)
    try:
        assert check.execute(
            "SELECT accountId FROM credit_card_statements WHERE id = 200").fetchone()[0] == 1
    finally:
        check.close()

    keep = str(tmp_path / "keep.db")
    dbtool.clean(path, keep, fix_statement_owner=False)
    check2 = sqlite3.connect(keep)
    try:
        assert check2.execute(
            "SELECT accountId FROM credit_card_statements WHERE id = 200").fetchone()[0] == 2
    finally:
        check2.close()


def test_room_master_table_survives_vacuum(source, tmp_path):
    """导入要靠 `room_master_table.identity_hash` 通过 Room 校验，VACUUM 不许把它弄丢。"""
    conn = sqlite3.connect(source)
    conn.execute("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
    conn.execute("INSERT OR REPLACE INTO room_master_table VALUES (42, 'deadbeef')")
    conn.commit()
    conn.close()

    out = str(tmp_path / "clean.db")
    dbtool.clean(source, out)
    check = sqlite3.connect(out)
    try:
        assert check.execute("SELECT identity_hash FROM room_master_table WHERE id = 42").fetchone()[0] == "deadbeef"
        assert check.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
    finally:
        check.close()


def test_wrong_version_is_refused_with_actionable_advice(tmp_path):
    legacy = str(tmp_path / "legacy.db")
    conn = sqlite3.connect(legacy)
    conn.execute("CREATE TABLE cards (id INTEGER)")
    conn.execute("PRAGMA user_version = 30")
    conn.close()

    report = dbtool.inspect(legacy)
    assert report["usable"] is False

    with pytest.raises(dbtool.WrongVersion) as exc:
        dbtool.clean(legacy, str(tmp_path / "clean.db"))
    assert "CardWallet" in str(exc.value)
    # 转不过去也要能把原件留下来
    export = str(tmp_path / "kept.db")
    dbtool.export(legacy, export)
    assert dbmod.read_user_version(export) == 30


def test_not_a_database(tmp_path):
    junk = str(tmp_path / "junk.db")
    with open(junk, "wb") as fh:
        fh.write(b"garbage")
    with pytest.raises(dbtool.DbToolError):
        dbtool.inspect(junk)


def _legacy_source(tmp_path):
    """一个「版本不对」的源库——够让 convert 决定去调用一次性转换脚本。"""
    path = str(tmp_path / "legacy-v30.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE cards (id INTEGER)")
    conn.execute("PRAGMA user_version = 30")
    conn.commit()
    conn.close()
    return path


def _fake_converter(tmp_path, spy: str) -> str:
    """模仿 `tools/convert_to_cardwallet2.py` 的收尾方式：`sys.exit(main())`。"""
    script = tmp_path / "fake_converter.py"
    script.write_text(
        "import json, sqlite3, sys\n"
        "from cardwallet_pc.data import db\n"
        "opts = dict(zip(sys.argv[1::2], sys.argv[2::2]))\n"
        # optparse 那套老写法同上：这里不接受 `--out` 这种缩写。
        f"open({spy!r}, 'w', encoding='utf-8').write(json.dumps(opts))\n"
        "out = opts['--out-dir'] + '/' + opts['--out-name']\n"
        "conn = sqlite3.connect(out)\n"
        "db.create_schema(conn)\n"
        "conn.commit()\n"
        "conn.close()\n"
        "sys.exit(0)\n",
        encoding="utf-8",
    )
    return str(script)


def test_convert_uses_the_flag_names_the_script_actually_accepts(tmp_path):
    """`convert_to_cardwallet2.py` 只认 `--out-dir` + `--out-name`。

    传 `--out` 会被 argparse 判成「有歧义的缩写」直接退出——而这条命令正是
    恢复页交给用户去跑的那句话，写错等于把唯一的退路堵死。
    """
    spy = str(tmp_path / "argv.json")
    source = _legacy_source(tmp_path)
    staging = str(tmp_path / "converted.db.converted")
    dbtool.convert(source, str(tmp_path / "converted.db"), converter=_fake_converter(tmp_path, spy))

    opts = json.loads(open(spy, encoding="utf-8").read())
    assert "--out-dir" in opts and "--out-name" in opts
    assert "--out" not in opts, "脚本不认 `--out`（会被当成有歧义的缩写）"
    assert not os.path.exists(staging), "中间文件应当被清理掉"


def test_convert_still_cleans_up_when_the_script_exits_with_system_exit(tmp_path):
    """转换脚本以 `sys.exit(0)` 收尾，这个 SystemExit 会穿透 runpy 飞出 convert。

    曾经的表现：`-o` 指定的产物不见踪影，只剩一个 `.converted` 中间文件，
    墓碑与空壳也就原样留给用户。
    """
    spy = str(tmp_path / "argv.json")
    source = _legacy_source(tmp_path)
    out = str(tmp_path / "converted.db")
    report = dbtool.convert(source, out, converter=_fake_converter(tmp_path, spy))

    assert os.path.exists(out), "-o 指定的产物必须真的生成"
    assert report["output"] == os.path.abspath(out)
    assert report["convertedFrom"] == 30
    conn = sqlite3.connect(out)
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
    finally:
        conn.close()


def test_misplaced_cards_reports_but_never_changes(source, tmp_path):
    """卡名与某个空账户同名时只报告；`clean` **绝不**代改卡片归属。

    真实事故（2026-09-26）：先按「自动把卡挪回同名账户」实现，结果把工行那种
    **合法的多卡共享账户**拆散了——两张「World奋斗」卡被从统一账户里拽出来，
    各自塞回一个迁移留下的空壳。同一份数据里真正放错的反而没被命中。

    所以规则改成：只报不改。这条测试同时钉住「报告得有」和「一行都不许动」。
    """
    path = source
    conn = sqlite3.connect(path)
    # 账户 2 的名字改成与卡片 10 的卡面同名，并清掉它的 0 元头寸，
    # 让它成为一个「名字与某张卡相同」的空账户。
    conn.execute("UPDATE financial_accounts SET name = '主卡' WHERE id = 2")
    conn.execute("DELETE FROM account_positions WHERE accountId = 2")
    conn.commit()
    conn.close()

    probe = sqlite3.connect(path)
    probe.row_factory = sqlite3.Row
    found = dbtool.misplaced_cards(probe)
    probe.close()
    assert [c["cardId"] for c in found] == [10], "卡名与空账户同名应被报出来"
    assert found[0]["toAccount"] == 2

    out = str(tmp_path / "clean.db")
    dbtool.clean(path, out)

    check = sqlite3.connect(out)
    try:
        # **卡片归属一个都没动**（会被删空壳删掉的是账户，不是卡片行）。
        assert check.execute(
            "SELECT accountId FROM cards WHERE id = 10").fetchone()[0] == 1
        # 账单归属也仍跟着那张卡（账户 1），没有被按名字改到账户 2。
        assert check.execute(
            "SELECT accountId FROM credit_card_statements WHERE id = 200").fetchone()[0] == 1
    finally:
        check.close()


def test_misplaced_cards_skips_shared_account_with_other_cards(source):
    """账户名下还有别的卡时不算可疑——那正是「多卡共享一个账户」的合法形态。"""
    conn = sqlite3.connect(source)
    # 账户 1 名下已经有卡 10；把卡 11 从墓碑里放回账户 1，让它成为「多卡账户」。
    conn.execute("UPDATE cards SET deletedAt = NULL, accountId = 1 WHERE id = 11")
    conn.execute("UPDATE card_faces SET deletedAt = NULL WHERE id = 101")
    conn.execute("UPDATE card_faces SET cardName = '招商银行个人消费账户' WHERE id = 100")
    conn.commit()
    probe = conn
    probe.row_factory = sqlite3.Row
    try:
        found = dbtool.misplaced_cards(probe)
        assert found == [], "合法的多卡共享账户不该被报成归属可疑"
    finally:
        probe.close()


def test_clean_keeps_empty_account_that_is_a_move_destination(source, tmp_path):
    """空壳账户若是「可疑卡片归属」的落点，**不能删**——删了用户就没地方搬了。

    2026-09-26 用户真实库实测：账户 #8「长城万事达金卡数字版」是空壳，
    而卡 #6 正该搬进去。第一版把 #8 当空壳删了，清理后的库里卡 #6 **无处可去** ——
    工具自己把修复窗口关上了。
    """
    conn = sqlite3.connect(source)
    # 账户 2 改成卡 10 的同名（让它成为落点），并保证它是空的（fixture 里只有 0 元头寸）。
    conn.execute("UPDATE financial_accounts SET name = '主卡' WHERE id = 2")
    conn.commit()
    conn.close()

    out = str(tmp_path / "kept.db")
    report = dbtool.clean(source, out)

    kept = [a["id"] for a in report["emptyAccounts"]]
    assert 2 not in kept, "落点账户不该出现在「被删除的空壳」名单里"
    step = [s for s in report["steps"] if "落点" in s.get("step", "")]
    assert step and 2 in step[0]["ids"], "报告里要说明「这个空壳是为了搬迁而保留的」"

    check = sqlite3.connect(out)
    try:
        assert check.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 2 AND deletedAt IS NULL"
        ).fetchone()[0] == 1, "落点账户必须还在，否则卡片无处可搬"
    finally:
        check.close()


def test_clean_still_drops_junk_shells(source, tmp_path):
    """不是落点的空壳照旧删——保护规则不能把清理变成「什么都不清」。"""
    out = str(tmp_path / "dropped.db")
    report = dbtool.clean(source, out)
    # fixture 里账户 2 是纯空壳（不是任何卡的落点），应当被删掉。
    assert 2 in [a["id"] for a in report["emptyAccounts"]]
    check = sqlite3.connect(out)
    try:
        assert check.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 2"
        ).fetchone()[0] == 0
    finally:
        check.close()


def test_misplaced_cards_detects_swapped_pair(source):
    """两张卡的归属**对调**了，两张都要报出来（2026-09-26 中国银行实测形状）。

    只用「落点账户是不是空的」判断会漏掉一半：卡 A 想去账户 X，但账户 X 被卡 B
    占着。可卡 B 自己也有落点、而且那个落点是空的 —— 卡 B 搬走后 X 就空出来了。
    所以占着落点的那张卡「会不会腾出来」也要算进去。
    """
    conn = sqlite3.connect(source)
    # 造出对调：账户 1 叫「主卡」、账户 2 叫「副卡」，而两张卡正好反着住。
    conn.execute("UPDATE financial_accounts SET name = '主卡' WHERE id = 1")
    conn.execute("UPDATE financial_accounts SET name = '副卡' WHERE id = 2")
    conn.execute("UPDATE cards SET accountId = 2 WHERE id = 10")   # 主卡住在「副卡」账户
    conn.execute("UPDATE cards SET deletedAt = NULL, accountId = 1 WHERE id = 11")  # 副卡住在「主卡」账户
    conn.execute("UPDATE card_faces SET deletedAt = NULL WHERE id = 101")
    conn.commit()
    conn.row_factory = sqlite3.Row
    try:
        found = {c["cardId"]: c for c in dbtool.misplaced_cards(conn)}
        assert set(found) == {10, 11}, f"对调的两张卡都要报出来，实际={sorted(found)}"
        assert found[10]["toAccount"] == 1
        assert found[10]["fromAccount"] == 2
        assert found[11]["toAccount"] == 2
        assert found[11]["fromAccount"] == 1
    finally:
        conn.close()


def test_misplaced_cards_detects_boc_chain(source):
    """三步链：卡 A→账户 X（X 被卡 B 占着）→账户 Y（空），A 也要报。

    中国银行真实数据就是这个形状：卡 5→账户 7，而账户 7 被卡 6 占着，
    卡 6 又要去空壳账户 8。只报「落点为空」的那些卡会漏掉链条的入口。
    """
    conn = sqlite3.connect(source)
    # 账户 1 改名为「主卡乙」（卡 10 的落点，但账户 1 被卡 11 占着）。
    # 新建空账户 4「副卡」（卡 11 的落点）。
    # 把卡 10 挪到账户 2，让账户 1 只剩卡 11。
    conn.execute(
        "INSERT INTO financial_accounts "
        "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (4,'CMB','招商银行','副卡','CREDIT','CNY','ACTIVE',?,?,NULL)", (NOW, NOW)
    )
    conn.execute("UPDATE financial_accounts SET name = '主卡乙' WHERE id = 1")
    conn.execute("UPDATE cards SET accountId = 2 WHERE id = 10")            # 卡10 现在在账户2
    conn.execute("UPDATE cards SET deletedAt = NULL, accountId = 1 WHERE id = 11")
    conn.execute("UPDATE card_faces SET deletedAt = NULL WHERE id = 101")
    conn.execute("UPDATE card_faces SET cardName = '主卡乙' WHERE id = 100")   # 卡10 的落点 = 账户1
    conn.execute("UPDATE card_faces SET cardName = '副卡' WHERE id = 101")     # 卡11 的落点 = 账户4
    conn.commit()
    conn.row_factory = sqlite3.Row
    try:
        found = {c["cardId"]: c for c in dbtool.misplaced_cards(conn)}
        assert 10 in found, "链条入口那张卡（落点被占着）必须报出来"
        assert found[10]["toAccount"] == 1, "卡10 想去账户 1"
        assert 11 in found, "占着别人落点的卡（卡11）也必须报出来"
        assert found[11]["toAccount"] == 4, "卡11 的落点是空账户 4"
    finally:
        conn.close()


def _make_swapped_pair(path: str) -> None:
    """把 fixture 造成「主卡/副卡归属对调」：卡 10 住账户 2、卡 11 住账户 1。

    两张卡的卡面名改成与**另一个**账户同名，这样两边都有落点、互相占着，
    正是中国银行那种真·对调形状。
    """
    conn = sqlite3.connect(path)
    conn.execute("UPDATE financial_accounts SET name = '主卡' WHERE id = 1")
    conn.execute("UPDATE financial_accounts SET name = '副卡' WHERE id = 2")
    conn.execute("UPDATE cards SET accountId = 2 WHERE id = 10")
    conn.execute("UPDATE cards SET deletedAt = NULL, accountId = 1 WHERE id = 11")
    conn.execute("UPDATE card_faces SET deletedAt = NULL WHERE id = 101")
    conn.execute("UPDATE card_faces SET cardName = '副卡' WHERE id = 101")
    # 账单跟着它出账的那张卡（卡 10）落在账户 2。
    conn.execute("UPDATE credit_card_statements SET accountId = 2 WHERE id = 200")
    conn.commit()
    conn.close()


def test_misplaced_cards_skips_two_same_named_cards_sharing_one_destination(source):
    """两张同名卡抢同一个落点 = 多卡共享账户，**不是**归属错位（2026-09-26 工行实测）。

    回归：`_rearrangement_lands` 只看「落点有没有腾出来」，两张卡去同一个空账户时
    会被判成双双落地。按那个结论去搬，等于把用户合法的多卡共享账户拆成
    「一个账户一张卡」—— 真事故：工行账户 #11「World奋斗卡统一账户」名下两张都叫
    「World奋斗·中国很赞信用卡」，账户 #10 是它的同名空壳。

    判据必须是「落点独占」，而且必须放在**分支之前**：落点是空壳时走的是
    「直接采信」那条路径，根本不会去问 `_rearrangement_lands`。
    """
    conn = sqlite3.connect(source)
    conn.execute("UPDATE financial_accounts SET name = '主卡' WHERE id = 2")
    # 卡 11 回到账户 1，并改成与卡 10 同名 —— 两张「主卡」都要去账户 2。
    conn.execute("UPDATE cards SET deletedAt = NULL, accountId = 1 WHERE id = 11")
    conn.execute("UPDATE card_faces SET deletedAt = NULL, cardName = '主卡' WHERE id = 101")
    conn.commit()
    conn.row_factory = sqlite3.Row
    try:
        found = dbtool.misplaced_cards(conn)
    finally:
        conn.close()
    assert found == [], "两张同名卡抢同一个落点，应判为多卡共享账户而不是归属可疑"


def test_apply_card_ownership_moves_cards_and_carries_statements(source):
    """可证明的对调要搬正，并且**账单跟卡走**（2026-09-26 用户截图里那条）。

    账单页是按 `credit_card_statements.accountId` 分组的：卡搬了、账单不搬，
    页面就会继续把这张卡的钱算在旧账户名下 —— 显示成
    「统一账户：长城BOC-AI信用卡 / 长城万事达金卡数字版」，正是用户圈出来的 bug。
    """
    _make_swapped_pair(source)
    conn = sqlite3.connect(source)
    conn.row_factory = sqlite3.Row
    try:
        moves = dbtool.apply_card_ownership(conn, now=NOW)
        assert {m["cardId"] for m in moves} == {10, 11}, "对调的两张卡都要搬"

        def account_of(table: str, row_id: int) -> int:
            return conn.execute(
                f"SELECT accountId FROM {table} WHERE id = ?", (row_id,)
            ).fetchone()[0]

        assert account_of("cards", 10) == 1, "卡10 搬回账户 1"
        assert account_of("cards", 11) == 2, "卡11 搬回账户 2"
        assert account_of("credit_card_statements", 200) == 1, \
            "账单必须跟着卡走到新账户，否则账单页仍显示旧账户名"
        assert account_of("credit_card_statements", 201) == 1, \
            "连同卡的墓碑账单不该被搬（deletedAt IS NULL 过滤）"

        by_card = {m["cardId"]: m["statementsMoved"] for m in moves}
        assert by_card[10] == 1, "卡10 随行 1 条有效账单"
        assert by_card[11] == 0, "卡11 名下没有有效账单"
    finally:
        conn.close()


def test_clean_fixes_card_ownership_only_when_asked(source, tmp_path):
    """默认**不**改卡片归属；显式开了才搬 —— 改归属是语义动作，不是清理垃圾。"""
    _make_swapped_pair(source)
    plain_path = str(tmp_path / "plain.db")
    plain = dbtool.clean(source, plain_path)
    assert plain["ownershipMoves"] == [], "默认不该代改卡片归属"
    check = sqlite3.connect(plain_path)
    try:
        assert check.execute(
            "SELECT accountId FROM cards WHERE id = 10").fetchone()[0] == 2, \
            "没开开关时卡片归属一个都不许动"
    finally:
        check.close()

    fixed_path = str(tmp_path / "fixed.db")
    fixed = dbtool.clean(source, fixed_path, fix_card_ownership=True)
    assert len(fixed["ownershipMoves"]) == 2
    assert fixed["misplacedCards"] == [], "搬完之后就不该再有可疑归属"
    check = sqlite3.connect(fixed_path)
    try:
        assert check.execute(
            "SELECT accountId FROM cards WHERE id = 10").fetchone()[0] == 1
        assert check.execute(
            "SELECT accountId FROM credit_card_statements WHERE id = 200"
        ).fetchone()[0] == 1, "账单要跟着卡一起落到新账户"
    finally:
        check.close()


def _make_orphan_investment(path: str) -> None:
    """造出「条款行换了账户、旧账户还挂着本金头寸」的形状。

    账户 4 = 旧账户（没人认领，7705.74），账户 5 = 现在被 investments 认领的那个。
    """
    conn = sqlite3.connect(path)
    for account_id, amount in ((4, 770574), (5, 770646)):
        conn.execute(
            "INSERT INTO financial_accounts "
            "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,"
            "createdAt,updatedAt,deletedAt) "
            "VALUES (?,'CMB','招商银行',?,'INVESTMENT','CNY','ACTIVE',?,?,NULL)",
            (account_id, f"招商银行 · 某理财{account_id}", NOW, NOW),
        )
        conn.execute(
            "INSERT INTO account_positions "
            "(accountId,positionType,currency,amountMinor,confirmed,label,updatedAt) "
            "VALUES (?,'INVESTMENT_PRINCIPAL','CNY',?,1,'',?)",
            (account_id, amount, NOW),
        )
    conn.execute(
        "INSERT INTO investments "
        "(id,bankCode,bankName,costMinor,currency,notes,settled,createdAt,updatedAt,accountId,deletedAt) "
        "VALUES (1,'CMB','招商银行',770646,'CNY','某理财',0,?,?,5,NULL)",
        (NOW, NOW),
    )
    conn.commit()
    conn.close()


def test_clean_drops_orphan_investment_account(source, tmp_path):
    """没人认领的投资账户必须清掉——它的金额本来被重复计入资产。

    2026-09-26 用户实测：`InvestmentViewModel.save()` 构造 `Investment(...)` 时
    不带 `accountId`（表单里没有这个字段），`InvestmentRepository.syncAccount`
    见「没有账户」就新建一个，旧账户连同 `INVESTMENT_PRINCIPAL` 头寸留在原地，
    资产页按账户汇总头寸 → 同一笔理财算两遍。招行从 8939.62 涨到 16646.08。

    代码侧已经修好（编辑时回填原账户），这条钉的是**已经产生的孤儿要能被清掉**。
    """
    _make_orphan_investment(source)
    report = dbtool.clean(source, str(tmp_path / "repaired.db"))

    assert [o["id"] for o in report["orphanAssetAccounts"]] == [4], \
        "只有没人认领的账户 4 该被报出来"
    step = [s for s in report["steps"] if "没人认领" in s.get("step", "")]
    assert step and step[0]["ids"] == [4]
    assert step[0]["positions"] == 1, "它的本金头寸也要一起删，否则钱还挂在空账户上"

    check = sqlite3.connect(str(tmp_path / "repaired.db"))
    try:
        assert check.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 4"
        ).fetchone()[0] == 0, "孤儿账户该被删掉"
        assert check.execute(
            "SELECT COUNT(*) FROM account_positions WHERE accountId = 4"
        ).fetchone()[0] == 0, "孤儿头寸该被删掉"
        # 被条款行认领的账户一个都不能动，否则就是把真数据删了。
        assert check.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 5 AND deletedAt IS NULL"
        ).fetchone()[0] == 1
        assert check.execute(
            "SELECT amountMinor FROM account_positions WHERE accountId = 5"
        ).fetchone()[0] == 770646
        assert check.execute(
            "SELECT accountId FROM investments WHERE id = 1"
        ).fetchone()[0] == 5
    finally:
        check.close()


def test_orphan_asset_accounts_leaves_other_account_types_alone(source, tmp_path):
    """只有投资/贷款账户适用这条规则；别的账户类型（信用卡、存款）不碰。

    信用卡账户本来就可以没有条款行（它挂的是卡），拿这条规则去删会把整个卡包清空。
    """
    conn = sqlite3.connect(source)
    # 账户 2 是 fixture 里的信用卡账户：给它一条非零头寸，仍**不该**被这条规则盯上。
    conn.execute(
        "UPDATE account_positions SET amountMinor = 12345 WHERE accountId = 2"
    )
    conn.commit()
    conn.row_factory = sqlite3.Row
    try:
        assert dbtool.orphan_asset_accounts(conn) == [], \
            "CREDIT / DEPOSIT 账户不该被当成「没人认领的投资账户」"
    finally:
        conn.close()

    report = dbtool.clean(source, str(tmp_path / "kept.db"))
    assert report["orphanAssetAccounts"] == []
    check = sqlite3.connect(str(tmp_path / "kept.db"))
    try:
        assert check.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 2 AND deletedAt IS NULL"
        ).fetchone()[0] == 1, "信用卡账户必须原样保留"
    finally:
        check.close()


# ─────────────────────────────────────── 2026-10-05：遗留统一账户 + 零外币欠款


def _unified_shell_source(tmp_path) -> str:
    """1.2 那两条新规则的形状，一次造齐。

    | 账户 | 银行 / 模式 | 名字 | 成员卡 | 头寸 | 期望 |
    | --- | --- | --- | --- | --- | --- |
    | 1 | BOC PER_CARD | 中国银行个人消费账户 | 无 | CNY 1870 | **遗留（带钱）** |
    | 2 | ICBC PER_CARD | 中国工商银行个人消费账户 | 卡 20 | CNY 22164 | 保留（是普通信用卡账户） |
    | 3 | CMB UNIFIED | 招商银行个人消费账户 | 无 | CNY 0 | 保留（统一模式主体） |
    | 4 | ICBC PER_CARD | World奋斗卡统一账户 | 卡 21/22 | CNY 0 | 保留（合法共享账户） |
    | 5 | BOC PER_CARD | 中国银行存款账户（DEPOSIT） | 无 | — | 保留（存款账户） |
    | 6 | ICBC PER_CARD | 中国工商银行个人消费账户 | 无 | 无 | **遗留（无钱）** |
    | 7 | ICBC PER_CARD | 中国工商银行 · 存折 | 无 | JPY 0 / USD 969 / CNY 0 | 保留 + 清掉 JPY 0 |
    """
    path = str(tmp_path / "legacy.db")
    conn = sqlite3.connect(path)
    dbmod.create_schema(conn)
    for code, name, mode in (
        ("BOC", "中国银行", "PER_CARD"),
        ("ICBC", "中国工商银行", "PER_CARD"),
        ("CMB", "招商银行", "UNIFIED"),
    ):
        conn.execute(
            "INSERT INTO banks VALUES (?,?,'','','#000000',NULL,NULL,NULL,NULL,?,?,?)",
            (code, name, NOW, NOW, mode),
        )
    accounts = [
        (1, "BOC", "中国银行", "中国银行个人消费账户", "CREDIT", "CNY"),
        (2, "ICBC", "中国工商银行", "中国工商银行个人消费账户", "CREDIT", "CNY"),
        (3, "CMB", "招商银行", "招商银行个人消费账户", "CREDIT", "CNY"),
        (4, "ICBC", "中国工商银行", "World奋斗卡统一账户", "CREDIT", "CNY"),
        (5, "BOC", "中国银行", "中国银行存款账户", "DEPOSIT", "CNY"),
        (6, "ICBC", "中国工商银行", "中国工商银行个人消费账户", "CREDIT", "CNY"),
        (7, "ICBC", "中国工商银行", "中国工商银行 · 存折", "CREDIT", "CNY"),
    ]
    for account_id, code, institution, name, account_type, base in accounts:
        conn.execute(
            "INSERT INTO financial_accounts "
            "(id,institutionCode,institutionName,name,accountType,baseCurrency,status,"
            "createdAt,updatedAt,deletedAt) VALUES (?,?,?,?,?,?,'ACTIVE',?,?,NULL)",
            (account_id, code, institution, name, account_type, base, NOW, NOW),
        )
    cards = [(20, "ICBC", "中国工商银行", 2), (21, "ICBC", "中国工商银行", 4),
             (22, "ICBC", "中国工商银行", 4)]
    for card_id, code, institution, account_id in cards:
        conn.execute(
            "INSERT INTO cards "
            "(id,institutionCode,institution,cardType,baseCurrency,annualFeeCycleStartMonth,"
            "annualFeeWaiverOperator,lifecycleStatus,sortOrder,createdAt,updatedAt,accountId,deletedAt) "
            "VALUES (?,?,?,'CREDIT','CNY',1,'AND','ACTIVE',0,?,?,?,NULL)",
            (card_id, code, institution, NOW, NOW, account_id),
        )
    positions = [
        (1, "DEBT", "CNY", 1870, 1),
        (2, "DEBT", "CNY", 22164, 1),
        (3, "DEBT", "CNY", 0, 1),
        (4, "DEBT", "CNY", 0, 1),
        (7, "DEBT", "JPY", 0, 1),
        (7, "DEBT", "USD", 969, 1),
        (7, "DEBT", "CNY", 0, 1),
    ]
    for account_id, position_type, currency, amount, confirmed in positions:
        conn.execute(
            "INSERT INTO account_positions "
            "(accountId,positionType,currency,amountMinor,confirmed,label,updatedAt) "
            "VALUES (?,?,?,?,?,'',?)",
            (account_id, position_type, currency, amount, confirmed, NOW),
        )
    conn.execute(
        "INSERT INTO credit_card_statements "
        "(id,cardId,accountId,cardNameSnapshot,institutionSnapshot,cardTailSnapshot,billingMonth,"
        "statementDate,currency,amountMinor,notes,status,dueDate,debtAdjustmentStatus,"
        "debtAdjustedAmountMinor,paidAmountMinor,createdAt,updatedAt) "
        "VALUES (500,20,2,'工银聚财卡','中国工商银行','0487','2026-09',?,'JPY',2860,'','PAID',?"
        ",'APPLIED',2860,2860,?,?)",
        (NOW, NOW, NOW, NOW),
    )
    conn.commit()
    conn.close()
    return path


def test_legacy_unified_accounts_uses_category_and_membership_not_the_bank(tmp_path):
    """判据必须落在「账户类别 + 命名来源 + 有没有成员卡」上，不能按银行一刀切。"""
    path = _unified_shell_source(tmp_path)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    try:
        found = dbtool.legacy_unified_accounts(conn)
    finally:
        conn.close()
    ids = {a["id"] for a in found}
    assert ids == {1, 6}, f"只该认出账户 1（带钱）与 6（无钱），实际 {ids}"
    by_id = {a["id"]: a for a in found}
    assert by_id[1]["carriesMoney"] is True
    assert by_id[6]["carriesMoney"] is False


def test_settled_foreign_debt_uses_account_base_currency(tmp_path):
    """零外币欠款按**账户本位币**判断，不是「只要不是 CNY 就算外币」。"""
    path = _unified_shell_source(tmp_path)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    try:
        found = dbtool.settled_foreign_debt_positions(conn)
    finally:
        conn.close()
    assert [(p["accountId"], p["currency"]) for p in found] == [(7, "JPY")], \
        "¥0 的外币欠款要清；本位币 CNY 的 0 与非零 USD 969 都要留下"


def test_clean_removes_settled_foreign_debt_and_keeps_history(tmp_path):
    path = _unified_shell_source(tmp_path)
    out = str(tmp_path / "clean.db")
    report = dbtool.clean(path, out)
    assert report["settledForeignDebt"], "体检报告里要列出被清掉的外币零欠款"
    conn = sqlite3.connect(out)
    try:
        left = conn.execute(
            "SELECT currency, amountMinor FROM account_positions "
            "WHERE accountId = 7 ORDER BY currency").fetchall()
        assert left == [("CNY", 0), ("USD", 969)], f"实际 {left}"
        assert conn.execute(
            "SELECT COUNT(*) FROM credit_card_statements WHERE currency = 'JPY'"
        ).fetchone()[0] == 1, "历史外币账单必须保留"
    finally:
        conn.close()


def test_clean_reports_money_bearing_legacy_account_but_never_deletes_it(tmp_path):
    """带钱的遗留壳**只报告**：删掉等于把一笔真实负债清零，工具不许自作主张。"""
    path = _unified_shell_source(tmp_path)
    out = str(tmp_path / "clean.db")
    report = dbtool.clean(path, out)
    assert {a["id"] for a in report["legacyUnifiedAccounts"]} == {1}, \
        "带钱的遗留壳要列进报告"
    conn = sqlite3.connect(out)
    try:
        assert conn.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 1 AND deletedAt IS NULL"
        ).fetchone()[0] == 1, "账户 1 必须还在"
        assert conn.execute(
            "SELECT amountMinor FROM account_positions WHERE accountId = 1"
        ).fetchone()[0] == 1870, "它的 1870 一分不能少"
        # 无钱的遗留壳（账户 6）本来就没有金额，当空壳删掉是安全的。
        assert conn.execute(
            "SELECT COUNT(*) FROM financial_accounts WHERE id = 6"
        ).fetchone()[0] == 0
    finally:
        conn.close()


def test_apply_card_ownership_carries_positions_with_the_card(tmp_path):
    """搬卡必须把**头寸**一起处理掉——这是中行账户 23 那种残留壳的根因。

    回归：`apply_card_ownership` 早先只改 `cards.accountId` 和随行账单，卡走了、
    账户上那条欠款头寸还在，账户随即变成「零张卡 + 有欠款」的遗留统一账户壳。
    """
    path = str(tmp_path / "move.db")
    conn = sqlite3.connect(path)
    dbmod.create_schema(conn)
    conn.execute(
        "INSERT INTO banks VALUES ('BOC','中国银行','','','#000000',NULL,NULL,NULL,NULL,?,?,"
        "'PER_CARD')", (NOW, NOW))
    # 账户 1 是「卡名同名」的落点；卡 30 现在住在账户 2（旧统一账户壳）。
    conn.execute(
        "INSERT INTO financial_accounts (id,institutionCode,institutionName,name,accountType,"
        "baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (1,'BOC','中国银行','长城BOC-AI信用卡','CREDIT','CNY','ACTIVE',?,?,NULL)",
        (NOW, NOW))
    conn.execute(
        "INSERT INTO financial_accounts (id,institutionCode,institutionName,name,accountType,"
        "baseCurrency,status,createdAt,updatedAt,deletedAt) "
        "VALUES (2,'BOC','中国银行','中国银行个人消费账户','CREDIT','CNY','ACTIVE',?,?,NULL)",
        (NOW, NOW))
    conn.execute(
        "INSERT INTO cards (id,institutionCode,institution,cardType,baseCurrency,"
        "annualFeeCycleStartMonth,annualFeeWaiverOperator,lifecycleStatus,sortOrder,createdAt,"
        "updatedAt,accountId,deletedAt) "
        "VALUES (30,'BOC','中国银行','CREDIT','CNY',1,'AND','ACTIVE',0,?,?,2,NULL)",
        (NOW, NOW))
    conn.execute(
        "INSERT INTO card_faces (id,cardId,cardNumber,cardName,cardOrganization,cardFaceType,"
        "isSupplementary,sortOrder,createdAt,updatedAt) "
        "VALUES (1,30,'6227','长城BOC-AI信用卡','UNIONPAY','MAIN',0,0,?,?)", (NOW, NOW))
    conn.execute(
        "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,confirmed,"
        "label,updatedAt) VALUES (2,'DEBT','CNY',1870,1,'',?)", (NOW,))
    conn.execute(
        "INSERT INTO account_positions (accountId,positionType,currency,amountMinor,confirmed,"
        "label,updatedAt) VALUES (2,'DEBT','JPY',0,1,'',?)", (NOW,))
    conn.commit()
    conn.row_factory = sqlite3.Row
    try:
        moves = dbtool.apply_card_ownership(conn, now=NOW)
        conn.commit()
        assert len(moves) == 1, f"卡 30 该被搬回账户 1，实际 {moves}"
        assert moves[0]["positionsMoved"] == 1, "1870 那笔该跟着卡走到账户 1"
        assert moves[0]["positionsRemoved"] == 1, "已确认的零外币欠款直接删掉，不留墓碑"
        assert moves[0]["positionsArchived"] == 0, "目标账户还没有同位置头寸，不该有归档"
        # 卡走了，旧账户 2 上不能留下任何头寸——否则就是下一个「遗留统一账户」。
        assert conn.execute(
            "SELECT COUNT(*) FROM account_positions WHERE accountId = 2"
        ).fetchone()[0] == 0, "旧账户不能剩下没人认领的头寸"
        assert conn.execute(
            "SELECT amountMinor FROM account_positions WHERE accountId = 1 "
            "AND positionType = 'DEBT' AND currency = 'CNY'"
        ).fetchone()[0] == 1870
        # 这一搬正是「根因修复」的证据：账户 2 现在**没有钱也没有卡**了，
        # 于是它从「带钱的遗留壳」降级成「无钱的遗留壳」——clean 的空壳步骤能安全收掉它。
        leftover = dbtool.legacy_unified_accounts(conn)
        assert [(a["id"], a["carriesMoney"]) for a in leftover] == [(2, False)], \
            f"搬完之后账户 2 该变成无钱的遗留壳，实际 {leftover}"
    finally:
        conn.close()
