"""免年费规则：结构化字段与旧文本的展示口径。

背景：早期版本的免年费条件只有一个自由文本 `feeWaiverCondition`。后来加了四个
可计算字段（周期起始月 / 消费金额门槛 / 刷卡次数门槛 / 两者是「且」还是「或」），
但**旧文本一个字都不删**——用户当年手写的说明里通常带着结构化字段表达不了的信息。

这个文件守住两件事：
1. 什么都没填的旧库 row 读到模型上是确定的默认值；
2. 五个典型规则组合（含「只剩旧文本」那种）拼出来的文案是确定的。

「迁移给 NULL 列填默认值」那一类断言随旧迁移链一起删掉了：CardWallet 里这些列
一建表就有 DEFAULT，没有需要 supervise 的升级过程。
"""
from __future__ import annotations

from decimal import Decimal

import pytest

from cardwallet_pc.domain.models import (
    ANNUAL_FEE_OPERATOR_AND,
    ANNUAL_FEE_OPERATOR_OR,
    Card,
)

from .conftest import build_current_db

LEGACY_TEXT = "刷满6次免次年年费（限新户）"


def test_年费金额按本位币的最小货币单位换算(tmp_path):
    """库里的 `annualFeeMinor` 是最小货币单位整数，模型上必须是主单位 Decimal。

    `NULL` 是「未知」（例如用户没填年费），不能退化成 0——0 会被界面显示成
    「免年费」，与真实情况相反。
    """
    conn = build_current_db(str(tmp_path / "annual_fee.db"))
    try:
        conn.execute(
            "INSERT INTO cards (institution, cardType, baseCurrency,"
            " annualFeeMinor, annualFeeSpendThresholdMinor, feeWaiverCondition,"
            " lifecycleStatus, sortOrder, createdAt, updatedAt)"
            " VALUES (?,?,?,?,?,?,?,?,?,?)",
            ("招商银行", "CREDIT", "CNY", 360000, 500000, LEGACY_TEXT,
             "ACTIVE", 0, 1000, 1000),
        )
        conn.execute(
            "INSERT INTO cards (institution, cardType, baseCurrency,"
            " lifecycleStatus, sortOrder, createdAt, updatedAt)"
            " VALUES (?,?,?,?,?,?,?)",
            ("中国银行", "CREDIT", "JPY", "ACTIVE", 0, 1000, 1000),
        )
        rows = conn.execute("SELECT * FROM cards ORDER BY id").fetchall()

        card = Card.from_row(rows[0])
        assert card.annualFee == Decimal("3600.00")
        assert card.annualFeeSpendThreshold == Decimal("5000.00")
        assert card.feeWaiverCondition == LEGACY_TEXT

        bare = Card.from_row(rows[1])
        assert bare.annualFee is None, "没填年费应为未知，不能是 0"
        assert bare.annualFeeSpendThreshold is None
        assert bare.annualFeeCycleStartMonth == 1
        assert bare.annualFeeWaiverOperator == ANNUAL_FEE_OPERATOR_AND
        assert bare.annual_fee_waiver_text == ""
        assert bare.has_structured_waiver is False
    finally:
        conn.close()


def test_日元年费不按两位小数换算(tmp_path):
    """JPY 的最小单位就是 1 元：5000 → ¥5,000 而不是 ¥50。"""
    conn = build_current_db(str(tmp_path / "annual_fee_jpy.db"))
    try:
        conn.execute(
            "INSERT INTO cards (institution, cardType, baseCurrency,"
            " annualFeeMinor, lifecycleStatus, sortOrder, createdAt, updatedAt)"
            " VALUES (?,?,?,?,?,?,?,?)",
            ("三菱UFJ", "CREDIT", "JPY", 5000, "ACTIVE", 0, 1000, 1000),
        )
        card = Card.from_row(conn.execute("SELECT * FROM cards").fetchone())
        assert card.annualFee == Decimal("5000")
    finally:
        conn.close()


# --------------------------------------------------------------- 展示口径
#
# 五个组合就是需求里点名要覆盖的那五条。
@pytest.mark.parametrize(
    "spend, count, operator, cycle, legacy, expected",
    [
        # 1. 消费满 5000 且 刷 10 次
        (Decimal("5000"), 10, ANNUAL_FEE_OPERATOR_AND, 1, None,
         "消费满¥5,000.00 且 刷10次（1月起算）"),
        # 2. 消费满 1000 或 刷 10 次
        (Decimal("1000"), 10, ANNUAL_FEE_OPERATOR_OR, 1, None,
         "消费满¥1,000.00 或 刷10次（1月起算）"),
        # 3. 仅金额条件
        (Decimal("5000"), None, ANNUAL_FEE_OPERATOR_AND, 1, None,
         "消费满¥5,000.00（1月起算）"),
        # 4. 仅次数条件
        (None, 10, ANNUAL_FEE_OPERATOR_AND, 1, None,
         "刷10次（1月起算）"),
        # 5. 没有结构化门槛 ⇒ 退回旧文本（一字不改）
        (None, None, ANNUAL_FEE_OPERATOR_AND, 1, LEGACY_TEXT,
         LEGACY_TEXT),
        # 年费周期不是 1 月时，起始月要跟着变——不然用户会以为提醒算错了
        (Decimal("2000"), None, ANNUAL_FEE_OPERATOR_AND, 7, None,
         "消费满¥2,000.00（7月起算）"),
        # 两个都没有 ⇒ 空串，由调用方决定显示什么
        (None, None, ANNUAL_FEE_OPERATOR_AND, 1, None, ""),
    ],
)
def test_免年费文案(spend, count, operator, cycle, legacy, expected):
    card = Card(
        annualFeeSpendThreshold=spend,
        annualFeeTransactionThreshold=count,
        annualFeeWaiverOperator=operator,
        annualFeeCycleStartMonth=cycle,
        feeWaiverCondition=legacy,
    )
    assert card.annual_fee_waiver_text == expected


def test_有门槛时才算结构化规则():
    """界面靠这个开关选标签：「免年费」（算得出来）vs「免年费条件」（只是句说明）。"""
    assert Card(annualFeeSpendThreshold=Decimal("1")).has_structured_waiver is True
    assert Card(annualFeeTransactionThreshold=1).has_structured_waiver is True
    assert Card(feeWaiverCondition=LEGACY_TEXT).has_structured_waiver is False
