"""PC 端「什么算统一账户」必须与 Android 同口径。

背景：每张在用信用卡都有自己的结算账户。于是任何「查到在用账户就当作统一
账户」的写法都会失真——按卡管理的卡会在详情页显示成「归属：xx」，账单日/还款日
也被账户顶替掉。Android 侧的对应守卫在 `FxRepaymentGuardTest`（Kotlin），
这边的这条守住 Python 镜像。
"""
from __future__ import annotations

import pytest

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data.repositories import Repository
from cardwallet_pc.domain.models import Card

from .conftest import build_current_db


def _make_conn(tmp_path, name="unified.db"):
    return dbmod.connect(str(tmp_path / name))


def _conn(obj):
    """种子函数既能收 Repository 也能收裸连接。"""
    return getattr(obj, "conn", obj)


def _seed_bank(repo, code="CMB", display="招商银行", mode="PER_CARD"):
    conn = _conn(repo)
    conn.execute(
        "INSERT INTO banks (code, displayName, horizontalLogoSvg, smallLogoSvg,"
        " brandColor, creditAccountMode, createdAt, updatedAt)"
        " VALUES (?,?,?,?,?,?,?,?)",
        (code, display, "<svg/>", "<svg/>", "#C7000B", mode, 1000, 1000),
    )


def _seed_card(repo, card_id, name, institution="招商银行",
               card_type="CREDIT", account_id=None):
    """种一张卡。

    5.0 起「逻辑卡」与「实体卡面」分成两张表：`cards` 只剩账务，卡号 / 卡名 /
    卡组织在 `card_faces` 上。造卡必须**两张表一起写**，否则 `card.cardName`
    会静默变空串——界面不会报错，只会把卡名显示没。
    """
    conn = _conn(repo)
    conn.execute(
        "INSERT INTO cards (id, institution, cardType, baseCurrency,"
        " lifecycleStatus, sortOrder, createdAt, updatedAt, accountId)"
        " VALUES (?,?,?,?,?,?,?,?,?)",
        (card_id, institution, card_type, "CNY", "ACTIVE", card_id, 1000, 1000,
         account_id),
    )
    conn.execute(
        "INSERT INTO card_faces (cardId, cardNumber, cardName, cardOrganization,"
        " cardFaceType, isSupplementary, sortOrder, createdAt, updatedAt)"
        " VALUES (?,?,?,?,?,?,?,?,?)",
        (card_id, f"6225880{card_id:08d}", name, "UNIONPAY", "SOLID", 0, 0, 1000, 1000),
    )


def _seed_account(repo, account_id, name, bank_code="CMB", status="ACTIVE"):
    conn = _conn(repo)
    conn.execute(
        "INSERT INTO financial_accounts (id, institutionCode, institutionName, name,"
        " accountType, baseCurrency, status, createdAt, updatedAt)"
        " VALUES (?,?,'招商银行',?,'CREDIT','CNY',?,?,?)",
        (account_id, bank_code, name, status, 1000, 1000),
    )


@pytest.fixture()
def repo(tmp_path):
    """一份已经是当前版本的空库 + Repository（测试要的是仓库，不是裸连接）。"""
    path = str(tmp_path / "unified.db")
    conn = build_current_db(path)
    try:
        yield Repository(conn)
    finally:
        conn.close()


def test_single_card_own_account_is_not_a_unified_account(repo):
    """一张卡独占一个账户 = 按卡管理，不能显示成「归属」。

    每张信用卡都有自己的账户，这正是这个判定最容易踩的坑。
    """
    _seed_bank(repo)
    _seed_account(repo, 1, "车主卡")
    _seed_card(repo, 1, "车主卡", account_id=1)

    assert repo.card(1).accountId == 1
    assert repo.account_of_card(1) is None, "单卡自有账户不应被当成统一账户"


def test_two_cards_sharing_one_account_is_unified(repo):
    """两张卡指向同一个账户 = 多卡合一，必须显示归属。"""
    _seed_bank(repo)
    _seed_account(repo, 1, "招商银行个人消费账户")
    _seed_card(repo, 1, "经典白金卡", account_id=1)
    _seed_card(repo, 2, "全币种国际卡", account_id=1)

    account = repo.account_of_card(1)
    assert account is not None and account.id == 1
    assert repo.account_of_card(2) is not None


def test_bank_unified_mode_with_one_card_still_counts(repo):
    """该行开了统一模式、当前只有一张卡在位：仍然算归属（成员的加入由 Android 负责）。"""
    _seed_bank(repo, mode="UNIFIED")
    _seed_account(repo, 1, "招商银行个人消费账户")
    _seed_card(repo, 1, "经典白金卡", account_id=1)

    assert repo.account_of_card(1) is not None


def test_empty_account_is_not_a_unified_account(repo):
    """统一模式下被摘空的单卡账户不能再冒充结算主体。

    对应 Android `enable()` 最后那一句「该行其余在用账户降级为历史」。
    """
    _seed_bank(repo, mode="UNIFIED")
    _seed_account(repo, 1, "招商银行个人消费账户")
    _seed_account(repo, 2, "车主卡")
    _seed_card(repo, 1, "经典白金卡", account_id=1)

    assert repo.account_of_card(1).id == 1
    assert [c.cardName for c in repo.cards()] == ["经典白金卡"]


def test_debit_card_never_has_ownership(repo):
    _seed_bank(repo)
    _seed_card(repo, 1, "一卡通", card_type="DEBIT")
    assert repo.account_of_card(1) is None


def test_card_model_exposes_account_id(tmp_path):
    """`Card` 要读出 `accountId`：它是卡片归属的唯一真相。"""
    path = str(tmp_path / "model.db")
    conn = build_current_db(path)
    try:
        _seed_bank(conn)
        _seed_account(conn, 42, "车主卡")
        _seed_card(conn, 1, "车主卡", account_id=42)
        card = conn.execute("SELECT * FROM cards WHERE id=1").fetchone()
        model = Card.from_row(card)
        assert model.accountId == 42
    finally:
        conn.close()


# ---------------------------------------------------------------- 账单主体文案


class _StubStatement:
    """只带账单主体文案要用的几个字段。

    v3 起账单主体由 `subjectType` 显式决定：`ACCOUNT` 是账户级（`cardId` 只是
    出账卡留痕），`CARD` 才是按卡管理。
    """

    def __init__(self, card_id, account_id=0, card_name="", institution="", tail="",
                 subject_type="CARD"):
        self.id = 1
        self.cardId = card_id
        self.accountId = account_id
        self.subjectType = subject_type
        self.cardNameSnapshot = card_name
        self.institutionSnapshot = institution
        self.cardTailSnapshot = tail

    @property
    def is_account_level(self) -> bool:
        return self.subjectType == "ACCOUNT"


class _OwnerTextPage:
    """把 StatementsPage._owner_text 借出来用：它只依赖 self.repo。

    不构造整个页面（要 QApplication、要一整套控件），只借那一个方法。
    """

    def __init__(self, repo):
        self.repo = repo

    @staticmethod
    def _bind():
        from cardwallet_pc.ui.pages.statements import StatementsPage

        _OwnerTextPage._owner_text = StatementsPage._owner_text
        return _OwnerTextPage


def test_owner_text_prefers_unified_account_name(repo):
    """账户级（`subjectType='ACCOUNT'`）账单的主体是账户名，不是成员卡的卡名。"""
    page = _OwnerTextPage._bind()(repo)
    _seed_bank(repo)
    _seed_account(repo, 1, "中国银行个人消费账户")
    _seed_card(repo, 1, "长城BOC-AI信用卡", account_id=1)
    _seed_card(repo, 2, "长城万事达金卡数字版", account_id=1)

    text = page._owner_text(_StubStatement(
        1, account_id=1, card_name="长城BOC-AI信用卡", subject_type="ACCOUNT"))
    assert text == "统一账户：中国银行个人消费账户"


def test_owner_text_keeps_card_snapshot_for_per_card_statements(repo):
    """按卡管理的账单（`subjectType='CARD'`）仍显示卡片快照。

    v3 起主体写在数据里，不再靠 `account_of_card` 反推：即使出账卡现在住在
    统一账户里，这条历史账单的主体仍是那张卡。
    """
    page = _OwnerTextPage._bind()(repo)
    _seed_bank(repo)
    _seed_account(repo, 1, "长城BOC-A卡账户")
    _seed_card(repo, 1, "长城BOC-AI信用卡", account_id=1)

    text = page._owner_text(
        _StubStatement(1, account_id=1, card_name="长城BOC-AI信用卡",
                       institution="中国银行", tail="1234"))
    assert text == "中国银行 长城BOC-AI信用卡 ****1234"


def test_owner_text_falls_back_to_account_id_when_card_is_gone(repo):
    """账户级账单的出账卡已经没了：按 `accountId` 找账户名，不能变成空行。

    这正是 1.4 修的那个 bug：卡注销后整段账户历史显示「卡片已注销」。
    """
    page = _OwnerTextPage._bind()(repo)
    _seed_bank(repo)
    _seed_account(repo, 5, "招商银行个人消费账户")

    text = page._owner_text(_StubStatement(
        999, account_id=5, card_name="已注销的卡", subject_type="ACCOUNT"))
    assert text == "统一账户：招商银行个人消费账户"


def test_owner_text_falls_back_to_snapshot_when_account_is_gone_too(repo):
    """账户也查不到时退回快照：至少有东西可显示，绝不显示「卡片已注销」。"""
    page = _OwnerTextPage._bind()(repo)
    _seed_bank(repo)
    text = page._owner_text(_StubStatement(
        999, account_id=0, card_name="已注销的卡", subject_type="ACCOUNT"))
    assert "已注销的卡" in text
