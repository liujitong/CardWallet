"""数据库体检 / 清理 / 导出：把「能用但不干净」的库变成一个干净的 .db 文件。

## 为什么要有这个工具

- **墓碑是早期实现的账本习惯**：`deletedAt` 软删要在每一处读路径上都记得过滤，
  漏一处就是「已注销的卡还在资产里」。CardWallet 的库是**一次性生成的新库**，
  用户手里没有需要留痕的历史，**直接物理删除更安全也更干净**。
- **删行 ≠ 删依赖**：还款流水挂在账单上、卡面挂在卡上、头寸挂在账户上。
  只删父行会留下一批孤儿——它们不影响显示，但会让「COUNT(*) 对不上账」这种核对失败。
- **绝不改源库**：所有动作都在副本上进行（`--out` 就是产物路径），源库以只读方式打开。

## 用法（命令行）

    python tools/cardwallet_db.py inspect <db>              # 只看不改
    python tools/cardwallet_db.py clean <db> -o clean.db    # 生成清理后的库
    python tools/cardwallet_db.py export <db> -o copy.db    # 版本不符时先把原件留下来

版本号不对的库**不会被改写**：要么 `export` 留档，要么按提示用 1 代转换工具转。
"""
from __future__ import annotations

import json
import os
import shutil
import sqlite3
import time

from .db import (
    TARGET_VERSION,
    checkpoint,
    is_sqlite_file,
    read_user_version,
)

TOMBSTONE_COLUMN = "deletedAt"

# 银行级统一账户的默认命名后缀。Android 侧同源：
# `FinancialAccount.defaultName()`（`data/entity/FinancialAccount.kt`）。
# 两边必须一致——PC 靠它认「这是银行级统一账户的命名」，认错了就删错账户。
UNIFIED_ACCOUNT_SUFFIX = "个人消费账户"


def default_unified_account_name(institution_name: str) -> str:
    """`XX银行` → `XX银行个人消费账户`。与 Android `FinancialAccount.defaultName` 同源。"""
    return f"{institution_name}{UNIFIED_ACCOUNT_SUFFIX}"

# 业务表的父子关系。SQLite 的 ON DELETE CASCADE 只覆盖了其中两条
# （`card_faces.cardId`、`account_positions.accountId`），剩下的必须手工清：
# 只删父行会留下一批看不见的孤儿，核对行数时永远对不上账。
CHILD_OF: list[tuple[str, str, str]] = [
    # 子表, 子表外键列, 父表
    ("statement_payments", "statementId", "credit_card_statements"),
    ("card_faces", "cardId", "cards"),
    ("account_positions", "accountId", "financial_accounts"),
    ("credit_card_statements", "accountId", "financial_accounts"),
    ("loans", "accountId", "financial_accounts"),
    ("investments", "accountId", "financial_accounts"),
]


class DbToolError(RuntimeError):
    pass


class WrongVersion(DbToolError):
    """库的 `user_version` 不是本端唯一支持的版本。"""


# ------------------------------------------------------------------ 体检

def row_to_dict(row: sqlite3.Row) -> dict:
    """`dict(sqlite3.Row)` 不可用（Row 迭代出来的是值，不是键值对）。"""
    return {key: row[key] for key in row.keys()}


def table_names(conn: sqlite3.Connection) -> list[str]:
    rows = conn.execute(
        "SELECT name FROM sqlite_master WHERE type = 'table' "
        "AND name NOT LIKE 'sqlite_%' ORDER BY name"
    ).fetchall()
    return [r[0] for r in rows]


def has_column(conn: sqlite3.Connection, table: str, column: str) -> bool:
    return any(r[1] == column for r in conn.execute(f"PRAGMA table_info({table})"))


def tombstone_tables(conn: sqlite3.Connection) -> list[str]:
    """带墓碑列的表（按需发掘，不写死表名——加表时这里不用跟着改）。"""
    return [t for t in table_names(conn) if has_column(conn, t, TOMBSTONE_COLUMN)]


def count_of(conn: sqlite3.Connection, table: str, where: str = "") -> int:
    sql = f"SELECT COUNT(*) FROM {table}{(' WHERE ' + where) if where else ''}"
    return int(conn.execute(sql).fetchone()[0])


def _missing_parent_rows(conn: sqlite3.Connection) -> list[tuple[str, int]]:
    """父行已经不存在的子行（孤儿）。"""
    found: list[tuple[str, int]] = []
    for child, key, parent in CHILD_OF:
        if not has_column(conn, child, key):
            continue
        n = count_of(
            conn, child,
            f"{key} IS NOT NULL AND {key} NOT IN (SELECT id FROM {parent})"
        )
        if n:
            found.append((f"{child}.{key} → {parent}", n))
    return found


def statement_owner_conflicts(conn: sqlite3.Connection) -> list[dict]:
    """账单归属与「出账那张卡现在所在的账户」不一致的行。

    写入时 `accountId` 是快照，卡片后来换了账户不该改写历史——但被 2026-09 那个
    bug 改坏的行正好也是这个形状：**账单的卡在账户 A，账单却挂在账户 B 名下**。
    只报出来，改不改交给调用方（CLI 默认改，`--no-fix-statement-owner` 保留）。

    只看 `subjectType = 'CARD'`：账户级账单的主体是 `accountId`，`cardId` 只是
    出账卡留痕，它跟哪张卡现在住在哪没有关系，不该被当成归属漂移。
    """
    rows = conn.execute(
        "SELECT s.id, s.cardId, s.accountId, s.cardNameSnapshot, s.cardTailSnapshot, "
        "c.accountId AS cardAccountId, a.name AS accountName "
        "FROM credit_card_statements s "
        "JOIN cards c ON c.id = s.cardId "
        "LEFT JOIN financial_accounts a ON a.id = c.accountId "
        "WHERE s.deletedAt IS NULL AND c.deletedAt IS NULL "
        "AND s.subjectType = 'CARD' "
        "AND c.accountId IS NOT NULL AND s.accountId IS NOT c.accountId "
        "ORDER BY s.id"
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def empty_accounts(conn: sqlite3.Connection) -> list[dict]:
    """没有任何卡片、头寸、账单、贷款、理财的账户——空壳账户。

    典型来源：反复建同名的「XX银行个人消费账户」（统一账户）留下的残留，
    以及把成员卡全部移出后忘记清掉的账户壳。它们不出现在任何界面里，
    只会让「为什么我有这么多账户」这个问题变得更难回答。

    判定为壳的标准是：**没有卡、没有账单、没有贷款/理财，且头寸要么没有、
    要么全是 0**。最后那条是给「反复点『新建统一账户』」留下的残骸用的——
    那种账户只剩一条金额为 0 的负债头寸撑着，看起来像有数据，实际是空壳。
    NULL（未知）头寸算「有数据」，绝不当作 0。
    """
    rows = conn.execute(
        "SELECT a.id, a.name, a.accountType, a.institutionName FROM financial_accounts a "
        "WHERE a.deletedAt IS NULL "
        "AND NOT EXISTS (SELECT 1 FROM cards c WHERE c.accountId = a.id AND c.deletedAt IS NULL) "
        "AND NOT EXISTS (SELECT 1 FROM credit_card_statements s WHERE s.accountId = a.id AND s.deletedAt IS NULL) "
        "AND NOT EXISTS (SELECT 1 FROM loans l WHERE l.accountId = a.id AND l.deletedAt IS NULL) "
        "AND NOT EXISTS (SELECT 1 FROM investments i WHERE i.accountId = a.id AND i.deletedAt IS NULL) "
        "AND NOT EXISTS (SELECT 1 FROM account_positions p WHERE p.accountId = a.id "
        "                 AND p.deletedAt IS NULL AND IFNULL(p.amountMinor, 1) <> 0) "
        "ORDER BY a.id"
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def orphan_asset_accounts(conn: sqlite3.Connection) -> list[dict]:
    """投资 / 贷款账户里**没有任何条款行认领它**的那些（含它头上的头寸）。

    ## 这些账户是怎么来的（2026-09-26 用户真实库实测）

    `InvestmentRepository.syncAccount` / `LoanRepository.syncAccount` 早先只认
    「调用方传进来的 accountId」；而**编辑页的表单里根本没有这个字段**
    （`InvestmentFormState` / `LoanFormState` 都不带它），于是每次保存都被当成
    「这笔还没有账户」，`insertAccount` 新建一个，旧的连同它头上的
    `INVESTMENT_PRINCIPAL` / `LOAN_PRINCIPAL` 头寸留在原地没人认领。

    资产页是**按账户汇总头寸**的，所以同一笔钱被算两遍，而且每编辑一次就再翻一倍。
    实测：招商银行一笔 7705.74 的理财被动过一次，招行就从
    存款 1233.88 + 理财 7705.74 = **8939.62** 涨成
    1233.88 + 7705.74 + 7706.46 = **16646.08**（用户报的「16646」）。

    代码侧已经修好（编辑时回填原账户，见 Android 的
    `InvestmentLoanAccountGuardTest`），但**已经产生的孤儿账户必须清掉**，
    否则数字永远偏高。

    判定：账户类型是 INVESTMENT / LOAN、未删除，`investments` / `loans` 里
    没有任何未删除行指向它，**且它头上至少有一条非零头寸** —— 最后那条把
    「纯空壳」留给 [empty_accounts]，这里只管「认领不上的钱」。

    金额一并报出来，让用户能核对「少了多少钱」。
    """
    rows = conn.execute(
        "SELECT a.id, a.name, a.accountType, a.institutionName, "
        "       p.positionType, p.currency, p.amountMinor "
        "FROM financial_accounts a "
        "JOIN account_positions p ON p.accountId = a.id AND p.deletedAt IS NULL "
        "WHERE a.deletedAt IS NULL "
        "AND a.accountType IN ('INVESTMENT', 'LOAN') "
        "AND IFNULL(p.amountMinor, 1) <> 0 "
        "AND NOT EXISTS (SELECT 1 FROM investments i "
        "                WHERE i.accountId = a.id AND i.deletedAt IS NULL) "
        "AND NOT EXISTS (SELECT 1 FROM loans l "
        "                WHERE l.accountId = a.id AND l.deletedAt IS NULL) "
        "ORDER BY a.id"
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def legacy_unified_accounts(conn: sqlite3.Connection) -> list[dict]:
    """**遗留的银行级统一账户**：银行已经不是统一结算模式，却还留着那个账户壳。

    ## 判据（2026-10-05 用户裁定，与 Android `legacyUnifiedAccountIds` 同源）

    必须同时成立：

    * `accountType = 'CREDIT'`——存款 / 贷款 / 投资账户各有用途，不归这条规则管；
    * 有机构名，且**名字正好是 `XX银行个人消费账户`**（[default_unified_account_name]）。
      这条是关键：单卡自有账户（`XX信用卡账户`、`XX · 卡名`）即使被搬空，
      仍是合法的「把卡放回去」的落点，不能当遗留；
    * 该机构**不是** `UNIFIED` 模式（统一模式下它就是正常的统一账户主体）；
    * **零张成员卡**——名下还有卡的账户是正常账户。
      实测：工行账户 22「中国工商银行个人消费账户」名下挂着卡 11，是**普通信用卡账户**，
      必须保留；中行账户 23 才是真正的遗留壳。
    * **没有账单引用**——还挂着历史账单的账户要先按 §「模式关闭」那条路恢复按卡归属，
      再删，不能连账单一起清掉。

    ## 这条判据为什么不能写成「凡是 PER_CARD 银行就清掉它所有账户」

    那样会连单卡账户、存款账户、合法的卡片共享账户一起清掉，金额随之蒸发。
    用户对「账户 23 的 18.70 元」的删除授权**不扩展**成其他银行非零债务的任意清零授权：
    所以带钱的遗留壳默认只报告、不自动删（见 [clean] 里那一步）。
    """
    suffix_param = UNIFIED_ACCOUNT_SUFFIX
    rows = conn.execute(
        "SELECT a.id, a.name, a.accountType, a.institutionCode, a.institutionName, "
        "       IFNULL(b.creditAccountMode, 'PER_CARD') AS bankMode "
        "FROM financial_accounts a "
        "LEFT JOIN banks b ON b.code = a.institutionCode "
        "WHERE a.deletedAt IS NULL "
        "  AND a.accountType = 'CREDIT' "
        "  AND a.institutionName <> '' "
        "  AND a.name = a.institutionName || ? "
        "  AND IFNULL(b.creditAccountMode, 'PER_CARD') <> 'UNIFIED' "
        "  AND NOT EXISTS (SELECT 1 FROM cards c "
        "                  WHERE c.accountId = a.id AND c.deletedAt IS NULL) "
        "  AND NOT EXISTS (SELECT 1 FROM credit_card_statements s "
        "                  WHERE s.accountId = a.id AND s.deletedAt IS NULL) "
        "  AND NOT EXISTS (SELECT 1 FROM loans l "
        "                  WHERE l.accountId = a.id AND l.deletedAt IS NULL) "
        "  AND NOT EXISTS (SELECT 1 FROM investments i "
        "                  WHERE i.accountId = a.id AND i.deletedAt IS NULL) "
        "ORDER BY a.id",
        (suffix_param,),
    ).fetchall()
    out = []
    for r in rows:
        item = row_to_dict(r)
        positions = conn.execute(
            "SELECT positionType, currency, amountMinor FROM account_positions "
            "WHERE accountId = ? AND deletedAt IS NULL "
            "ORDER BY positionType, currency",
            (item["id"],),
        ).fetchall()
        item["positions"] = [row_to_dict(p) for p in positions]
        # 「带钱」= 有任何一条已声明的非零金额。NULL（未知）不算钱也不算 0：
        # 未知余额的壳也不是「空壳」，不能不看就删。
        item["carriesMoney"] = any(p["amountMinor"] for p in item["positions"])
        out.append(item)
    return out


def settled_foreign_debt_positions(conn: sqlite3.Connection) -> list[dict]:
    """**已确认的零外币欠款**：该从当前头寸里消失的行。

    判据（2026-10-05 用户裁定，与 Android `AssetRepository.isSettledForeignDebt` 同源）：

    * `positionType = 'DEBT'`——存款 / 贷款本金 / 投资头寸一概不动；
    * `confirmed = 1`；`amountMinor = 0`（NULL = 未知，**绝不等于 0**）；
    * 币种**不是该账户的本位币**。

    本位币的 0 要保留：它表达「本位币已结清」。外币的 0 则是「这一行已经没意义了」——
    还清之后留着它，授信页会一直显示「未配置授信 · 有 0 欠款」。
    """
    rows = conn.execute(
        "SELECT p.accountId, p.positionType, p.currency, p.amountMinor, p.label, "
        "       a.institutionName, a.baseCurrency "
        "FROM account_positions p "
        "JOIN financial_accounts a ON a.id = p.accountId "
        "WHERE p.deletedAt IS NULL "
        "  AND p.positionType = 'DEBT' "
        "  AND p.confirmed = 1 "
        "  AND p.amountMinor = 0 "
        "  AND UPPER(p.currency) <> UPPER(a.baseCurrency) "
        "ORDER BY p.accountId, p.currency"
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def unified_account_ids(conn: sqlite3.Connection) -> set[int]:
    """**统一账户**的 id 集合。与 Android `unifiedAccountsOf` 同源同判据。

    两条，满足其一：

    * 名下**两张及以上**信用卡（不管银行是什么模式）——多卡共用一个账户；
    * 银行是 `UNIFIED` 模式且名下**至少一张**信用卡。

    后半句的「还有卡」不能省：卡片搬走后被腾空的原账户仍是 `ACTIVE` 且机构是这家
    统一模式银行，少了这个条件它们会全部冒充「统一账户」。

    **不能**写成「信用卡有账户就算统一」：2 代建库时每张信用卡都有自己的账户，
    那样判会把所有按卡管理的账户全算成统一账户——账单归属条、待办提醒、
    资产页三处一起错（用户 2026-10-14 报的张冠李戴）。
    """
    rows = conn.execute(
        "SELECT a.id "
        "FROM financial_accounts a "
        "LEFT JOIN banks b ON b.code = a.institutionCode "
        "WHERE a.deletedAt IS NULL AND a.accountType = 'CREDIT' "
        "AND ("
        "  (SELECT COUNT(*) FROM cards c "
        "    WHERE c.accountId = a.id AND c.deletedAt IS NULL "
        "      AND c.cardType = 'CREDIT') >= 2 "
        "  OR ("
        "    IFNULL(b.creditAccountMode, 'PER_CARD') = 'UNIFIED' "
        "    AND EXISTS (SELECT 1 FROM cards c "
        "                 WHERE c.accountId = a.id AND c.deletedAt IS NULL "
        "                   AND c.cardType = 'CREDIT')"
        "  )"
        ")"
    ).fetchall()
    return {r[0] for r in rows}


def deposit_accounts_named_after_bank(conn: sqlite3.Connection) -> list[dict]:
    """**借记卡账户却叫「XX银行存款账户」**的行。

    用户 2026-10-14 的要求：借记卡账户名与卡片名保持一致。判据刻意收得很窄——
    只认 `accountType = 'DEPOSIT'` 且名字正好是 `"{机构名}存款账户"` 的行：

    * 用户自己改过名的账户（「招行一卡通」「工资卡」）不会被这条规则碰；
    * 信用卡 / 贷款 / 投资账户各有自己的命名规则，与借记卡不是一回事。
    """
    rows = conn.execute(
        "SELECT a.id, a.name, a.institutionName, a.institutionCode, a.baseCurrency "
        "FROM financial_accounts a "
        "WHERE a.deletedAt IS NULL "
        "  AND a.accountType = 'DEPOSIT' "
        "  AND a.institutionName <> '' "
        "  AND a.name = a.institutionName || '存款账户' "
        "ORDER BY a.id"
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def rename_deposit_accounts_to_card_name(conn: sqlite3.Connection) -> list[dict]:
    """把「XX银行存款账户」改名叫**卡片名**，返回改动清单（供归档与报告）。

    名字取自 `card_faces.cardName`（5.0 起卡名在卡面上，不在 `cards` 上）。
    一家银行有多张借记卡时各改各的：同一个账户下挂多张借记卡本就不被支持
    （归属唯一真相是 `cards.accountId`），所以「账户 → 卡」是一对一。
    没有卡面时退回机构名——那也比「XX银行存款账户」更接近用户看到的名字。
    """
    changes: list[dict] = []
    for account in deposit_accounts_named_after_bank(conn):
        # 用下标取值而不是列名：调用方不一定设了 row_factory。
        row = conn.execute(
            "SELECT c.id, f.cardName "
            "FROM cards c LEFT JOIN card_faces f ON f.cardId = c.id "
            "WHERE c.accountId = ? AND c.deletedAt IS NULL "
            "ORDER BY c.id LIMIT 1",
            (account["id"],),
        ).fetchone()
        card_id = row[0] if row else None
        card_name = (row[1] if row else None) or ""
        new_name = card_name.strip() or account["institutionName"]
        if new_name == account["name"]:
            continue
        changes.append({
            "accountId": account["id"],
            "oldName": account["name"],
            "newName": new_name,
            "cardId": card_id,
            "institutionName": account["institutionName"],
        })
    return changes


def repoint_statements_to_unified_account(conn: sqlite3.Connection) -> list[dict]:
    """把账单归属改到**统一账户**上，返回改动清单。

    规则（用户 2026-10-14，与 Android `moveCardStatementsToAccount` 同源）：
    卡片现在属于统一账户，它的账单就该挂在那个账户上。**只往统一账户搬**——
    按卡管理的账户之间不搬，那会改写历史归属（[statement_owner_conflicts] 的口径）。

    写入时的 `accountId` 是快照，正常情况下不该被改写；这条修的是另一种情况：
    统一账户是后来开启/合并的，开启之前记的账单还挂在成员卡自己的账户上。

    只看 `subjectType = 'CARD'`：账户级账单本来就挂在统一账户上，不存在
    「跟着某一张成员卡搬家」这回事。
    """
    unified = unified_account_ids(conn)
    if not unified:
        return []
    placeholders = ",".join("?" for _ in unified)
    rows = conn.execute(
        "SELECT s.id, s.cardId, s.accountId, s.cardNameSnapshot, "
        "       c.accountId AS cardAccountId "
        "FROM credit_card_statements s "
        "JOIN cards c ON c.id = s.cardId "
        "WHERE s.deletedAt IS NULL AND c.deletedAt IS NULL "
        "  AND s.subjectType = 'CARD' "
        "  AND c.accountId IN (" + placeholders + ") "
        "  AND s.accountId IS NOT c.accountId "
        "ORDER BY s.id",
        tuple(sorted(unified)),
    ).fetchall()
    return [row_to_dict(r) for r in rows]


def misplaced_cards(conn: sqlite3.Connection) -> list[dict]:
    """**可疑的**卡片账户归属：卡名逐字等于某个账户的名字，但卡不在那个账户里。

    ## 为什么只报告、绝不自动改

    2026-09-26 先按「自动修正」写，实测**误伤严重**：
    工行的「World奋斗卡统一账户」（id=11）名下有两张同名卡，账户 10 是迁移留下的
    空壳。按「卡名 == 另一个账户名」的规则，这两张成员卡会被从统一账户里拽出来、
    各自塞回一个空壳——**把用户合法的「多卡共享账户」拆散了**。

    **结论：账户归属不能靠名字推断。** 名字相同可能是巧合、可能是统一账户、
    可能是用户自己改过。所以这里只产出「值得看一眼」的清单，改不改由人决定。
    检测结果只进体检报告，不参与 `clean` 的自动步骤。

    ## 判定

    基础条件（前两条必须成立）：
    * 卡名逐字等于另一个账户的名字（不做模糊匹配）；
    * 卡不在那个账户里（否则已经是「对的位置」）。

    第三条放宽过一次，写在下面，因为它直接决定了中国银行那种**成对/成链对调**
    能不能被看出来：

    * **落点账户是空的** → 报（典型：迁 migration 留下的同名空壳）；
    * **落点账户被占着，但占位的那张卡自己也有落点、且那个落点是空的** → 也报。
      实测形状：卡 6「长城万事达金卡数字版」住在账户 7「长城BOC-AI信用卡」名下，
      卡 5「长城BOC-AI信用卡」住在账户 23，账户 8「长城万事达金卡数字版」是空壳。
      正确结果是 卡 6→账户 8、卡 5→账户 7。卡 6 落点本来就空，自然命中；
      **卡 5 的落点账户 7 被卡 6 占着**，只有把「占位卡会不会腾出来」算进去才不漏。

    用户看到成对的 A→B、B→A 就是真·对调；工行那种「落点不是空的、占位卡也不走」
    的多卡共享账户依然不报（`test_misplaced_cards_skips_shared_account_with_other_cards`
    钉住这条）。名字相同一律只是「提醒」，不构成「已经错了」的证据。
    """
    accounts: dict[int, str] = {
        r["id"]: r["name"]
        for r in conn.execute(
            "SELECT id, name FROM financial_accounts WHERE deletedAt IS NULL"
        )
    }
    cards_per_account: dict[int, list[dict]] = {}
    for r in conn.execute(
        "SELECT c.id AS cardId, c.accountId AS accountId, f.cardName AS cardName "
        "FROM cards c JOIN card_faces f ON f.cardId = c.id "
        "WHERE c.deletedAt IS NULL AND f.deletedAt IS NULL "
        "AND f.cardName IS NOT NULL AND f.cardName <> ''"
    ):
        cards_per_account.setdefault(r["accountId"], []).append(
            {"cardId": r["cardId"], "cardName": r["cardName"]}
        )

    name_to_account: dict[str, int] = {}
    ambiguous: set[str] = set()
    for account_id, name in accounts.items():
        if name in name_to_account:
            ambiguous.add(name)
        name_to_account[name] = account_id

    out: list[dict] = []
    rows = [
        {"cardId": r["cardId"], "accountId": r["accountId"], "cardName": r["cardName"]}
        for r in conn.execute(
            "SELECT c.id AS cardId, c.accountId AS accountId, f.cardName AS cardName "
            "FROM cards c JOIN card_faces f ON f.cardId = c.id "
            "WHERE c.deletedAt IS NULL AND f.deletedAt IS NULL "
            "AND f.cardName IS NOT NULL AND f.cardName <> '' "
            "ORDER BY c.id"
        )
    ]
    # 落点独占：目标账户被几张待搬迁的卡争抢。
    #
    # 一个账户只能「接收一张卡」。两张同名的卡都要去同一个账户时，那不是「归属错位」
    # 而是「多卡共享账户」——实测 2026-09-26 用户真实库：工行账户 #11
    # 「World奋斗卡统一账户」名下两张都叫「World奋斗·中国很赞信用卡」，账户 #10 是它的
    # 同名空壳。按名字两张都会去 #10，等于把合法的共享账户拆成「一账户一卡」。
    # 这条判据必须放在**分支之前**：落点是空壳时走的是「直接采信」那条路径，
    # 根本不会去问 [_rearrangement_lands]，所以只在那里挡是挡不住的。
    claimed: dict[int, int] = {}
    for r in rows:
        home = name_to_account.get(r["cardName"])
        if home is not None and home != r["accountId"]:
            claimed[home] = claimed.get(home, 0) + 1

    for r in rows:
        card_name = r["cardName"]
        if card_name in ambiguous:
            continue
        home = name_to_account.get(card_name)
        if home is None or home == r["accountId"]:
            continue
        if claimed.get(home, 0) > 1:
            # 多张同名卡争抢同一个落点 → 是合法的多卡共享账户，不是归属错位。
            continue
        if cards_per_account.get(home):
            # 同名账户不是空的：通常不报，**但「卡在对调/成链」要报**。
            #
            # 中国银行实测就是这个形状：
            #   卡 6「长城万事达金卡数字版」住在账户 7「长城BOC-AI信用卡」名下；
            #   卡 5「长城BOC-AI信用卡」住在账户 23「中国银行个人消费账户」名下；
            #   账户 8「长城万事达金卡数字版」是空壳。
            # 正确结果是 卡 6→账户 8、卡 5→账户 7。
            # 卡 6 的落点账户 8 是空的，本来就会命中；
            # **卡 5 的落点账户 7 被卡 6 占着**，只看「落点是否为空」会漏掉它。
            #
            # 判据：把「卡名 == 某账户名」的卡都当作要搬到那个账户的卡，
            # 检查这个搬迁计划能不能**全部落地**——每一步的落点要么空着，
            # 要么被另一张同样要搬走的卡占着。能落地 = 真对调/真成链，报；
            # 落不下来说明占位卡自己没地方去（工行 World奋斗卡统一账户就是这样），
            # 不报。
            if not _rearrangement_lands(r, rows, name_to_account):
                continue
        out.append({
            "cardId": r["cardId"],
            "cardName": card_name,
            "fromAccount": r["accountId"],
            "fromAccountName": accounts.get(r["accountId"]),
            "otherCardsInAccount": len(cards_per_account.get(r["accountId"], [])),
            "toAccount": home,
            "toAccountName": accounts[home],
        })
    return out


def _misplaced_destinations(conn: sqlite3.Connection) -> set[int]:
    """[misplaced_cards] 指认为「落点」的账户 id 集合。

    `clean` 用它保护这些账户不被当空壳删掉——删了用户就没地方把卡搬回去了。
    """
    return {c["toAccount"] for c in misplaced_cards(conn)}


def _rearrangement_lands(
    probe: dict,
    rows: list[dict],
    name_to_account: dict[str, int],
) -> bool:
    """把「卡名 == 账户名」的卡全部搬回同名账户，这个计划能不能**全部落地**？

    [probe] 是当前要判定的那张卡。判定方式是**迭代排空**：
    反复把「落点已经空出来」的卡搬过去，直到没人能再搬。

    最后看 [probe] 要去的那个账户有没有腾出来。这样：

    * 两张卡对调（A→B 的账户、B→A 的账户）：先有一张的落点空着（空壳）就能
      整链落地，两张都算；
    * 中国银行那种三步链：卡 6 去空壳 8、卡 5 去腾空的 7，也能落地；
    * 工行「World奋斗卡统一账户」（两张同名卡 + 一个空壳账户 10）：
      两张卡都要去账户 10 —— **一个账户接收两张同名卡**不是「归属错位」而是
      「多卡共享账户」，整链不落地 → 不报（见下面的落点独占判据）。

    注意「落点独占」这一条是**必须**的：迭代排空本身只看「落点有没有腾出来」，
    两张卡去同一个空账户时会被判成双双落地。
    """
    # 待搬迁：卡 id → 目标账户。
    pending: dict[int, int] = {}
    card_by_id: dict[int, dict] = {}
    for row in rows:
        card_by_id[row["cardId"]] = row
        target = name_to_account.get(row["cardName"])
        if target is not None and target != row["accountId"]:
            pending[row["cardId"]] = target

    if probe["cardId"] not in pending:
        return False
    probe_target = pending[probe["cardId"]]

    # 一个账户只能「接收一张卡」：两张同名的卡都要去同一个账户时，计划落不了地。
    #
    # 实测（2026-09-26 用户真实库）：工行账户 #11「World奋斗卡统一账户」名下挂着两张
    # 都叫「World奋斗·中国很赞信用卡」的卡，账户 #10 是它的同名空壳。只看「落点是否
    # 为空」的话两张都会被判成「能落地」——而它们**都要去账户 #10**，等于把用户合法的
    # 多卡共享账户拆成「一个账户一张卡」。这正是 [misplaced_cards] KDoc 里说
    # 「绝不能自动改」的那个事故，必须在这里挡住。
    #
    # 判据：落点被 ≥2 张待搬迁卡争抢 → 整链不算落地（宁可漏报，不可误伤）。
    if sum(1 for target in pending.values() if target == probe_target) > 1:
        return False

    # 每张卡现在占着哪个账户；搬迁中会更新。
    occupying: dict[int, int] = {row["cardId"]: row["accountId"] for row in rows}
    moved: set[int] = set()

    changed = True
    while changed:
        changed = False
        for card_id, target in list(pending.items()):
            if card_id in moved:
                continue
            occupants = [
                other for other, acc in occupying.items()
                if acc == target and other not in moved
            ]
            # 落点空着，或占着它的卡也都要搬走 → 现在可以搬。
            if not occupants or all(o in pending for o in occupants):
                occupying[card_id] = target
                moved.add(card_id)
                changed = True

    # 探针必须落地，且目标账户里不再有别的卡（原本占位的都搬走了）。
    still_there = [
        other for other, acc in occupying.items()
        if acc == probe_target and other != probe["cardId"] and other not in moved
    ]
    return occupying.get(probe["cardId"]) == probe_target and not still_there


def _carry_card_positions(
    conn: sqlite3.Connection, from_account: int, to_account: int, now: int
) -> tuple[int, int, int]:
    """卡搬到 [to_account] 时，把它**原账户上的头寸**一起处理掉。

    返回 `(搬走条数, 归档条数, 物理删除条数)`。

    ## 为什么必须做这一步（2026-10-05）

    在此之前 [apply_card_ownership] 只改 `cards.accountId` 和随行账单，**完全没碰头寸**。
    实测后果：1.0 那次转换把中行卡 5 从账户 23 搬到账户 7，卡走了，账户 23 上那条
    18.70 的欠款头寸却留了下来 —— 于是账户 23 变成一个「零张卡、还欠着 18.70」的
    遗留银行级统一账户壳，一直活到本次 1.2 才被清掉。

    规则与 Android 的 `CreditAccountRepository.movePositionsInto` **同源**
    （那里是唯一实现，这里是它的 Python 侧对应物）：

    | 原账户上的头寸 | 目标账户同位置 | 处理 |
    | --- | --- | --- |
    | 有已确认非零金额 | 没有 | **搬过去**（改 `accountId`） |
    | 有已确认非零金额 | 也有 | 保留**目标**的值，原行归档（墓碑） |
    | 0 / 未知 | —— | 归档（墓碑）——目标那份说了算 |
    | 已确认的零外币欠款 | —— | **物理删除**（本来就该消失，不再留墓碑） |

    最后一档与 Android `isSettledForeignDebt` 同一判据：`DEBT` + `confirmed` + `amount = 0`
    + 币种不是账户本位币。
    """
    base_row = conn.execute(
        "SELECT baseCurrency FROM financial_accounts WHERE id = ?", (from_account,)
    ).fetchone()
    base_currency = (base_row[0] if base_row else None) or "CNY"
    rows = conn.execute(
        "SELECT positionType, currency, amountMinor, confirmed FROM account_positions "
        "WHERE accountId = ? AND deletedAt IS NULL ORDER BY positionType, currency",
        (from_account,),
    ).fetchall()
    moved = archived = removed = 0
    for position_type, currency, amount_minor, confirmed in rows:
        existing = conn.execute(
            "SELECT 1 FROM account_positions WHERE accountId = ? AND positionType = ? "
            "AND currency = ? AND deletedAt IS NULL",
            (to_account, position_type, currency),
        ).fetchone()
        has_real_money = amount_minor is not None and amount_minor != 0
        settled_foreign_debt = (
            position_type == "DEBT"
            and bool(confirmed)
            and amount_minor == 0
            and currency.upper() != base_currency.upper()
        )
        if settled_foreign_debt:
            conn.execute(
                "DELETE FROM account_positions WHERE accountId = ? AND positionType = ? "
                "AND currency = ?",
                (from_account, position_type, currency),
            )
            removed += 1
            continue
        if existing is None and has_real_money:
            conn.execute(
                "UPDATE account_positions SET accountId = ?, updatedAt = ? "
                "WHERE accountId = ? AND positionType = ? AND currency = ?",
                (to_account, now, from_account, position_type, currency),
            )
            moved += 1
            continue
        if existing is not None and has_real_money:
            archived += 1
        conn.execute(
            "UPDATE account_positions SET deletedAt = ?, updatedAt = ? "
            "WHERE accountId = ? AND positionType = ? AND currency = ?",
            (now, now, from_account, position_type, currency),
        )
    return moved, archived, removed


def apply_card_ownership(
    conn: sqlite3.Connection, now: int | None = None
) -> list[dict]:
    """把「卡名 == 账户名」的卡搬回同名账户，**并让这张卡自己的账单和头寸跟过去**。

    只动 [misplaced_cards] 认定「能整链落地」的那些卡——那是**可证明的**对调/成链
    （用户真实库：卡 6「长城万事达金卡数字版」→ 账户 8、卡 5「长城BOC-AI信用卡」→ 账户 7），
    不是靠名字猜。两张同名卡争抢同一个落点的形态（工行 World奋斗 那对）已在
    [misplaced_cards] 里排除，这里不会再遇到，所以这一步不会拆散合法的共享账户。

    ## 为什么账单必须跟卡走

    账单页是按 `credit_card_statements.accountId` 分组的：卡搬了、账单没搬，页面就会
    继续把这张卡的钱算在旧账户名下——正是用户 2026-09-26 截图里圈出来的那条
    「统一账户：长城BOC-AI信用卡 ／ 长城万事达金卡数字版 ￥1600」。
    所以搬卡的同时把这**张卡自己的**未删除账单也改挂过去；同一账户里别人的账单不动。
    **只搬 `subjectType = 'CARD'` 的行**：账户级账单的主体是账户，不跟着某一张
    成员卡搬家。

    ## 为什么头寸也必须跟卡走（2026-10-05 补）

    只搬卡不搬钱，旧账户上会留下一条没人认领的欠款——账户随即变成
    「零张卡 + 有欠款」的遗留银行级统一账户壳（中行账户 23 就是这么来的）。
    规则见 [_carry_card_positions]。

    返回每一笔搬迁（含随行的账单行数与头寸数），供报告摊开给用户看。
    """
    stamp = int(time.time() * 1000) if now is None else now
    moves: list[dict] = []
    for card in misplaced_cards(conn):
        from_account = card["fromAccount"]
        positions_moved, positions_archived, positions_removed = _carry_card_positions(
            conn, from_account, card["toAccount"], stamp
        )
        conn.execute(
            "UPDATE cards SET accountId = ?, updatedAt = ? WHERE id = ?",
            (card["toAccount"], stamp, card["cardId"]),
        )
        carried = conn.execute(
            "UPDATE credit_card_statements SET accountId = ?, updatedAt = ? "
            "WHERE cardId = ? AND subjectType = 'CARD' "
            "AND deletedAt IS NULL AND accountId <> ?",
            (card["toAccount"], stamp, card["cardId"], card["toAccount"]),
        ).rowcount
        moves.append({
            **card,
            "statementsMoved": carried,
            "positionsMoved": positions_moved,
            "positionsArchived": positions_archived,
            "positionsRemoved": positions_removed,
        })
    return moves


def inspect(path: str) -> dict:
    """只读体检：不修改任何文件。任何版本的库都能体检（这是判断能不能修的前提）。"""
    if not os.path.exists(path):
        raise DbToolError(f"文件不存在：{path}")
    if not is_sqlite_file(path):
        raise DbToolError(f"不是合法的 SQLite 文件（文件头不匹配）：{path}")
    version = read_user_version(path)
    conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        integrity = conn.execute("PRAGMA integrity_check").fetchone()[0]
        tables = []
        total_tomb = 0
        for t in table_names(conn):
            rows = count_of(conn, t)
            tomb = count_of(conn, t, f"{TOMBSTONE_COLUMN} IS NOT NULL") \
                if has_column(conn, t, TOMBSTONE_COLUMN) else 0
            total_tomb += tomb
            tables.append({"table": t, "rows": rows, "tombstoned": tomb})
        return {
            "path": path,
            "size": os.path.getsize(path),
            "version": version,
            "targetVersion": TARGET_VERSION,
            "usable": version == TARGET_VERSION,
            "integrity": integrity,
            "tables": tables,
            "tombstonedTotal": total_tomb,
            "orphans": [{"where": w, "rows": n} for w, n in _missing_parent_rows(conn)],
            "statementConflicts": statement_owner_conflicts(conn) if version == TARGET_VERSION else [],
            "emptyAccounts": empty_accounts(conn) if version == TARGET_VERSION else [],
            "misplacedCards": misplaced_cards(conn) if version == TARGET_VERSION else [],
            "legacyUnifiedAccounts": legacy_unified_accounts(conn) if version == TARGET_VERSION else [],
            "settledForeignDebt": settled_foreign_debt_positions(conn) if version == TARGET_VERSION else [],
        }
    finally:
        conn.close()


# ------------------------------------------------------------------ 清理

def _copy_source(src: str, dst: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(dst)) or ".", exist_ok=True)
    checkpoint(src)
    shutil.copy2(src, dst)
    for suffix in ("-wal", "-shm"):
        stale = dst + suffix
        if os.path.exists(stale):
            os.remove(stale)


def clean(
    src: str,
    dst: str,
    *,
    fix_statement_owner: bool = True,
    drop_empty_accounts: bool = True,
    fix_card_ownership: bool = False,
) -> dict:
    """在 [dst] 上生成清理后的库；[src] 一个字节都不写。

    返回体检式报告（含每张表删除了多少行），便于把「改了什么」摊给用户看。
    """
    version = read_user_version(src) if is_sqlite_file(src) else None
    if version != TARGET_VERSION:
        raise WrongVersion(_version_message(version))
    _copy_source(src, dst)

    before = inspect(src)
    conn = sqlite3.connect(dst, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    steps: list[dict] = []
    try:
        # ① 先删「挂着墓碑父行的子行」，避免删父行时把它们算进「父表的删除数」里，
        #    也让每一步的删除数可以单独核账。
        for child, key, parent in CHILD_OF:
            if not has_column(conn, child, key) or not has_column(conn, parent, TOMBSTONE_COLUMN):
                continue
            n = conn.execute(
                f"DELETE FROM {child} WHERE {key} IN "
                f"(SELECT id FROM {parent} WHERE {TOMBSTONE_COLUMN} IS NOT NULL)"
            ).rowcount
            if n:
                steps.append({"step": "删除墓碑父行的从属数据", "table": child, "rows": n})

        # ② 物理删除所有墓碑行。新库不再需要「软删留痕」这条旧约定。
        for table in tombstone_tables(conn):
            n = conn.execute(f"DELETE FROM {table} WHERE {TOMBSTONE_COLUMN} IS NOT NULL").rowcount
            if n:
                steps.append({"step": "物理删除墓碑行", "table": table, "rows": n})

        # ③ 孤儿：父行已经没了，子行还留着。
        for child, key, parent in CHILD_OF:
            if not has_column(conn, child, key):
                continue
            n = conn.execute(
                f"DELETE FROM {child} WHERE {key} IS NOT NULL "
                f"AND {key} NOT IN (SELECT id FROM {parent})"
            ).rowcount
            if n:
                steps.append({"step": "删除孤儿数据", "table": child, "rows": n})

        # ④ 认领不上的投资 / 贷款账户（2026-09-26 修）：条款行早就换了账户，
        #    旧账户连同它头上的本金头寸还留着 —— 资产页按账户汇总头寸，
        #    同一笔钱于是被算两遍。判定与来由见 [orphan_asset_accounts]。
        #
        # 放在这里（墓碑与孤儿之后、改归属之前）：墓碑行要先清掉，
        # 否则「已删除的条款行」会被当成认领者而漏判。
        orphans = orphan_asset_accounts(conn)
        if orphans:
            account_ids = sorted({o["id"] for o in orphans})
            removed_positions = 0
            for account_id in account_ids:
                removed_positions += conn.execute(
                    "DELETE FROM account_positions WHERE accountId = ?", (account_id,)
                ).rowcount
                conn.execute("DELETE FROM financial_accounts WHERE id = ?", (account_id,))
            steps.append({
                "step": "删除没人认领的投资/贷款账户（会重复计入资产）",
                "table": "financial_accounts",
                "rows": len(account_ids),
                "ids": account_ids,
                "positions": removed_positions,
            })

        # ④a 已确认的零外币欠款：这一行已经没有意义了，直接从当前头寸里移除
        #     （2026-10-05 用户裁定）。判据与 Android `AssetRepository.isSettledForeignDebt`
        #     同源，见 [settled_foreign_debt_positions]。
        #
        # 放在搬卡之前：搬卡时 [_carry_card_positions] 会用同一条规则决定
        # 「这条头寸搬走、归档还是直接删」，先把该消失的删掉，它就不会被搬来搬去。
        settled_debt = settled_foreign_debt_positions(conn)
        if settled_debt:
            removed_settled = 0
            for row in settled_debt:
                removed_settled += conn.execute(
                    "DELETE FROM account_positions "
                    "WHERE accountId = ? AND positionType = ? AND currency = ?",
                    (row["accountId"], row["positionType"], row["currency"]),
                ).rowcount
            steps.append({
                "step": "移除已确认的零外币欠款头寸（还清后不该留一行 0）",
                "table": "account_positions",
                "rows": removed_settled,
                "details": [
                    {"accountId": r["accountId"], "currency": r["currency"]} for r in settled_debt
                ],
            })

        # ⑤ 卡片归属（**可选**，`--fix-card-ownership`）：把能整链落地的对调/成链搬正。
        #
        # 默认**关**：改卡片归属是语义动作，不是「清理垃圾」，而且不能靠名字推断
        # （见 [misplaced_cards] 的事故）。只有调用方明确要求时才做。
        # 能进这一步的只有 [misplaced_cards] 认定「整链落地」的卡，即**可证明的**
        # 对调/成链，两张同名卡争抢同一落点的那种已经在那边被排除。
        #
        # 必须排在下面「账单归属」那一步**之前**：先搬卡、再让账单收敛，
        # 账单才会跟着卡走到新账户（这正是用户要的「账单跟卡走」）。
        ownership_moves: list[dict] = []
        if fix_card_ownership:
            ownership_moves = apply_card_ownership(conn)
            if ownership_moves:
                steps.append({
                    "step": "修正卡片归属（对调/成链，账单跟卡走）",
                    "table": "cards",
                    "rows": len(ownership_moves),
                    "moves": ownership_moves,
                })
            # 搬卡会顺手归档原账户上那些「0 / 未知 / 目标已有」的头寸（墓碑）。
            # 上面的 ② 已经跑过，这里产生的墓碑必须再清一次，
            # 否则产物会破掉「输出库没有墓碑」这条约定。
            stragglers = conn.execute(
                "DELETE FROM account_positions WHERE deletedAt IS NOT NULL"
            ).rowcount
            if stragglers:
                steps.append({
                    "step": "物理删除搬卡时归档的头寸（保持产物无墓碑）",
                    "table": "account_positions",
                    "rows": stragglers,
                })

        # ⑥ 账单归属要与出账那张卡当前的账户一致（修 2026-09 的归属漂移）。
        #
        # 这一步是「账单跟卡走」的**兜底**：上面 ④ 搬卡时已经把它自己的账单带走了，
        # 这里再整体扫一遍，收拾掉与「出账那张卡的当前账户」不一致的其它残留。
        # 注意它**只修账单**：卡片该放哪个账户不靠名字推断，只有显式开了
        # `--fix-card-ownership` 才由 ④ 搬（理由见 [misplaced_cards] 的事故）。
        #
        # `conflicts` 只含 `subjectType = 'CARD'` 的行（见 [statement_owner_conflicts]）：
        # 账户级账单的主体是账户，不该被某一张成员卡现在的归属改写。
        conflicts = statement_owner_conflicts(conn)
        fixed = 0
        if fix_statement_owner:
            for row in conflicts:
                if row["cardAccountId"] is None:
                    continue
                conn.execute(
                    "UPDATE credit_card_statements SET accountId = ? WHERE id = ?",
                    (row["cardAccountId"], row["id"]),
                )
                fixed += 1
        if conflicts:
            steps.append({"step": "修正账单归属", "table": "credit_card_statements", "rows": fixed})

        # ⑦ 空壳账户：没有卡、没有头寸、没有账单，界面上永远看不见。
        #
        # **例外：被「可疑的卡片归属」指认为落点的账户不能删。**
        # 实测（2026-09-26 用户真实库）：账户 #8「长城万事达金卡数字版」是空壳，
        # 卡 #6「长城万事达金卡数字版」正该搬进去。若先把它当空壳删掉，
        # 用户拿到清理后的库就**没有地方可以搬**了 —— 修复窗口被工具自己关上了。
        # 所以这里先取一份「落点账户」快照，把它们从空壳名单里摘出去。
        # 落点判断用的是**当前**（删壳前）的形状，见 _rearrangement_lands。
        # 开了 `--fix-card-ownership` 时这些落点已经被卡占上，自然不在空壳名单里。
        destinations_before = _misplaced_destinations(conn)
        shells = [a for a in empty_accounts(conn) if a["id"] not in destinations_before]
        kept_for_move = [
            a for a in empty_accounts(conn) if a["id"] in destinations_before
        ]
        dropped = 0
        if drop_empty_accounts:
            for account in shells:
                conn.execute("DELETE FROM financial_accounts WHERE id = ?", (account["id"],))
                dropped += 1
        if shells:
            steps.append({"step": "删除空壳账户", "table": "financial_accounts", "rows": dropped})
        if kept_for_move:
            steps.append({
                "step": "保留空壳账户（是卡片归属的落点，删了就没地方搬）",
                "table": "financial_accounts",
                "rows": len(kept_for_move),
                "ids": [a["id"] for a in kept_for_move],
            })

        # ⑧ 可疑的卡片归属：**只报告、不改**（理由见 misplaced_cards 的 KDoc）。
        # 开了 `--fix-card-ownership` 时这里通常已经是空的——该搬的都搬完了；
        # 还剩下的就是工具**故意不碰**的形态（多卡共享账户、名字有歧义）。
        misplaced = misplaced_cards(conn)

        # ⑨ 遗留的银行级统一账户：**只报告、不自动删**。
        #
        # 不带金额的壳在上面的 ⑦ 已经当空壳删掉了（判据相同，见 legacy_unified_accounts）；
        # 能留到这里的都是**带非零金额**的：删掉等于把一笔真实负债清零。
        # 用户对「账户 23 的 18.70 元」的删除授权不扩展成其他银行的任意清零授权，
        # 所以这一档只列出来交给人决定（或走 tools/prepare_import_db.py 显式授权）。
        legacy_left = legacy_unified_accounts(conn)

        conn.execute("PRAGMA foreign_key_check").fetchall()
        conn.execute(f"PRAGMA user_version = {TARGET_VERSION}")
        conn.execute("VACUUM")
    finally:
        conn.close()

    after = inspect(dst)
    return {
        "source": os.path.abspath(src),
        "output": os.path.abspath(dst),
        "steps": steps,
        "statementConflicts": conflicts,
        "emptyAccounts": shells,
        "orphanAssetAccounts": orphans,
        "misplacedCards": misplaced,
        "ownershipMoves": ownership_moves,
        "legacyUnifiedAccounts": legacy_left,
        "settledForeignDebt": settled_debt,
        "before": before,
        "after": after,
    }


def export(src: str, dst: str) -> dict:
    """原样留存一份副本——版本不对、暂时没法清理时，先把原件抢救出来。"""
    _copy_source(src, dst)
    version = read_user_version(dst)
    return {"source": os.path.abspath(src), "output": os.path.abspath(dst), "version": version}


def _version_message(version: int | None) -> str:
    if version is None:
        return "这个文件不是 SQLite 数据库，无法处理。请确认选的是 .db 文件。"
    return (
        f"数据库版本为 {version}，而 CardWallet 只认 {TARGET_VERSION}。"
        f"它不会被自动改写——请到手机端导出新备份；"
        f"若手上只有 1 代的库，先用 tools/convert_to_cardwallet2.py 转一次。"
    )


def convert(src: str, dst: str, converter: str | None = None) -> dict:
    """把 1 代的库转成可直接导入的 2 代库。

    转发仓库里的 `tools/convert_to_cardwallet2.py`（那里面有早就验证过的一次性
    转换口径，不去复制它，也不在这里重写一遍）。转换后再走一遍 [clean]，
    产出的库直接满足「版本正确 + 没有墓碑 + 没有空壳」。
    """
    version = read_user_version(src)
    if version == TARGET_VERSION:
        return clean(src, dst)
    script = converter or find_converter()
    if not script:
        raise WrongVersion(
            _version_message(version) + "（本机没有找到一次性转换脚本 tools/convert_to_cardwallet2.py）"
        )
    import runpy  # 局部变量导入：只有真的要转 1 代库时才付这份代价
    import sys

    # 注意 `convert_to_cardwallet2.py` 只认 `--out-dir` + `--out-name`：
    # 传 `--out` 会被 argparse 当成「有歧义的缩写」直接报错退出——
    # 而这条命令正是恢复页给用户看的那句话，写错等于把唯一的退路堵死。
    staging = os.path.abspath(dst + ".converted")
    argv = [
        "convert_to_cardwallet2",
        "--source", os.path.abspath(src),
        "--out-dir", os.path.dirname(staging),
        "--out-name", os.path.basename(staging),
    ]
    saved = sys.argv
    sys.argv = argv
    try:
        runpy.run_path(script, run_name="__main__")
    except SystemExit as exit:
        # 转换脚本以 `sys.exit(main())` 收尾——这个 SystemExit 会**穿透** runpy 一路
        # 飞出本函数，于是下面那句 clean(...) 永远不执行：`-o` 指定的产物不见踪影，
        # 只剩一个 `.converted` 中间文件，墓碑与空壳也就原样留给用户。
        if exit.code not in (0, None):
            raise RuntimeError(f"转换脚本异常退出（code={exit.code}）")
    finally:
        sys.argv = saved
    report = clean(staging, dst)
    os.remove(staging)
    report["convertedFrom"] = version
    return report


def find_converter() -> str | None:
    """向上找仓库里的 1 代转换脚本（发布包里没有它——那时只能给提示）。"""
    candidates = [
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "tools"),
        os.path.join(os.getcwd(), "tools"),
        os.path.join(os.getcwd(), "..", "tools"),
    ]
    for base in candidates:
        path = os.path.normpath(os.path.join(base, "convert_to_cardwallet2.py"))
        if os.path.exists(path):
            return path
    return None


# ------------------------------------------------------------------ 报告

def render_inspection(report: dict) -> str:
    lines = [
        f"文件：{report['path']}",
        f"体积：{report['size']:,} 字节",
        f"版本：user_version = {report['version']}（本端要求 {report['targetVersion']}）"
        + ("" if report["usable"] else "  ← 版本不符，不能清理"),
        f"完整性：{report['integrity']}",
        f"墓碑行合计：{report['tombstonedTotal']}",
        "",
        "逐表行数（墓碑列 = deletedAt 非空）：",
    ]
    for row in report["tables"]:
        if row["rows"] or row["tombstoned"]:
            lines.append(f"  {row['table']:<36} {row['rows']:>6} 行   墓碑 {row['tombstoned']:>4}")
    if report["orphans"]:
        lines.append("")
        lines.append("孤儿数据（父行已不存在）：")
        for item in report["orphans"]:
            lines.append(f"  {item['where']}  {item['rows']} 行")
    if report["statementConflicts"]:
        lines.append("")
        lines.append("账单归属与出账卡所属账户不一致：")
        for c in report["statementConflicts"]:
            lines.append(
                f"  账单#{c['id']} 《{c['cardNameSnapshot']}·尾号{c['cardTailSnapshot']}》"
                f" 现在记在账户#{c['accountId']}，它那张卡在账户#{c['cardAccountId']}"
                f"（{c['accountName']}）"
            )
    if report["emptyAccounts"]:
        lines.append("")
        lines.append("空壳账户（没有卡、头寸、账单、贷款、理财）：")
        for a in report["emptyAccounts"]:
            lines.append(f"  #{a['id']} {a['institutionName']} · {a['name']}（{a['accountType']}）")
    if report.get("legacyUnifiedAccounts"):
        lines.append("")
        lines.append("遗留的银行级统一账户（银行已非统一结算模式，却还留着「XX个人消费账户」壳）：")
        for a in report["legacyUnifiedAccounts"]:
            money = "带金额，需人工决定" if a["carriesMoney"] else "无金额"
            lines.append(
                f"  #{a['id']} {a['institutionName']} · {a['name']}（{money}）"
                f"，头寸 {a['positions']}"
            )
        lines.append("  ↑ 不带金额的壳由 `clean` 直接删除（等同空壳账户）；")
        lines.append("    带金额的壳**只报告**——删掉等于把一笔真实负债清零，必须由人决定。")
    if report.get("settledForeignDebt"):
        lines.append("")
        lines.append("已确认的零外币欠款头寸（该从当前头寸里消失）：")
        for p in report["settledForeignDebt"]:
            lines.append(
                f"  账户#{p['accountId']} {p['institutionName']} "
                f"{p['currency']}（本位币 {p['baseCurrency']}）"
            )
    return "\n".join(lines)


def render_clean(report: dict) -> str:
    before_total = {t["table"]: t for t in report["before"]["tables"]}
    after_total = {t["table"]: t for t in report["after"]["tables"]}
    lines = [
        f"源文件：{report['source']}",
        f"产物：{report['output']}（{report['after']['size']:,} 字节，"
        f"原 {report['before']['size']:,} 字节）",
        f"版本：user_version = {report['after']['version']} · 完整性 {report['after']['integrity']}",
        "",
        "清理动作：",
    ]
    if not report["steps"]:
        lines.append("  （没有需要清理的内容）")
    for step in report["steps"]:
        lines.append(f"  {step['step']}：{step['table']} {step['rows']} 行")
    lines.append("")
    lines.append("前后行数对比：")
    for table, row in before_total.items():
        after = after_total.get(table, {"rows": 0, "tombstoned": 0})
        if row["rows"] or after["rows"]:
            flag = "" if row["rows"] == after["rows"] else "  ← 变化"
            lines.append(f"  {table:<36} {row['rows']:>6} → {after['rows']:>6}{flag}")
    if report["statementConflicts"]:
        lines.append("")
        lines.append("账单归属修正：")
        for c in report["statementConflicts"]:
            lines.append(
                f"  #{c['id']} 《{c['cardNameSnapshot']}·尾号{c['cardTailSnapshot']}》"
                f" 账户#{c['accountId']} → #{c['cardAccountId']}（{c['accountName']}）"
            )
    if report.get("ownershipMoves"):
        lines.append("")
        lines.append("修正的卡片归属（账单与头寸跟卡走）：")
        for m in report["ownershipMoves"]:
            lines.append(
                f"  卡#{m['cardId']}《{m['cardName']}》"
                f" 账户#{m['fromAccount']}（{m['fromAccountName']}）"
                f" → 账户#{m['toAccount']}（{m['toAccountName']}）"
                f"，随行账单 {m['statementsMoved']} 条"
                f"，头寸搬走 {m.get('positionsMoved', 0)} / 归档 {m.get('positionsArchived', 0)}"
                f" / 清零外币移除 {m.get('positionsRemoved', 0)}"
            )
    if report.get("legacyUnifiedAccounts"):
        lines.append("")
        lines.append("⚠️ 遗留的银行级统一账户（带金额，未自动删除，需要你决定）：")
        for a in report["legacyUnifiedAccounts"]:
            lines.append(
                f"  账户#{a['id']} {a['institutionName']} · {a['name']}：{a['positions']}"
            )
        lines.append("  这些是「银行已经不是统一结算模式、却还留着 XX个人消费账户 壳」的账户。")
        lines.append("  它们多半是历次搬卡留下的残留（旧账户上的头寸没人认领）。")
        lines.append("  删掉会一并丢掉上面的金额，所以工具不代删；请在应用里核对后处理。")
    if report.get("misplacedCards"):
        lines.append("")
        lines.append("可疑的卡片归属（只报告，未改动）：")
        for s in report["misplacedCards"]:
            lines.append(
                f"  卡#{s['cardId']}《{s['cardName']}》"
                f" 现在账户#{s['fromAccount']}（{s['fromAccountName']}）"
                f" → 建议账户#{s['toAccount']}（{s['toAccountName']}）"
            )
        lines.append("  ↑ 这里只是「值得看一眼」，名字相同未必是错：")
        lines.append("    · 多卡共享账户（比如工行 World奋斗卡统一账户）是**正常**形态，不要拆；")
        lines.append("    · 「A→B、B→A」成对出现时，是真·两张卡归属对调。")
        lines.append("    要工具代改就加 `--fix-card-ownership`；否则请到「我的 → 账户管理」逐张核对后手动调整。")
    if report.get("orphanAssetAccounts"):
        lines.append("")
        lines.append("删除的「没人认领的投资/贷款账户」（它们的金额本来被重复计入资产）：")
        for o in report["orphanAssetAccounts"]:
            amount = "未知" if o["amountMinor"] is None else f"{o['amountMinor'] / 100:.2f}"
            lines.append(
                f"  账户#{o['id']} {o['institutionName']} · {o['name']}（{o['accountType']}）"
                f" {o['positionType']} {o['currency']} {amount}"
            )
    if report["emptyAccounts"]:
        lines.append("")
        lines.append("删除的空壳账户：")
        for a in report["emptyAccounts"]:
            lines.append(f"  #{a['id']} {a['institutionName']} · {a['name']}")
    return "\n".join(lines)


# ------------------------------------------------------------------ 命令行

USAGE = """用法：
  python tools/cardwallet_db.py inspect <db>               只读体检
  python tools/cardwallet_db.py clean <db> -o <out.db>     生成清理后的库（源库不动）
  python tools/cardwallet_db.py export <db> -o <out.db>    版本不符时先把原件留档
  python tools/cardwallet_db.py convert <db> -o <out.db>   1 代库 → 可直接导入的 2 代库

可选参数：
  --json <path>       同时把报告写成 JSON
  --keep-empty-accounts     保留空壳账户（默认删除）
  --no-fix-statement-owner  不修账单归属与出账卡所属账户不一致的行
  --fix-card-ownership      把**可证明的**卡片归属对调/成链搬正（账单跟卡走）。
                            默认不做：改归属是语义动作，且不能靠名字猜。
"""


def run(argv: list[str]) -> int:
    if not argv or argv[0] in ("-h", "--help"):
        print(USAGE)
        return 0
    command, rest = argv[0], argv[1:]
    if command not in ("inspect", "clean", "export", "convert"):
        print(f"未知命令：{command}\n\n{USAGE}")
        return 2

    source = None
    out = None
    json_path = None
    keep_empty = False
    fix_owner = True
    fix_ownership = False
    index = 0
    while index < len(rest):
        arg = rest[index]
        if arg in ("-o", "--out") and index + 1 < len(rest):
            out = rest[index + 1]
            index += 2
        elif arg == "--json" and index + 1 < len(rest):
            json_path = rest[index + 1]
            index += 2
        elif arg == "--keep-empty-accounts":
            keep_empty = True
            index += 1
        elif arg == "--no-fix-statement-owner":
            fix_owner = False
            index += 1
        elif arg == "--fix-card-ownership":
            fix_ownership = True
            index += 1
        elif source is None:
            source = arg
            index += 1
        else:
            print(f"多余的参数：{arg}\n\n{USAGE}")
            return 2
    if source is None:
        print(f"缺少数据库路径。\n\n{USAGE}")
        return 2

    try:
        if command == "inspect":
            report = inspect(source)
            print(render_inspection(report))
        elif command == "export":
            out = out or default_output(source, "export")
            report = export(source, out)
            print(f"已留档：{report['output']}（user_version = {report['version']}）")
        elif command == "clean":
            out = out or default_output(source, "clean")
            report = clean(source, out, fix_statement_owner=fix_owner,
                           drop_empty_accounts=not keep_empty,
                           fix_card_ownership=fix_ownership)
            print(render_clean(report))
        else:
            out = out or default_output(source, "converted")
            report = convert(source, out)
            print(render_clean(report))
    except DbToolError as error:
        print(f"✗ {error}")
        return 1

    if json_path:
        with open(json_path, "w", encoding="utf-8") as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2)
        print(f"\n明细报告：{json_path}")
    return 0


def default_output(source: str, tag: str) -> str:
    base = os.path.basename(source).rsplit(".", 1)[0]
    stamp = time.strftime("%Y%m%d-%H%M%S")
    return os.path.abspath(f"{base}-{tag}-{stamp}.db")
