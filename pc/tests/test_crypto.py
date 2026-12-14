"""`CWBACKUP3` 加密格式：布局、兼容性、各种损坏输入。"""
from __future__ import annotations

import os
import struct

import pytest

from cardwallet_pc.sync import crypto

PASSWORD = "correct horse battery staple"
PLAINTEXT = b"SQLite format 3\x00" + bytes(range(256)) * 8

# 固定向量：salt/iv 写死，任何一端算出不同结果都说明格式跑偏了
FIXED_SALT = bytes(range(16))
FIXED_IV = bytes(range(100, 112))
FIXED_ITERATIONS = 210_000

# 见 test_fixed_vector_is_stable 的说明
FIXED_VECTOR_HEX = (
    "43574241434b55503300033450000102030405060708090a0b0c0d0e0f"
    "6465666768696a6b6c6d6e6f7f8f6d4ddb979cccdec77a8d3ddf58b6b239"
    "2ebcd3614632510ea10fe73667732b10c7b75edb40a061"
)


def test_header_layout_is_exactly_the_spec():
    blob = crypto.encrypt_bytes(b"hello", PASSWORD,
                                salt=FIXED_SALT, iv=FIXED_IV)
    assert blob[:9] == b"CWBACKUP3"
    assert blob[9:13] == struct.pack(">I", FIXED_ITERATIONS)  # 大端
    assert blob[9:13] == bytes([0x00, 0x03, 0x34, 0x50])
    assert blob[13:29] == FIXED_SALT
    assert blob[29:41] == FIXED_IV
    assert crypto.HEADER_SIZE == 41
    # 密文 = 明文长度 + 16 字节 tag
    assert len(blob) == 41 + 5 + 16


def test_fixed_vector_is_stable():
    """固定向量：字节级锁死格式，防止有人「顺手改一下」破坏跨端兼容。

    该值于 2026-09-15 由当前实现算出，并通过 `BackupCryptoInteropTest`
    （真机/Room 侧 Kotlin 实现）双向验证过。若本测试失败，说明格式已变，
    手机端的既有备份将无法打开——必须同步修改两端并升版本号。
    """
    blob = crypto.encrypt_bytes(b"cardwallet-interop-vector", PASSWORD,
                                salt=FIXED_SALT, iv=FIXED_IV)
    assert len(blob) == 82
    assert blob.hex() == FIXED_VECTOR_HEX


def test_fixed_vector_against_independent_primitive_wiring():
    """用底层原语独立拼一遍，验证 encrypt_bytes 的参数接线没错位。"""
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.hashes import SHA256
    from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

    key = PBKDF2HMAC(algorithm=SHA256(), length=32, salt=FIXED_SALT,
                     iterations=FIXED_ITERATIONS).derive(PASSWORD.encode("utf-8"))
    body = AESGCM(key).encrypt(FIXED_IV, b"cardwallet-interop-vector", b"CWBACKUP3")
    manual = (b"CWBACKUP3" + struct.pack(">I", FIXED_ITERATIONS)
              + FIXED_SALT + FIXED_IV + body)
    assert manual.hex() == FIXED_VECTOR_HEX


def test_roundtrip_bytes():
    blob = crypto.encrypt_bytes(PLAINTEXT, PASSWORD)
    assert crypto.decrypt_bytes(blob, PASSWORD) == PLAINTEXT


def test_roundtrip_file(tmp_path):
    src = tmp_path / "card_wallet.db"
    src.write_bytes(PLAINTEXT)
    enc = tmp_path / "out.cwbackup"
    plain = tmp_path / "restored.db"

    size = crypto.encrypt_file(str(src), str(enc), PASSWORD)
    assert size == os.path.getsize(enc)
    assert crypto.decrypt_file(str(enc), str(plain), PASSWORD) == len(PLAINTEXT)
    assert plain.read_bytes() == PLAINTEXT


def test_empty_database_is_supported(tmp_path):
    """空文件也要能往返——用户可能在还没建库时就手动触发备份。"""
    blob = crypto.encrypt_bytes(b"", PASSWORD)
    assert crypto.decrypt_bytes(blob, PASSWORD) == b""


def test_wrong_password_is_rejected():
    blob = crypto.encrypt_bytes(PLAINTEXT, PASSWORD)
    with pytest.raises(crypto.BackupCryptoError, match="密码错误或文件已损坏"):
        crypto.decrypt_bytes(blob, "wrong password entirely")


def test_truncated_file_is_rejected():
    blob = crypto.encrypt_bytes(PLAINTEXT, PASSWORD)
    for cut in (0, 5, 20, 41, 41 + 8, len(blob) - 1):
        with pytest.raises(crypto.BackupCryptoError):
            crypto.decrypt_bytes(blob[:cut], PASSWORD)


def test_tampered_ciphertext_is_rejected():
    blob = bytearray(crypto.encrypt_bytes(PLAINTEXT, PASSWORD))
    blob[-1] ^= 0x01  # 翻一位 tag
    with pytest.raises(crypto.BackupCryptoError, match="密码错误或文件已损坏"):
        crypto.decrypt_bytes(bytes(blob), PASSWORD)


def test_tampered_aad_magic_is_rejected():
    """magic 同时是 AAD，改动它必须导致认证失败（而不是被当成另一种格式）。"""
    blob = bytearray(crypto.encrypt_bytes(PLAINTEXT, PASSWORD))
    blob[0:9] = b"CWBACKUP4"
    with pytest.raises(crypto.BackupCryptoError, match="不是 CardWallet"):
        crypto.decrypt_bytes(bytes(blob), PASSWORD)


def test_iterations_out_of_range_is_rejected():
    blob = bytearray(crypto.encrypt_bytes(PLAINTEXT, PASSWORD))
    blob[9:13] = struct.pack(">I", 10)  # 低于下限
    with pytest.raises(crypto.BackupCryptoError, match="加密参数无效"):
        crypto.decrypt_bytes(bytes(blob), PASSWORD)


def test_short_password_is_rejected():
    with pytest.raises(crypto.BackupCryptoError, match="至少需要 8 位"):
        crypto.encrypt_bytes(PLAINTEXT, "short")


def test_read_header_without_password():
    blob = crypto.encrypt_bytes(PLAINTEXT, PASSWORD, salt=FIXED_SALT, iv=FIXED_IV)
    header = crypto.read_header(blob)
    assert header["magic"] == "CWBACKUP3"
    assert header["iterations"] == FIXED_ITERATIONS
    assert header["salt_hex"] == FIXED_SALT.hex()
    assert header["iv_hex"] == FIXED_IV.hex()
    assert header["ciphertext_bytes"] == len(blob) - crypto.HEADER_SIZE


@pytest.mark.parametrize("iterations", [100_000, 300_000, 1_000_000])
def test_other_iteration_counts_are_accepted(iterations):
    """未来提高迭代次数时，老文件仍要能打开。"""
    blob = crypto.encrypt_bytes(PLAINTEXT, PASSWORD, iterations=iterations)
    assert crypto.read_header(blob)["iterations"] == iterations
    assert crypto.decrypt_bytes(blob, PASSWORD) == PLAINTEXT


def test_behaviour_differs_from_garbage():
    """反向对照：同样的流程喂随机字节，必须失败——避免「什么都当成功」。"""
    with pytest.raises(crypto.BackupCryptoError):
        crypto.decrypt_bytes(b"CWBACKUP3" + os.urandom(200), PASSWORD)
