"""设置页：数据与存储、外观、坚果云 WebDAV 与备份恢复。

网络操作一律放到后台线程（`BasePage._run`），界面只负责展示进度与结果——
同步失败不能卡死窗口。密钥只走系统钥匙串；钥匙串不可用时**拒绝**保存密码，
不退化成明文配置。
"""
from __future__ import annotations

import os
import time

from PySide6.QtCore import Qt, QUrl
from PySide6.QtGui import QDesktopServices
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QDialog, QDialogButtonBox, QDoubleSpinBox, QFileDialog,
    QFormLayout, QHBoxLayout, QLabel, QLineEdit, QPlainTextEdit, QPushButton,
    QTabWidget, QVBoxLayout, QWidget, QApplication,
)

from ...data import db as dbmod
from ...sync import credentials as creds_mod
from ...sync.crypto import MIN_PASSWORD_LENGTH
from ...sync.manager import SyncError, describe_database, sha256_file
from ...sync.webdav import WebDavClient, WebDavError, WebDavSettings
from ..common import Card, button, confirm, error, info, make_table, set_row, toast
from .base import BasePage


class SettingsPage(BasePage):
    title = "数据源"
    subtitle = ("看的是哪一份数据、它从哪来。"
                "要改数据请在手机上操作，改完重新上传备份。")

    def build(self) -> None:
        self.tabs = QTabWidget(self)
        self.tabs.addTab(self._data_tab(), "数据与存储")
        self.tabs.addTab(self._backup_tab(), "取回备份")
        self.tabs.addTab(self._webdav_tab(), "坚果云凭据")
        self.tabs.addTab(self._rates_tab(), "汇率数据源")
        self.tabs.addTab(self._appearance_tab(), "外观")
        self.add(self.tabs, 1)

        # 后台线程拉完汇率后 `fx_status` 就变了，但本页并不会自动知道。接上信号，
        # 让「后台成功、界面还显示失败」这个空档消失。
        # 跨线程 emit 时 Qt 自动排队到界面线程，因此这里不会跨线程碰控件。
        self.ctx.fxStatusChanged.connect(self._on_fx_status_changed)

    def _on_fx_status_changed(self) -> None:
        if getattr(self, "fx_status_label", None) is not None:
            self._fill_fx_tab()

    # -------------------------------------------------------- 数据与存储

    def _data_tab(self) -> QWidget:
        holder = QWidget()
        layout = QVBoxLayout(holder)

        card = Card("数据库")
        form = QFormLayout()
        self.data_dir_label = QLabel("", holder)
        self.data_dir_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        self.db_path_label = QLabel("", holder)
        self.db_path_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        self.db_info_label = QLabel("", holder)
        self.db_info_label.setWordWrap(True)
        self.db_info_label.setObjectName("Muted")
        form.addRow("数据目录", self.data_dir_label)
        form.addRow("数据库文件", self.db_path_label)
        form.addRow("状态", self.db_info_label)
        card.add_layout(form)

        row = QHBoxLayout()
        row.addWidget(button("打开数据目录", on_click=self._open_data_dir))
        row.addWidget(button("打开其他数据库…", on_click=self._open_other_db))
        row.addWidget(button("重新载入", on_click=self._reload_db))
        row.addStretch(1)
        card.add_layout(row)
        layout.addWidget(card)

        layout.addWidget(self.muted(
            "这里显示的就是手机备份里的那个 card_wallet.db，只是解密后放在本机供查看——"
            "PC 端不会写它。本端只打开 CardWallet（user_version=1）的库："
            "旧版本或更高版本的数据库会直接拒绝打开（任何情况下都不会改动文件），"
            "请用手机端导出新备份后再载入。"))
        layout.addStretch(1)
        return holder

    def _fill_data_tab(self) -> None:
        self.data_dir_label.setText(self.ctx.data_dir)
        self.db_path_label.setText(self.ctx.db_path)
        info = self.ctx.open_info or {}
        action = {"created": "新建数据库", "opened": "直接打开"}.get(
            info.get("action"), "—")
        text = f"{action}　user_version={info.get('to', '?')}"
        try:
            size = os.path.getsize(self.ctx.db_path)
            text += f"　文件大小：{size / 1024:.1f} KB"
        except OSError:
            pass
        self.db_info_label.setText(text)

    def _open_data_dir(self) -> None:
        QDesktopServices.openUrl(QUrl.fromLocalFile(self.ctx.data_dir))

    def _open_other_db(self) -> None:
        path, _ = QFileDialog.getOpenFileName(
            self, "选择卡包数据库", self.ctx.data_dir, "SQLite 数据库 (*.db *.sqlite *.db3)")
        if not path:
            return
        if path == self.ctx.db_path:
            info(self, "这已经是当前正在使用的数据库。")
            return
        if not confirm(self, f"切换到数据库：\n{path}\n\n"
                             "切换后本窗口会重新加载数据；原数据库不会被修改。"):
            return
        try:
            # 只读：这是用户自己挑的文件，可能是他唯一的备份。
            self.ctx.open_database(path, read_only=True)
        except Exception as exc:  # noqa: BLE001
            error(self, f"打开失败：{exc}")
            return
        toast(self, "已切换数据库", tone="success")

    def _reload_db(self) -> None:
        try:
            self.ctx.reopen()
        except Exception as exc:  # noqa: BLE001
            error(self, f"重新载入失败：{exc}")
            return
        toast(self, "已重新载入数据库", tone="success")

    # ------------------------------------------------------------ 外观

    def _appearance_tab(self) -> QWidget:
        holder = QWidget()
        layout = QVBoxLayout(holder)
        card = Card("界面")
        form = QFormLayout()

        self.theme_combo = QComboBox()
        self.theme_combo.addItem("浅色", "light")
        self.theme_combo.addItem("深色", "dark")
        self.theme_combo.currentIndexChanged.connect(self._apply_theme)

        self.scale_spin = QDoubleSpinBox()
        self.scale_spin.setRange(0.8, 1.6)
        self.scale_spin.setSingleStep(0.05)
        self.scale_spin.setDecimals(2)
        self.scale_spin.valueChanged.connect(self._apply_theme)

        self.mask_cards = QCheckBox("默认掩码卡号（只显示后四位）")
        self.mask_cards.toggled.connect(self._save_appearance)

        form.addRow("主题", self.theme_combo)
        form.addRow("字体缩放", self.scale_spin)
        form.addRow("", self.mask_cards)
        card.add_layout(form)
        layout.addWidget(card)
        layout.addWidget(self.muted(
            "键盘导航：Tab 在控件间移动，方向键在表格/树中移动，"
            "Enter 在卡片与账单列表里等同双击编辑。"))
        layout.addStretch(1)
        return holder

    def _fill_appearance(self) -> None:
        index = self.theme_combo.findData(self.ctx.prefs.theme)
        self.theme_combo.blockSignals(True)
        self.theme_combo.setCurrentIndex(index if index >= 0 else 0)
        self.theme_combo.blockSignals(False)
        self.scale_spin.blockSignals(True)
        self.scale_spin.setValue(float(self.ctx.prefs.font_scale or 1.0))
        self.scale_spin.blockSignals(False)
        self.mask_cards.blockSignals(True)
        self.mask_cards.setChecked(bool(self.ctx.prefs.mask_card_number))
        self.mask_cards.blockSignals(False)

    def _apply_theme(self) -> None:
        self.ctx.prefs.theme = self.theme_combo.currentData() or "light"
        self.ctx.prefs.font_scale = float(self.scale_spin.value())
        self.ctx.save_prefs()
        self.ctx.modeChanged.emit(self.ctx.prefs.theme)

    def _save_appearance(self) -> None:
        self.ctx.prefs.mask_card_number = self.mask_cards.isChecked()
        self.ctx.save_prefs()
        self.ctx.databaseChanged.emit()

    # -------------------------------------------------------- 汇率数据源

    def _rates_tab(self) -> QWidget:
        """汇率 API 配置与实时汇率自检。

        1.3 起汇率**不落库**：配置仍存 settings.json（Key/地址/开关），汇率本身只
        在内存里现拉现用。三条安全约束都在界面上说清楚，因为后果都很大：
        * 取不到汇率时**绝不退化成 1:1**——悄悄按 1:1 算等于账目直接错；
        * 只允许 HTTPS（拒绝 `http://` 以及内嵌账号的 URL）；
        * 数据源不提供的币种（`invalid_pair`）不是失败，不会反复重试。
        """
        holder = QWidget()
        layout = QVBoxLayout(holder)

        card = Card("exchangerate.dev", subtitle="实时汇率，不写入数据库")
        form = QFormLayout()

        self.fx_enabled = QCheckBox("启用在线汇率（关闭后只用本机银行牌价折算）")
        self.fx_enabled.toggled.connect(self._save_fx_settings)

        self.fx_key_edit = QLineEdit()
        self.fx_key_edit.setPlaceholderText("留空使用匿名试用额度；有 key 时填这里")
        self.fx_key_edit.setEchoMode(QLineEdit.Password)

        self.fx_base_edit = QLineEdit()
        self.fx_base_edit.setPlaceholderText("https://api.exchangerate.dev")

        form.addRow("", self.fx_enabled)
        form.addRow("API Key", self.fx_key_edit)
        form.addRow("服务地址", self.fx_base_edit)
        card.add_layout(form)

        self.fx_note = QLabel("", holder)
        self.fx_note.setObjectName("Muted")
        self.fx_note.setWordWrap(True)
        card.add(self.fx_note)

        row = QHBoxLayout()
        row.addWidget(button("保存设置", primary=True, on_click=self._save_fx_settings))
        row.addWidget(button("测试连接", on_click=self._test_fx))
        row.addWidget(button("立即获取实时汇率", on_click=self._refresh_fx))
        row.addStretch(1)
        card.add_layout(row)
        layout.addWidget(card)

        live_card = Card("实时汇率", subtitle="只在本机内存中有效，重启后重新获取")
        self.fx_table = make_table(["币种", "1 外币折人民币", "报价日期", "来源"], stretch_col=0)
        self.fx_table.setMinimumHeight(160)
        live_card.add(self.fx_table)
        row2 = QHBoxLayout()
        row2.addWidget(button("立即获取实时汇率", on_click=self._refresh_fx))
        row2.addStretch(1)
        live_card.add_layout(row2)
        layout.addWidget(live_card)

        self.fx_status_label = QLabel("", holder)
        self.fx_status_label.setWordWrap(True)
        self.fx_status_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        layout.addWidget(self.fx_status_label)

        layout.addWidget(self.muted(
            "安全边界：取不到汇率时**明确显示缺少，而不是 1:1**——按 1:1 折算会让外币账目"
            "静默算错。只允许干净的 https:// 地址（拒绝 http、URL 内嵌账号、"
            "带 query 或 fragment 的地址）。外汇周末休市时取不到历史序列，"
            "不算失败，也不会反复重试。"))
        layout.addStretch(1)
        return holder

    def _fill_fx_tab(self) -> None:
        settings = self.ctx.fx_settings()
        self.fx_enabled.blockSignals(True)
        self.fx_enabled.setChecked(settings.enabled)
        self.fx_enabled.blockSignals(False)
        self.fx_key_edit.blockSignals(True)
        self.fx_key_edit.setText(settings.api_key)
        self.fx_key_edit.blockSignals(False)
        self.fx_base_edit.blockSignals(True)
        self.fx_base_edit.setText(settings.base_url)
        self.fx_base_edit.blockSignals(False)

        backend = "匿名试用额度" if not settings.api_key else "已配置 API Key"
        state = "启用" if settings.enabled else "已关闭"
        self.fx_note.setText(f"当前：{state}　凭据：{backend}　汇率不落库，仅内存实时获取")

        self.fx_table.setRowCount(0)
        self.fx_table.setSortingEnabled(False)
        for code in sorted(self.ctx.live_rates):
            live = self.ctx.live_rates[code]
            self.fx_table.insertRow(self.fx_table.rowCount())
            set_row(self.fx_table, self.fx_table.rowCount() - 1, [
                f"{code}/CNY",
                f"{live.rate.normalize()}",
                live.as_of,
                live.source,
            ])
        self.fx_table.setSortingEnabled(True)

        self.fx_status_label.setText(self._fx_status_text())

    def _fx_status_text(self) -> str:
        """把实时汇率的状态渲染成一句话。

        重点是**别把不同的事说成同一件事**：请求失败、币种不支持、压根没有外币
        账户，是三种不同的情况。历史上它们全被压成「同步失败」一个红句。
        """
        status = self.ctx.fx_status
        pairs = self.ctx.active_fx_pairs()
        if not pairs:
            return "本机没有外币账户或外币账单，不需要汇率。"
        got = len(self.ctx.live_rates)
        if got and not self.ctx.live_rates_errors:
            when = time.strftime("%H:%M:%S", time.localtime(status.last_success_at / 1000)) \
                if status.last_success_at else "—"
            return f"已获取 {got} 个币种的实时汇率（{when}）。"
        if got:
            return (f"已获取 {got} 个币种，其余失败："
                    + "；".join(self.ctx.live_rates_errors[:4]))
        if self.ctx.live_rates_unsupported:
            return ("数据源不提供这些币种：" + "、".join(self.ctx.live_rates_unsupported[:6])
                    + "。相关外币账户将只按本机银行牌价折算。")
        if status.last_message:
            return f"未获取到实时汇率：{status.last_message}"
        return "尚未获取实时汇率，可点「立即获取实时汇率」。"

    # -------------------------------------------------------- 增量同步

    def _save_fx_settings(self) -> None:
        from ...domain.rates import FxSettings, RateError, validate_base_url

        raw = self.fx_base_edit.text().strip()
        try:
            base_url = validate_base_url(raw) if raw else FxSettings().base_url
        except RateError as exc:
            # 必须是 RateError：`validate_base_url` 抛的是它，而它继承的是
            # RuntimeError 不是 ValueError。捕获错了类型，地址不合法时异常会从
            # 槽里逃逸出去——用户既看不到「地址不合法」，设置也存不上。
            error(self, f"服务地址不合法：{exc}")
            return
        settings = FxSettings(
            enabled=self.fx_enabled.isChecked(),
            api_key=self.fx_key_edit.text().strip(),
            base_url=base_url,
        )
        self.ctx.save_fx_settings(settings)
        self._fill_fx_tab()
        toast(self, "汇率设置已保存", tone="success")

    def _test_fx(self) -> None:
        """拉一次 CNY→USD 单点，验证 key/网络是否可用。

        **用的是输入框里的值，不是已落盘的配置。** 用户填完 Key 直接点「测试连接」
        是很自然的动作；此前这里读 `ctx.fx_settings()`（已保存的旧值），于是测试
        永远用着旧 Key 或空 Key，报「Key 无效」——而用户明明刚把新 Key 贴进去。
        """
        from ...domain.rates import FxSettings, ExchangeRateProvider

        typed = FxSettings(
            enabled=True,
            api_key=self.fx_key_edit.text().strip(),
            base_url=self.fx_base_edit.text().strip() or FxSettings().base_url,
        )
        status = self.ctx.fx_status
        provider = ExchangeRateProvider(typed, status=status)

        def job():
            # 走 provider.probe()，它内部就是 rate()：与正式拉取同一套 URL 构造器、
            # 同一个 _request、同一份鉴权。测试通过 = 正式拉取也能通。
            return provider.probe("CNY", "USD")

        def done(quote):
            if quote is None:
                # 取不到就是取不到：绝不显示一个编出来的汇率
                error(self, f"未取得汇率。{status.last_message or '服务无应答。'}")
                return
            text = f"CNY/USD = {quote.rate:.6f}（{quote.as_of}）"
            self.fx_status_label.setText(text)
            toast(self, f"连接成功：{text}", tone="success")

        self._run(job, "测试完成", on_done=done)

    def _refresh_fx(self) -> None:
        """实时拉取「本机真的有外币账户/账单」的币种，不盲目拉全量。"""
        pairs = self.ctx.active_fx_pairs()
        if not pairs:
            info(self, "本机没有外币账户或外币账单，不需要汇率。")
            return

        def job():
            from ...domain.live_rates import fetch_live_rates

            return fetch_live_rates(self.ctx.fx_provider(), pairs)

        def done(result):
            # 与 ctx.refresh_live_rates() 同一套落库逻辑：只保留本轮真的拿到的。
            self.ctx.live_rates = dict(result.rates)
            self.ctx.live_rates_errors = list(result.errors)
            self.ctx.live_rates_unsupported = list(result.unsupported)
            self.ctx.liveRatesChanged.emit()
            self.ctx.fxStatusChanged.emit()
            self._fill_fx_tab()
            if result.rates:
                toast(self, f"已获取 {len(result.rates)} 个币种的实时汇率"
                             f"（请求 {result.requests} 次）",
                      tone="success" if not result.errors else "warning")
            if result.unsupported:
                # 数据源没有这个币种，不是失败，也不该走红色错误弹窗。
                info(self, "以下币种数据源不提供，已跳过：\n"
                           + "、".join(result.unsupported[:8]))
            if result.errors:
                error(self, "部分币种失败：\n" + "\n".join(result.errors[:6]))

        self._run(job, "汇率已更新", on_done=done)

    # ------------------------------------------------------- 坚果云同步

    def _webdav_tab(self) -> QWidget:
        holder = QWidget()
        layout = QVBoxLayout(holder)
        card = Card("坚果云 WebDAV")
        form = QFormLayout()

        self.server_edit = QLineEdit()
        self.folder_edit = QLineEdit()
        self.username_edit = QLineEdit()
        self.app_password_edit = QLineEdit()
        self.app_password_edit.setEchoMode(QLineEdit.Password)
        self.backup_password_edit = QLineEdit()
        self.backup_password_edit.setEchoMode(QLineEdit.Password)
        self.backup_password_edit.setPlaceholderText(
            f"加密备份密码，至少 {MIN_PASSWORD_LENGTH} 位")

        form.addRow("服务器", self.server_edit)
        form.addRow("远端目录", self.folder_edit)
        form.addRow("坚果云账号", self.username_edit)
        form.addRow("第三方应用密码", self.app_password_edit)
        form.addRow("备份加密密码", self.backup_password_edit)
        card.add_layout(form)

        self.cred_note = QLabel("", holder)
        self.cred_note.setObjectName("Muted")
        self.cred_note.setWordWrap(True)
        card.add(self.cred_note)

        row = QHBoxLayout()
        row.addWidget(button("保存到系统钥匙串", primary=True, on_click=self._save_credentials))
        row.addWidget(button("测试连接", on_click=self._test_connection))
        row.addWidget(button("清除已保存凭据", danger=True, on_click=self._clear_credentials))
        row.addStretch(1)
        card.add_layout(row)
        layout.addWidget(card)

        layout.addWidget(self.muted(
            "安全边界：只允许 HTTPS；默认拒绝跨主机重定向、URL 内嵌账号、"
            "`..` 路径与超过 512MB 的文件。上传先写 `.uploading` 临时名，"
            "成功后 MOVE 为时间戳文件名，不覆盖任何已有备份。"))
        layout.addStretch(1)
        return holder

    def _fill_webdav(self) -> None:
        creds = creds_mod.CredentialStore().load()
        self.server_edit.setText(creds.server_url or self.ctx.prefs.webdav_server)
        self.folder_edit.setText(creds.remote_folder or self.ctx.prefs.webdav_folder)
        self.username_edit.setText(creds.username or "")
        self.app_password_edit.setText(creds.app_password or "")
        self.backup_password_edit.setText(creds.backup_password or "")
        backend = creds_mod.backend_name()
        if creds_mod.available():
            self.cred_note.setText(f"系统钥匙串可用：{backend}")
        else:
            self.cred_note.setText(
                f"⚠ 系统钥匙串当前不可用（{backend}）。保存密码会被拒绝——"
                "请不要把密码写进任何明文配置文件。")

    def _collect_creds(self) -> creds_mod.SyncCredentials:
        return creds_mod.SyncCredentials(
            server_url=self.server_edit.text().strip(),
            remote_folder=self.folder_edit.text().strip(),
            username=self.username_edit.text().strip(),
            app_password=self.app_password_edit.text(),
            backup_password=self.backup_password_edit.text(),
        )

    def _save_credentials(self) -> None:
        creds = self._collect_creds()
        if not creds.server_url.lower().startswith("https://"):
            error(self, "服务器地址必须是 https:// 开头。")
            return
        if not creds.username or not creds.app_password:
            error(self, "请填写坚果云账号与第三方应用密码。")
            return
        if len(creds.backup_password) < MIN_PASSWORD_LENGTH:
            error(self, f"备份加密密码至少需要 {MIN_PASSWORD_LENGTH} 位。")
            return
        try:
            creds_mod.CredentialStore().save(creds)
        except creds_mod.CredentialError as exc:
            error(self, str(exc))
            return
        self.ctx.prefs.webdav_server = creds.server_url
        self.ctx.prefs.webdav_folder = creds.remote_folder
        self.ctx.save_prefs()
        toast(self, "凭据已写入系统钥匙串", tone="success")

    def _clear_credentials(self) -> None:
        if not confirm(self, "确定清除系统钥匙串里保存的同步凭据吗？"):
            return
        creds_mod.CredentialStore().clear()
        self.app_password_edit.clear()
        self.backup_password_edit.clear()
        self._fill_webdav()
        toast(self, "凭据已清除", tone="warning")

    def _test_connection(self) -> None:
        creds = self._collect_creds()
        settings = WebDavSettings(
            server_url=creds.server_url, remote_folder=creds.remote_folder,
            username=creds.username, app_password=creds.app_password)

        def job():
            # 测试的是用户此刻填写的 WebDAV 目录。`manager.client()` 会把
            # `CardWallet/Backups` 映射成同步根 `CardWallet`，用于增量协议是正确的，
            # 但这里会造成「显示目录已就绪，实际没有测到它」的假阳性。
            client = WebDavClient(settings)
            client.test()
            return "连接成功，远端目录已就绪。"

        self._run(job, "正在连接坚果云…")

    # ------------------------------------------------------- 备份与恢复

    def _backup_tab(self) -> QWidget:
        holder = QWidget()
        layout = QVBoxLayout(holder)

        card = Card("本机数据库", subtitle="应用当前打开的那一份数据文件")
        self.local_label = QLabel("", holder)
        self.local_label.setWordWrap(True)
        self.local_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        card.add(self.local_label)
        layout.addWidget(card)

        local_card = Card("从本地文件载入",
                          subtitle="手机上「导出数据」得到的是明文 .db；"
                                   "「加密并上传」得到的是 .cwbackup，需要备份密码")
        row_local = QHBoxLayout()
        row_local.addWidget(button("打开本地备份文件…", primary=True,
                                   on_click=self._open_local_backup))
        row_local.addWidget(QLabel("备份密码：", holder))
        self.local_password_edit = QLineEdit(holder)
        self.local_password_edit.setEchoMode(QLineEdit.Password)
        self.local_password_edit.setPlaceholderText("加密备份才需要填")
        row_local.addWidget(self.local_password_edit, 1)
        row_local.addStretch(1)
        local_card.add_layout(row_local)
        local_card.add(self.muted(
            "这是不配置坚果云也能用的一条路径：把手机上的备份文件拷到电脑，直接打开即可。"
            "明文 .db 不需要密码。"))
        layout.addWidget(local_card)

        remote_card = Card("从坚果云取回", subtitle="按时间倒序；恢复前会先备份本机副本")
        row2 = QHBoxLayout()
        row2.addWidget(button("刷新列表", on_click=self._list_remote))
        row2.addWidget(button("恢复选中备份", danger=True, on_click=self._restore))
        row2.addStretch(1)
        remote_card.add_layout(row2)
        self.remote_table = make_table(["文件名", "大小", "远端修改时间"], stretch_col=0)
        self.remote_table.setMinimumHeight(200)
        remote_card.add(self.remote_table)
        layout.addWidget(remote_card)

        self.plan_label = QLabel("", holder)
        self.plan_label.setWordWrap(True)
        self.plan_label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        layout.addWidget(self.plan_label)
        layout.addStretch(1)
        return holder

    def _open_local_backup(self) -> None:
        """打开本地备份文件：加密的 `.cwbackup` 与明文 `.db` 都接受。

        格式由 `manager` 按**文件头**判别，不看扩展名——手机导出的文件叫 `.db`，
        坚果云上的是 `.cwbackup`，用户还可能改过名。
        """
        path, _filter = QFileDialog.getOpenFileName(
            self, "打开备份文件", self.ctx.data_dir,
            "备份文件 (*.cwbackup *.db *.sqlite *.db3);;所有文件 (*)")
        if not path:
            return
        password = self.local_password_edit.text()

        # **必须先关掉本机连接再替换数据库文件**（与下面的云端恢复同一个道理）。
        # 库跑在 WAL 模式下，连接一开着 `card_wallet.db-wal` 就被占用，
        # 而 manager 替换库文件前要删掉 `-wal`/`-shm`——Windows 会直接拒绝：
        # `PermissionError: [WinError 32] 另一个程序正在使用此文件`。
        # 表现是「选了文件、密码也对，却报一句看不懂的错误」，而这条路径是 4.0 新增的
        # 唯一不依赖坚果云的入口，所以它一旦坏了就没有替代走法。
        # 关掉之后由下面的 done() → _reload_db() → ctx.reopen() 重新打开。
        self.ctx.close()

        def job():
            return self.ctx.manager.restore_from_file(path, password)

        def done(result: dict):
            self.ctx.mark_synced(result.get("name") or os.path.basename(path))
            self._reload_db()

        self._run(job, "备份已载入，正在重新载入数据库…", on_done=done)

    def _fill_backup_tab(self) -> None:
        try:
            descriptor = describe_database(self.ctx.db_path)
            counts = "　".join(f"{k}={v}" for k, v in sorted(descriptor.record_counts.items()))
            self.local_label.setText(
                f"{os.path.basename(self.ctx.db_path)}　"
                f"user_version={descriptor.user_version}　"
                f"{descriptor.size / 1024:.1f} KB　"
                f"修改于 {descriptor.modified_at}\n{counts}")
        except Exception as exc:  # noqa: BLE001
            self.local_label.setText(f"读取本机数据库信息失败：{exc}")
        self.remote_table.setRowCount(0)

    def _remote_settings(self) -> WebDavSettings:
        creds = creds_mod.CredentialStore().load()
        if not creds.username:
            creds = self._collect_creds()
        return WebDavSettings(
            server_url=creds.server_url or self.ctx.prefs.webdav_server,
            remote_folder=creds.remote_folder or self.ctx.prefs.webdav_folder,
            username=creds.username, app_password=creds.app_password)

    def _backup_password(self) -> str | None:
        creds = creds_mod.CredentialStore().load()
        password = creds.backup_password or self.backup_password_edit.text()
        if len(password) < MIN_PASSWORD_LENGTH:
            error(self, f"备份加密密码至少需要 {MIN_PASSWORD_LENGTH} 位，"
                        "请先在「坚果云同步」里设置并保存。")
            return None
        return password

    def _list_remote(self) -> None:
        settings = self._remote_settings()

        def job():
            return self.ctx.manager.list_remote(settings)

        def done(rows):
            self._remotes = rows
            self.remote_table.setSortingEnabled(False)
            self.remote_table.setRowCount(0)
            for item in rows:
                row = self.remote_table.rowCount()
                self.remote_table.insertRow(row)
                set_row(self.remote_table, row, [
                    item.name,
                    (f"{item.bytes / 1024:.1f} KB", True),
                    item.modified_at,
                ])
            self.remote_table.setSortingEnabled(True)

        self._run(job, "云端备份列表已更新", on_done=done)

    def _restore(self) -> None:
        row = self.remote_table.currentRow()
        remotes = getattr(self, "_remotes", [])
        if not (0 <= row < len(remotes)) or not self.remote_table.selectionModel().hasSelection():
            error(self, "请先选中一条云端备份。")
            return
        password = self._backup_password()
        if password is None:
            return
        self._restore_named(remotes[row].name, self._remote_settings(), password)

    def _restore_named(self, name: str, settings, password: str) -> None:
        if not confirm(self, f"用云端备份「{name}」替换本机数据库？\n\n"
                             "恢复前会先复制一份本机副本到 backups 目录；\n"
                             "校验失败会原子回滚，不会留下半成品。",
                       title="恢复云端备份"):
            return
        self.ctx.checkpoint()
        self.ctx.close()

        def job():
            return self.ctx.manager.restore(settings, name, password)

        def done(result):
            self.ctx.open_database(self.ctx.db_path)
            self._fill_all()
            toast(self, "已从云端恢复", tone="success")
            info(self, "恢复完成。\n本机还原点：" + str(result.get("local_backup", "—")))

        self._run(job, "恢复完成", on_done=done)

    # ------------------------------------------------------------ 安全

    # ------------------------------------------------------------------

    def _fill_all(self) -> None:
        self._fill_data_tab()
        self._fill_appearance()
        self._fill_webdav()
        self._fill_fx_tab()
        self._fill_backup_tab()

    def refresh(self) -> None:
        self._fill_all()


def _display(value) -> str:
    """把字段值渲染成人能读的一行。"""
    if value is None:
        return "（空）"
    if isinstance(value, bool):
        return "是" if value else "否"
    if isinstance(value, float):
        return f"{value:g}"
    text = str(value)
    return text if text else "（空）"
