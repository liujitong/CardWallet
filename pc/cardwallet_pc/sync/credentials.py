"""同步凭据的存取：一律走系统钥匙串，绝不落明文文件。

* Windows：Credential Manager
* macOS：Keychain
* Linux：Secret Service（gnome-keyring / KWallet）

若系统钥匙串不可用（例如精简容器、无桌面会话的服务器），`available()` 返回 False，
上层必须**拒绝保存**并提示用户，而不是退回明文——见 `CredentialStore.save()`。
"""
from __future__ import annotations

import json
from dataclasses import asdict, dataclass

SERVICE_NAME = "CardWallet-PC"
_ACCOUNT = "webdav"

try:
    import keyring  # type: ignore
    from keyring.errors import KeyringError  # type: ignore
except Exception:  # pragma: no cover - 依赖缺失时整体降级
    keyring = None

    class KeyringError(Exception):
        pass


class CredentialError(RuntimeError):
    pass


@dataclass
class SyncCredentials:
    server_url: str = "https://dav.jianguoyun.com/dav/"
    remote_folder: str = "CardWallet/Backups"
    username: str = ""
    app_password: str = ""
    backup_password: str = ""

    def public(self) -> dict:
        """用于界面展示/日志的脱敏视图——**永远不要**把密码塞进这里。"""
        data = asdict(self)
        for key in ("app_password", "backup_password"):
            data[key] = "••••••" if data[key] else ""
        return data


def available() -> bool:
    """系统钥匙串是否可用。"""
    if keyring is None:
        return False
    try:
        backend = keyring.get_keyring()
        name = type(backend).__name__
        # 这几个是 keyring 的「无持久化」占位后端，等价于不可用
        if name in ("FailKeyring", "NoKeyringError", "ChainerBackend"):
            return name != "FailKeyring"
        return "fail" not in name.lower()
    except Exception:  # noqa: BLE001
        return False


def backend_name() -> str:
    if keyring is None:
        return "不可用（未安装 keyring）"
    try:
        return type(keyring.get_keyring()).__name__
    except Exception:  # noqa: BLE001
        return "不可用"


class CredentialStore:
    """读写整组同步凭据（JSON 序列化后整体存入钥匙串一条记录）。"""

    def __init__(self, service: str = SERVICE_NAME, account: str = _ACCOUNT) -> None:
        self.service = service
        self.account = account

    def load(self) -> SyncCredentials:
        if not available():
            return SyncCredentials()
        try:
            raw = keyring.get_password(self.service, self.account)
        except KeyringError:
            return SyncCredentials()
        if not raw:
            return SyncCredentials()
        try:
            return SyncCredentials(**json.loads(raw))
        except Exception:  # noqa: BLE001 - 结构变更/损坏时按空处理，不抛给界面
            return SyncCredentials()

    def save(self, creds: SyncCredentials) -> None:
        if not available():
            raise CredentialError(
                "系统钥匙串不可用，无法安全保存密码。已拒绝写入明文配置。"
                f"（当前后端：{backend_name()}）"
            )
        try:
            keyring.set_password(self.service, self.account,
                                 json.dumps(asdict(creds), ensure_ascii=False))
        except KeyringError as exc:
            raise CredentialError(f"写入系统钥匙串失败：{type(exc).__name__}") from exc

    def clear(self) -> None:
        if not available():
            return
        try:
            keyring.delete_password(self.service, self.account)
        except Exception:  # noqa: BLE001 - 不存在时忽略
            pass


def public_view(creds: SyncCredentials) -> dict:
    return creds.public()
