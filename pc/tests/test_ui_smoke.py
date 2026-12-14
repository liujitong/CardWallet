"""界面层冒烟测试：offscreen 模式下构造主窗口与全部页面。

只验证「能建起来、能刷新、不抛异常、不误报空状态」，不验证像素级外观。
有数据与空库两种场景都要过——空库最容易暴露「忘了判空」的崩溃。

4.0 起 PC 端只读，所以**造数据走原生 SQL**：`Repository` 已经没有写方法了，
测试不能（也不该）借它插入数据。见 `_insert` 的说明。
"""
from __future__ import annotations

import os
import time
from decimal import Decimal

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

pytest.importorskip("PySide6", reason="PC 端界面依赖 PySide6")


@pytest.fixture(scope="module")
def qapp():
    from PySide6.QtWidgets import QApplication

    app = QApplication.instance() or QApplication([])
    yield app


def _ctx(tmp_path):
    from cardwallet_pc.ui.context import AppContext

    return AppContext(data_dir=str(tmp_path / "CardWallet"))


def _insert(conn, table: str, **values):
    """往表里插一行，未给出的 NOT NULL 列按类型补一个中性默认值。

    这样写而不是逐列列全：`cards` 有二十多列，把无关列（`sortOrder`、`revision`、
    `lifecycleStatus`…）都写进测试只会让「这个用例到底在测什么」被淹没。
    真正的必填字段仍然显式传，`PRAGMA table_info` 保证不会漏掉别的非空列。

    传了表里没有的列会被**丢掉**而不是报错：调用方常想给每张表都带一份
    `createdAt/updatedAt`，但有些表（如 `fx_purchase_records`）并没有这两列。
    """
    columns = conn.execute(f"PRAGMA table_info(`{table}`)").fetchall()
    known = {col[1] for col in columns}
    values = {key: value for key, value in values.items() if key in known}
    row: dict[str, object] = {}
    for col in columns:
        name, ctype, not_null, default, pk = col[1], (col[2] or "").upper(), col[3], col[4], col[5]
        if name in values or pk or not not_null or default is not None:
            continue
        if "INT" in ctype:
            row[name] = 0
        elif "REAL" in ctype or "FLOA" in ctype or "DOUB" in ctype:
            row[name] = 0.0
        elif "BLOB" in ctype:
            row[name] = b""
        else:
            row[name] = ""
    row.update(values)
    names = ", ".join(f"`{key}`" for key in row)
    marks = ", ".join("?" for _ in row)
    cursor = conn.execute(
        f"INSERT INTO `{table}` ({names}) VALUES ({marks})", list(row.values()))
    conn.commit()
    return cursor.lastrowid


#: 这些展示字段在 `card_faces` 上，不在 `cards` 上：`_insert` 对未知列是
#: **静默丢弃**的，不挑出来单独插卡面就会插出一张「没有卡名的卡」，
#: 而且一句报错都没有。
_FACE_COLUMNS = ("cardNumber", "cardName", "cardOrganization", "cardLevel",
                 "cardFaceType", "cardFaceImage", "isSupplementary")


def _insert_card(conn, **values):
    """插一张逻辑卡 + 它的主卡面，返回卡 id。"""
    face = {key: values.pop(key) for key in list(values) if key in _FACE_COLUMNS}
    face_sort = values.pop("faceSortOrder", 0)
    card_id = _insert(conn, "cards", **values)
    _insert(conn, "card_faces", cardId=card_id, sortOrder=face_sort,
            createdAt=values.get("createdAt", 0), updatedAt=values.get("updatedAt", 0),
            **face)
    return card_id


def _seed(ctx) -> None:
    """塞一份有代表性的数据：借记卡 + 贷记卡 + 账单 + 购汇 + 贷款 + 投资 + 待办。"""
    conn = ctx.conn
    day = 86_400_000
    now = int(time.time() * 1000)
    stamp = {"createdAt": now, "updatedAt": now}

    # 与 Android 一致：banks 存 displayName，cards.institution 也存 displayName
    _insert(conn, "banks", code="BOC", displayName="中国银行",
            brandColor="#FFA30000", horizontalLogoSvg="", smallLogoSvg="", **stamp)
    _insert(conn, "banks", code="CMB", displayName="招商银行",
            brandColor="#FFC1121F", horizontalLogoSvg="", smallLogoSvg="", **stamp)
    # 卡组织 Logo：走「程序化回退」那一档（不给图），验证回退链
    _insert(conn, "card_organization_logos", organization="UNIONPAY",
            displayName="银联", svgData="", **stamp)

    credit = _insert_card(
        conn, institution="中国银行", cardNumber="6259080000001234",
        cardName="中银长城国际卡", cardType="CREDIT", cardOrganization="UNIONPAY",
        cardLevel="PLATINUM", baseCurrency="CNY", cardFaceType="PRESET", **stamp)
    debit = _insert_card(
        conn, institution="招商银行", cardNumber="6225880000005678",
        cardName="招行一卡通", cardType="DEBIT", cardOrganization="UNIONPAY",
        baseCurrency="CNY", cardFaceType="CUSTOM", cardFaceImage=b"", **stamp)

    # DB 28 起：账户是金额与账单日的所在，卡只指向账户。
    credit_account = _insert(conn, "financial_accounts", institutionCode="BOC",
                             institutionName="中国银行", name="中银长城国际卡",
                             accountType="CREDIT", baseCurrency="CNY",
                             billingDay=5, repaymentDay=25, status="ACTIVE", **stamp)
    debit_account = _insert(conn, "financial_accounts", institutionCode="CMB",
                            institutionName="招商银行", name="招行一卡通",
                            accountType="DEPOSIT", baseCurrency="CNY",
                            status="ACTIVE", **stamp)
    conn.execute("UPDATE cards SET accountId = ? WHERE id = ?", (credit_account, credit))
    conn.execute("UPDATE cards SET accountId = ? WHERE id = ?", (debit_account, debit))
    conn.commit()

    # 金额一律是最小货币单位整数（CNY/USD 两位小数，见 domain/money 的换算）
    _insert(conn, "account_positions", accountId=debit_account, positionType="DEPOSIT",
            currency="CNY", amountMinor=12345678, confirmed=1, label="人民币活期",
            updatedAt=now)
    _insert(conn, "account_positions", accountId=credit_account, positionType="DEBT",
            currency="CNY", amountMinor=888888, confirmed=1, label="人民币欠款",
            updatedAt=now)
    _insert(conn, "account_positions", accountId=credit_account, positionType="DEBT",
            currency="USD", amountMinor=52000, confirmed=0, label="美元欠款",
            updatedAt=now)

    statement_common = dict(
        cardId=credit, accountId=credit_account, cardNameSnapshot="中银长城国际卡",
        institutionSnapshot="中国银行", cardTailSnapshot="1234",
        billingMonth="2026-09", statementDate=now - 5 * day,
        dueDate=now + 8 * day, notes="", **stamp)
    _insert(conn, "credit_card_statements", currency="CNY", amountMinor=888888,
            **statement_common)
    st_usd = _insert(conn, "credit_card_statements", currency="USD", amountMinor=52000,
                     **statement_common)

    def _quote(rate: str, at: int, kind: str) -> None:
        _insert(conn, "bank_fx_quotes", bankCode="BOC", baseCurrency="CNY",
                foreignCurrency="USD", rawRate=float(Decimal(rate) * 100),
                quoteUnit=100, normalizedRate=float(Decimal(rate)), quoteType=kind,
                source="BOCHINA_OFFICIAL", quotedAt=at, fetchedAt=now, manual=0)

    # 今日指导价只认中国银行官方现汇卖出价
    _quote("7.1234", now - 3600_000, "BANK_SPOT_SELL")
    # 区间分析用的估值中间价，40 个自然日样本
    for i in range(1, 40):
        _quote(str(Decimal("7.0000") + Decimal(i) / Decimal("1000")),
               now - i * day, "VALUATION_MID")

    purchase = dict(
        statementId=st_usd, bankCode="BOC", foreignCurrency="USD",
        executedRate=7.10, purchasedAt=now - 2 * day, usedForRepayment=0,
        cnyPaid=2130.0, feeCny=0.0, discountCny=0.0, notes="", **stamp)
    first = _insert(conn, "fx_purchase_records", foreignAmount=300.00, **purchase)
    _insert(conn, "fx_purchase_records", foreignAmount=-100.00, cnyPaid=-710.0,
            reversalOfId=first, purchasedAt=now - day,
            **{k: v for k, v in purchase.items()
               if k not in ("cnyPaid", "purchasedAt", "reversalOfId")})

    loan_account = _insert(conn, "financial_accounts", institutionCode="CMB",
                           institutionName="招商银行", name="招商银行 · 住房按揭",
                           accountType="LOAN", baseCurrency="CNY", status="ACTIVE",
                           **stamp)
    inv_account = _insert(conn, "financial_accounts", institutionCode="CMB",
                          institutionName="招商银行", name="招商银行 · 兴银理财稳利…56号B",
                          accountType="INVESTMENT", baseCurrency="CNY", status="ACTIVE",
                          **stamp)
    # 条款金额（原始本金 / 投入成本）与当前金额（头寸）是两件事：
    # 条款记合同，头寸记「现在还剩多少 / 现在值多少」，后者才进净资产。
    _insert(conn, "loans", bankCode="CMB", bankName="招商银行",
            originalPrincipalMinor=60000000, currency="CNY", purpose="住房按揭",
            dueDate=now + 900 * day, notes="", settled=0, accountId=loan_account,
            **stamp)
    _insert(conn, "investments", bankCode="CMB", bankName="招商银行",
            costMinor=9500000, currency="CNY", notes="兴银理财稳利…56号B",
            maturityDate=now + 180 * day, settled=0, accountId=inv_account, **stamp)
    _insert(conn, "account_positions", accountId=loan_account,
            positionType="LOAN_PRINCIPAL", currency="CNY", amountMinor=50000000,
            confirmed=1, label="住房按揭", updatedAt=now)
    _insert(conn, "account_positions", accountId=inv_account,
            positionType="INVESTMENT_PRINCIPAL", currency="CNY", amountMinor=10000000,
            confirmed=1, label="兴银理财稳利…56号B", updatedAt=now)
    _insert(conn, "financial_events", title="缴物业费", eventDate=now + 3 * day,
            amountMinor=120000, currency="CNY", completed=0, notes="", **stamp)
    ctx.checkpoint()


def test_empty_database_builds_every_page(qapp, tmp_path):
    """空库场景：所有页面全建 + 全刷新，不得抛异常。"""
    from cardwallet_pc.ui.main_window import MainWindow
    from cardwallet_pc.ui.pages import PAGE_KEYS

    ctx = _ctx(tmp_path)
    try:
        win = MainWindow(ctx)
        try:
            assert win.nav_count() == len(PAGE_KEYS)
            for key in PAGE_KEYS:
                win.navigate(key)
                qapp.processEvents()
            win._refresh_all()
            qapp.processEvents()
        finally:
            win.close()
    finally:
        ctx.close()


def test_seeded_database_builds_every_page(qapp, tmp_path):
    """有数据场景：所有页面都要能渲染真实数据。"""
    from cardwallet_pc.ui.main_window import MainWindow
    from cardwallet_pc.ui.pages import PAGES, PAGE_KEYS

    ctx = _ctx(tmp_path)
    try:
        _seed(ctx)
        win = MainWindow(ctx)
        try:
            for key in PAGE_KEYS:
                win.navigate(key)
                qapp.processEvents()
            # 概览页必须算出了净资产，而不是停留在占位符
            overview_page = win._pages["overview"]
            text = overview_page.tiles["net"].value.text()
            assert "¥" in text and text != "—", text
            # 资产页的资产合计 = 借记余额 123,456.78 + 投资本金 100,000
            assets_page = win._pages["assets"]
            assets_text = assets_page.tiles["assets"].value.text()
            assert "223,456.78" in assets_text, assets_text
            # 贷款 / 投资也要有真实数字
            assert "500,000.00" in overview_page.tiles["loan"].value.text()
            assert "100,000.00" in overview_page.tiles["invest"].value.text()
            # 页面标题与注册表一致
            for key, title, _cls in PAGES:
                assert win._pages[key].title_label.text() == title
        finally:
            win.close()
    finally:
        ctx.close()


def test_概览页信用卡待还只算信用卡不含贷款(qapp, tmp_path):
    """概览页「信用卡待还」必须**只**算信用卡欠款，不含未结清贷款。

    这是 2026-09-16 用户报障的回归用例。那一格此前接的是 `ov.liabilities_cny`，
    而 `liabilities_cny` = 信用卡欠款 **+** 未结清贷款 + 外币贷款，于是：

    * 一笔贷款被算进「信用卡待还」，用户看到一个完全没法解释的数；
    * 旁边「贷款余额」那一格又单独显示了一次同样的钱，两格数字互相矛盾；
    * 饼图用的是总负债，所以饼图与这一格也对不上。

    用户截图里的表现是「信用卡待还 -¥8,516,969.81」，而其中 8,500,000
    是贷款。正确值只有 16,969.81。
    """
    from decimal import Decimal

    from cardwallet_pc.domain import analytics
    from cardwallet_pc.ui.main_window import MainWindow

    ctx = _ctx(tmp_path)
    try:
        _seed(ctx)
        # 固定汇率，让下面的断言是精确值而不是"大概"
        rates = {"USD": Decimal("7")}

        ov = analytics.build_overview(ctx.repo, rates)
        # 信用卡欠款 = CNY 8,888.88 + USD 520.00×7 = 12,528.88
        assert ov.credit_debt_cny == Decimal("12528.88"), ov.credit_debt_cny
        # 贷款 500,000 只进总负债，绝不能进信用卡
        assert ov.liabilities_cny - ov.credit_debt_cny == Decimal("500000.00"), (
            "总负债与信用卡欠款的差额应当**正好**是那笔贷款；"
            f"实际差额 {ov.liabilities_cny - ov.credit_debt_cny}"
        )

        win = MainWindow(ctx)
        try:
            page = win._pages["overview"]
            page.refresh()
            qapp.processEvents()
            debt = page.tiles["debt"].value.text()
            # 只断"量级"：这一格必须是信用卡量级，不能出现贷款量级。
            # 具体数字依赖库里的估值中间价（7.001），在这里写死只会变成
            # 一个改汇率就红的脆弱断言——精确值由上面 domain 层那两条保证。
            assert "500,000.00" not in debt and "512," not in debt, (
                f"「信用卡待还」又混进了贷款（显示的是总负债）：{debt}")
            assert debt.startswith("-¥12,5"), debt
            # 贷款那一格仍然只显示贷款
            assert "500,000.00" in page.tiles["loan"].value.text()
        finally:
            win.close()
    finally:
        ctx.close()


def test_cross_page_navigation_accepts_ref_id(qapp, tmp_path):
    """跨页跳转：带 ref_id 时不能崩（资产页 → 卡包页）。"""
    from cardwallet_pc.ui.main_window import MainWindow

    ctx = _ctx(tmp_path)
    try:
        _seed(ctx)
        win = MainWindow(ctx)
        try:
            assets = win._pages["assets"]
            win.navigate("assets")
            qapp.processEvents()
            lines = getattr(assets, "_lines", [])
            assert lines, "资产页应该有数据行"
            # 资产页要同时覆盖卡片、贷款、投资三种来源
            assert {"card", "loan", "investment"} <= {line.source for line in lines}
            card_line = next(line for line in lines if line.source == "card")
            win.navigate("cards", ref_id=card_line.ref_id)
            qapp.processEvents()
            assert win.nav_current_key() == "cards"  # 卡包在第二位
        finally:
            win.close()
    finally:
        ctx.close()


def test_accessible_names_are_present(qapp, tmp_path):
    """无障碍：读屏用户至少要能听到「这是哪个分区 / 哪张表 / 哪个指标」。"""
    from PySide6.QtWidgets import QTableWidget

    from cardwallet_pc.ui.main_window import MainWindow
    from cardwallet_pc.ui.pages import PAGES

    ctx = _ctx(tmp_path)
    try:
        _seed(ctx)
        win = MainWindow(ctx)
        try:
            assert win.nav.accessibleName() == "主导航"
            for key, title, _cls in PAGES:
                page = win._pages[key]
                assert page.accessibleName() == title, key
                for table in page.findChildren(QTableWidget):
                    name = table.accessibleName()
                    assert name and name.strip(), f"{key} 有表格没有无障碍名称"
            overview = win._pages["overview"]
            tile = overview.tiles["net"]
            assert tile.accessibleName() == "净资产"
            assert "净资产" in tile.accessibleDescription()
        finally:
            win.close()
    finally:
        ctx.close()


def test_theme_toggle_keeps_window_alive(qapp, tmp_path):
    from cardwallet_pc.ui.main_window import MainWindow

    ctx = _ctx(tmp_path)
    try:
        win = MainWindow(ctx)
        try:
            for _ in range(2):
                win._toggle_theme()
                qapp.processEvents()
            assert ctx.prefs.theme in ("light", "dark")
        finally:
            win.close()
    finally:
        ctx.close()


def test_main_window_restores_last_page(qapp, tmp_path):
    """偏好里的 last_page 若合法应被恢复，非法值退回概览。"""
    from cardwallet_pc.ui.main_window import MainWindow
    from cardwallet_pc.ui.pages import PAGE_KEYS

    ctx = _ctx(tmp_path)
    try:
        ctx.prefs.last_page = "settings"
        ctx.save_prefs()
        win = MainWindow(ctx)
        try:
            assert win.nav_current_index() == PAGE_KEYS.index("settings")
        finally:
            win.close()
    finally:
        ctx.close()

    ctx2 = _ctx(tmp_path)
    try:
        ctx2.prefs.last_page = "not-a-page"
        ctx2.save_prefs()
        win = MainWindow(ctx2)
        try:
            assert win.nav_current_index() == 0
        finally:
            win.close()
    finally:
        ctx2.close()


def test_卡包画廊是单列且卡面铺满行宽(qapp, tmp_path):
    """卡包改**上下结构、卡面铺满行宽**（用户 2026-09-22 拍板）。

    4.x 是按视口宽度算列数的 QGridLayout（约 200pt 一格、最少 3 列），
    用户反馈的毛病是**卡面大小不一、卡面失真、还要横向拖动**。所以这里钉死新行为：

    1. 每张卡各占一行（列数恒为 1）——横向不再需要拖动；
    2. 卡面宽度跟着行宽走，窗口越宽卡面越宽（「铺满行宽」而不是被某个最小宽度卡住）；
    3. 同一屏里所有卡面的宽度**相等**——「大小不一」就是从宽度不等来的。

    只重排已有单元格、不重建：换宽度前后画廊里的 widget 实例必须原样保留
    （CardFaceWidget 的卡面 pixmap 是解码 + 净图处理的产物，重建一次不便宜）。
    """
    from PySide6.QtCore import QSize

    from cardwallet_pc.ui.main_window import MainWindow

    ctx = _ctx(tmp_path)
    try:
        _seed(ctx)
        now = int(time.time() * 1000)
        for i in range(4):
            _insert_card(ctx.conn, institution=f"测试银行{i}",
                         cardName=f"单列测试卡{i}", cardNumber=f"62220000000{i:04d}",
                         baseCurrency="CNY", cardFaceType="CUSTOM",
                         cardFaceImage=b"", createdAt=now, updatedAt=now)
        ctx.checkpoint()

        win = MainWindow(ctx)
        try:
            win.show()                    # 不 show 布局不会跑，viewport 宽度恒为初始值
            win.navigate("cards")
            qapp.processEvents()
            qapp.processEvents()          # 纵向布局要两轮事件循环才定稿
            page = win._pages["cards"]

            # `addStretch(1)` 会往布局里塞一个没有 widget 的空白项，所以卡数要数
            # 「有 widget 的项」，不能直接拿 count()。
            def cells():
                out = []
                for index in range(page.gallery.count()):
                    widget = page.gallery.itemAt(index).widget()
                    if widget is not None:
                        out.append(widget)
                return out

            assert len(cells()) == 6, f"_seed 的 2 张 + 这里的 4 张，实际 {len(cells())}"
            before_ids = [id(cell) for cell in cells()]
            # 纵向布局里没有「列坐标」这回事——那是 QGridLayout 的概念，
            # `QVBoxLayout` 连 `getItemPosition` 都没有。一张卡一行由布局类型本身
            # 保证，这里钉的是**顺序**：第 i 张卡必须正好是第 i 个条目。
            # （4.x 的毛病恰恰出在坐标上：QGridLayout 的 itemAt 顺序会随 addWidget
            #  移动而变，`_relayout` 因此漏移/重复移动过单元格。纵向布局没有这个面。）
            for index, widget in enumerate(cells()):
                got = page.gallery.indexOf(widget)
                assert got == index, f"第 {index} 张卡的条目序号是 {got}"

            win.resize(QSize(920, 640))
            qapp.processEvents()
            qapp.processEvents()
            narrow = [cell.face.width() for cell in cells()]
            assert len(set(narrow)) == 1, f"同一屏的卡面宽度必须相等，实际 {narrow}"

            win.resize(QSize(1980, 900))
            qapp.processEvents()
            qapp.processEvents()
            wide = [cell.face.width() for cell in cells()]
            assert len(set(wide)) == 1, f"同一屏的卡面宽度必须相等，实际 {wide}"
            assert wide[0] > narrow[0], (
                f"窗口变宽后卡面应跟着变宽（铺满行宽），实际 {narrow[0]} -> {wide[0]}")

            # 重排不许重建单元格：跨两次改宽之后实例集合必须原样保留。
            assert [id(cell) for cell in cells()] == before_ids
        finally:
            win.close()
    finally:
        ctx.close()

