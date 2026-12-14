"""备份取回：把手机上传的加密备份变成本机可读的数据库。

## 4.0：只取回，不上传

PC 端是只读的可视化客户端——手机是唯一能写数据的端。所以这里删掉了
`upload` / `plan` / `adopt_merged`（以及它们依赖的 `make_snapshot` 与 `SyncPlan`）：
那些是「PC 也参与记账、两端互相覆盖」时代的产物。

## 恢复是可回滚的

下载（或读本地文件）→ 校验 GCM → 校验 SQLite 头 → 校验 schema 版本 →
留本机副本 → 原子替换 → 重新打开。任何一步失败都不会动到现有数据库。

## 两种来源，同一段替换逻辑

* **坚果云**（`restore`）：`list_remote` 列清单 → 下载 `.cwbackup` → 解密。
* **本地文件**（`restore_from_file`）：用户从手机导出后自己拷过来的文件。
  两种格式都接受：加密的 `.cwbackup`（要密码）与明文的 `card_wallet.db`
  （手机「导出数据」写出来的就是后者，不需要密码）——按文件头自动判别。
"""
from __future__ import annotations

import datetime
import hashlib
import json
import os
import shutil
import sqlite3
import time
from dataclasses import asdict, dataclass, field

from ..data import db as dbmod
from . import crypto
from .webdav import RemoteBackup, WebDavClient, WebDavError, WebDavSettings

SYNC_STATE_FILE = "sync_state.json"

# 用于「记录数量」摘要的关键表（跨端都是这些）
COUNT_TABLES = (
    "cards", "account_positions", "loans", "investments",
    "credit_card_statements", "statement_payments", "fx_purchase_records",
)


class SyncError(RuntimeError):
    pass


@dataclass
class DatabaseDescriptor:
    sha256: str
    size: int
    mtime_ms: int
    user_version: int
    record_counts: dict[str, int] = field(default_factory=dict)

    @property
    def modified_at(self) -> str:
        return datetime.datetime.fromtimestamp(self.mtime_ms / 1000).strftime(
            "%Y-%m-%d %H:%M:%S"
        )


def sha256_file(path: str, chunk: int = 1 << 20) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(chunk), b""):
            digest.update(block)
    return digest.hexdigest()


def describe_database(path: str) -> DatabaseDescriptor:
    counts: dict[str, int] = {}
    version = 0
    if os.path.exists(path):
        conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        try:
            version = int(conn.execute("PRAGMA user_version").fetchone()[0])
            for table in COUNT_TABLES:
                try:
                    counts[table] = int(
                        conn.execute(f"SELECT COUNT(*) FROM `{table}`").fetchone()[0]
                    )
                except sqlite3.Error:
                    counts[table] = -1  # 该版本还没有这张表
        finally:
            conn.close()
    stat = os.stat(path) if os.path.exists(path) else None
    return DatabaseDescriptor(
        sha256=sha256_file(path) if stat else "",
        size=stat.st_size if stat else 0,
        mtime_ms=int(stat.st_mtime * 1000) if stat else 0,
        user_version=version,
        record_counts=counts,
    )


def _looks_encrypted(path: str) -> bool:
    """按文件头判断是不是 `CWBACKUP3` 信封，而不是看扩展名。

    用户手上的文件可能叫任何名字（手机上导出的是 `.db`，坚果云上的是
    `.cwbackup`，也可能被改过名）。唯一可信的事实是文件开头的这几个字节。
    """
    try:
        with open(path, "rb") as fh:
            return fh.read(len(crypto.MAGIC)) == crypto.MAGIC
    except OSError:
        return False


class CloudBackupManager:
    def __init__(self, db_path: str, data_dir: str,
                 client_factory=None) -> None:
        self.db_path = db_path
        self.data_dir = data_dir
        self.work_dir = os.path.join(data_dir, "sync-work")
        self.backup_dir = os.path.join(data_dir, "backups")
        os.makedirs(self.work_dir, exist_ok=True)
        os.makedirs(self.backup_dir, exist_ok=True)
        self._client_factory = client_factory or (lambda settings: WebDavClient(settings))
        self._state_path = os.path.join(data_dir, SYNC_STATE_FILE)

    # ------------------------------------------------------------ client

    def client(self, settings: WebDavSettings) -> WebDavClient:
        return self._client_factory(settings)

    # ------------------------------------------------------------- state

    def load_state(self) -> dict:
        if not os.path.exists(self._state_path):
            return {}
        try:
            with open(self._state_path, encoding="utf-8") as fh:
                return json.load(fh)
        except (OSError, json.JSONDecodeError):
            return {}

    def save_state(self, **updates) -> None:
        state = self.load_state()
        state.update(updates)
        tmp = self._state_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(state, fh, ensure_ascii=False, indent=2)
        os.replace(tmp, self._state_path)

    # ------------------------------------------------------------ backup

    @staticmethod
    def backup_name(now: float | None = None) -> str:
        stamp = datetime.datetime.fromtimestamp(now or time.time()).strftime(
            "%Y%m%d-%H%M%S"
        )
        return f"CardWallet-{stamp}.cwbackup"

    def list_remote(self, settings: WebDavSettings) -> list[RemoteBackup]:
        return self.client(settings).list()

    def inspect_remote(self, settings: WebDavSettings, name: str,
                       backup_password: str) -> tuple[DatabaseDescriptor, str]:
        """下载并解密远端备份，返回其数据库摘要与**明文临时文件路径**。

        调用方负责删除第二个返回值；`restore` 会把明文交给 `_adopt` 并删掉。
        """
        local_blob = os.path.join(self.work_dir, f"inspect-{int(time.time()*1000)}.cwbackup")
        plain = local_blob + ".db"
        try:
            self.client(settings).download(name, local_blob)
            if not _has_enough_space(self.data_dir, os.path.getsize(local_blob) * 3):
                raise SyncError("磁盘剩余空间不足，已取消恢复")
            crypto.decrypt_file(local_blob, plain, backup_password)
            _validate(plain)
            return describe_database(plain), plain
        finally:
            if os.path.exists(local_blob):
                os.remove(local_blob)

    # ---------------------------------------------------------- restore

    def restore(self, settings: WebDavSettings, name: str, backup_password: str) -> dict:
        """用云端备份替换本机数据库。失败时保持原库不动。"""
        remote_desc, plain = self.inspect_remote(settings, name, backup_password)
        return self._adopt(plain, label=name, remote=asdict(remote_desc))

    def restore_from_file(self, path: str, backup_password: str = "") -> dict:
        """用**本地文件**替换本机数据库。

        加密的 `.cwbackup` 需要密码；明文 `.db`（手机「导出数据」的产物）
        不需要——按文件头自动判别，不去猜扩展名。
        """
        if not os.path.exists(path):
            raise SyncError(f"文件不存在：{path}")
        work = os.path.join(
            self.work_dir, f"local-{int(time.time()*1000)}.db")
        plain = work
        try:
            if _looks_encrypted(path):
                if not backup_password:
                    raise SyncError("这是一份加密备份，需要填写备份密码")
                if not _has_enough_space(self.data_dir, os.path.getsize(path) * 3):
                    raise SyncError("磁盘剩余空间不足，已取消恢复")
                crypto.decrypt_file(path, plain, backup_password)
            else:
                _validate(path)
                shutil.copy2(path, plain)
            desc = describe_database(plain)
        except BaseException:
            if os.path.exists(plain):
                os.remove(plain)
            raise
        return self._adopt(plain, label=os.path.basename(path),
                           remote=asdict(desc))

    # ------------------------------------------------------------ 内部

    def _adopt(self, plain: str, *, label: str, remote: dict) -> dict:
        """把一份**已解密的合法 SQLite 库**原子替换成本机数据库。

        失败时从安全副本回滚；成功后就地走一次正常打开流程——版本不对就当场报错，
        本机数据库保持在（已回滚的）打开前状态，绝不会留下一个读到一半的库。
        """
        source_bytes = os.path.getsize(plain) if os.path.exists(plain) else 0
        if source_bytes and not _has_enough_space(self.data_dir, source_bytes * 3):
            os.remove(plain)
            raise SyncError("磁盘剩余空间不足，已取消恢复")

        safety = dbmod.make_safety_backup(self.db_path, self.backup_dir,
                                          tag="pre-restore")
        original_sha = sha256_file(self.db_path) if os.path.exists(self.db_path) else ""

        staged = self.db_path + ".restore-tmp"
        try:
            shutil.copy2(plain, staged)
            # 替换前先清掉 WAL/SHM，避免旧日志被新库误读
            for suffix in ("-wal", "-shm"):
                side = self.db_path + suffix
                if os.path.exists(side):
                    os.remove(side)
            os.replace(staged, self.db_path)
        except BaseException:
            # 回滚：把安全副本放回去
            if os.path.exists(staged):
                os.remove(staged)
            if safety and original_sha:
                shutil.copy2(safety, self.db_path)
            raise
        finally:
            if os.path.exists(plain):
                os.remove(plain)

        conn, info = dbmod.open_database(self.db_path, backup_dir=self.backup_dir)
        conn.close()

        self.save_state(
            last_synced_remote=label,
            last_synced_local_sha256=sha256_file(self.db_path),
            last_synced_at=datetime.datetime.now().isoformat(timespec="seconds"),
        )
        return {
            "name": label,
            "safety_backup": safety,
            "remote": remote,
            "upgrade": info,
        }


def _validate(plain: str) -> None:
    """解密后（或明文读入前）的第一道闸门：是 SQLite，且版本是本端能打开的。

    CardWallet 同代的旧版（v1）放行——替换后由 `open_database` 迁移；
    跨代旧版（v6~v30）与将来更高的版本一律在**替换本机数据库之前**拒绝掉：
    替换之后再报「打不开」只会让用户既丢了原来的库、又没得看。
    这一刀必须在 `restore` 的早期——此时本机数据库还一个字节都没动。
    """
    if not dbmod.is_sqlite_file(plain):
        raise SyncError("备份解密后不是合法 SQLite 文件")
    try:
        dbmod.check_version(plain)
    except dbmod.UnsupportedDatabaseVersion as exc:
        # 文案只有一份（`data/db.py`），别在这里另写一套——两边说法不一致时
        # 用户会照着更错的那个去折腾。
        raise SyncError(str(exc)) from exc


def _has_enough_space(path: str, needed: int) -> bool:
    try:
        usage = shutil.disk_usage(path)
    except OSError:
        return True  # 取不到就不阻塞用户，靠后续写入失败兜底
    return usage.free > needed
