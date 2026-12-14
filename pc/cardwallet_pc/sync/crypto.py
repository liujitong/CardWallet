"""跨端加密备份格式 `CWBACKUP3`。

与 Android `data/backup/BackupCrypto.kt` **逐字节兼容**，文件布局：

===========  ======  ==================================================
偏移          长度     内容
===========  ======  ==================================================
0            9       ASCII ``CWBACKUP3``（同时作为 GCM 的 AAD）
9            4       大端无符号整数：PBKDF2 迭代次数（当前 210000）
13           16      随机 salt
29           12      随机 GCM IV（nonce）
41           余下     AES-256-GCM 密文 + 16 字节认证标签
===========  ======  ==================================================

* KDF：PBKDF2-HMAC-SHA256，输出 256 位密钥；
* 密码以 UTF-8 编码参与 KDF（对应 Java 的 ``PBEKeySpec(CharArray)``）；
* 标签长度 128 位 —— 与 Java 的 ``GCMParameterSpec(128, iv)`` 一致。

任何一处不一致都会导致「手机备的份电脑打不开」。`tests/test_crypto.py` 用固定
测试向量、以及真机/模拟器产出的文件来锁死这几点。
"""
from __future__ import annotations

import os
import struct

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.hashes import SHA256
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

MAGIC = b"CWBACKUP3"
ITERATIONS = 210_000
SALT_SIZE = 16
IV_SIZE = 12
HEADER_SIZE = len(MAGIC) + 4 + SALT_SIZE + IV_SIZE  # 41
TAG_SIZE = 16
MIN_PASSWORD_LENGTH = 8

# Android 侧对迭代次数做了合理性校验，PC 端保持一致，避免读入异常文件
MIN_ITERATIONS = 100_000
MAX_ITERATIONS = 1_000_000


class BackupCryptoError(ValueError):
    """备份格式/密码问题。信息里**不含**任何密码或数据库内容。"""


def derive_key(password: str, salt: bytes, iterations: int) -> bytes:
    kdf = PBKDF2HMAC(algorithm=SHA256(), length=32, salt=salt, iterations=iterations)
    return kdf.derive(password.encode("utf-8"))


def _require_password(password: str) -> None:
    if len(password) < MIN_PASSWORD_LENGTH:
        raise BackupCryptoError(f"备份密码至少需要 {MIN_PASSWORD_LENGTH} 位")


def encrypt_bytes(plaintext: bytes, password: str, *,
                  iterations: int = ITERATIONS,
                  salt: bytes | None = None,
                  iv: bytes | None = None) -> bytes:
    """把数据库字节加密成 `.cwbackup` 内容。salt/iv 可注入以便复现测试向量。"""
    _require_password(password)
    salt = salt if salt is not None else os.urandom(SALT_SIZE)
    iv = iv if iv is not None else os.urandom(IV_SIZE)
    if len(salt) != SALT_SIZE:
        raise BackupCryptoError("salt 长度必须是 16 字节")
    if len(iv) != IV_SIZE:
        raise BackupCryptoError("IV 长度必须是 12 字节")

    key = derive_key(password, salt, iterations)
    try:
        ciphertext = AESGCM(key).encrypt(iv, plaintext, MAGIC)
    finally:
        key = b"\x00" * 32  # noqa: F841 - 显式丢弃引用，减少密钥在内存中的驻留
    return b"".join([MAGIC, struct.pack(">I", iterations), salt, iv, ciphertext])


def decrypt_bytes(blob: bytes, password: str) -> bytes:
    """解密 `.cwbackup` 内容；密码错误或文件被篡改时抛 `BackupCryptoError`。"""
    _require_password(password)
    if len(blob) < HEADER_SIZE + TAG_SIZE:
        raise BackupCryptoError("备份文件不完整（长度不足）")
    if blob[: len(MAGIC)] != MAGIC:
        raise BackupCryptoError("不是 CardWallet 3.0 加密备份")

    (iterations,) = struct.unpack(">I", blob[len(MAGIC): len(MAGIC) + 4])
    if not MIN_ITERATIONS <= iterations <= MAX_ITERATIONS:
        raise BackupCryptoError("备份加密参数无效")

    pos = len(MAGIC) + 4
    salt = blob[pos: pos + SALT_SIZE]
    iv = blob[pos + SALT_SIZE: pos + SALT_SIZE + IV_SIZE]
    ciphertext = blob[HEADER_SIZE:]

    key = derive_key(password, salt, iterations)
    try:
        return AESGCM(key).decrypt(iv, ciphertext, MAGIC)
    except Exception as exc:  # noqa: BLE001 - InvalidTag / 各种底层异常统一处理
        raise BackupCryptoError("备份密码错误或文件已损坏") from exc
    finally:
        key = b"\x00" * 32  # noqa: F841


def read_header(blob: bytes) -> dict:
    """只读文件头（不解密），用于在输入密码前展示来源与参数。"""
    if len(blob) < HEADER_SIZE:
        raise BackupCryptoError("备份文件不完整（长度不足）")
    if blob[: len(MAGIC)] != MAGIC:
        raise BackupCryptoError("不是 CardWallet 3.0 加密备份")
    (iterations,) = struct.unpack(">I", blob[len(MAGIC): len(MAGIC) + 4])
    return {
        "magic": MAGIC.decode("ascii"),
        "iterations": iterations,
        "salt_hex": blob[len(MAGIC) + 4: len(MAGIC) + 4 + SALT_SIZE].hex(),
        "iv_hex": blob[len(MAGIC) + 4 + SALT_SIZE: HEADER_SIZE].hex(),
        "ciphertext_bytes": len(blob) - HEADER_SIZE,
    }


# ------------------------------------------------------------------ files

def encrypt_file(source_path: str, output_path: str, password: str) -> int:
    with open(source_path, "rb") as fh:
        plaintext = fh.read()
    blob = encrypt_bytes(plaintext, password)
    tmp = output_path + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(blob)
    os.replace(tmp, output_path)
    return len(blob)


def decrypt_file(input_path: str, output_path: str, password: str) -> int:
    with open(input_path, "rb") as fh:
        blob = fh.read()
    plaintext = decrypt_bytes(blob, password)
    tmp = output_path + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(plaintext)
    os.replace(tmp, output_path)
    return len(plaintext)
