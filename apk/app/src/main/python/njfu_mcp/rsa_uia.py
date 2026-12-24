"""统一身份认证 RSA 密码加密（兼容前端 security.js 分块十六进制格式）。"""

from __future__ import annotations

import re
from typing import Optional

DEFAULT_EXPONENT_HEX = "010001"
DEFAULT_MODULUS_HEX = (
    "008aed7e057fe8f14c73550b0e6467b023616ddc8fa91846d2613cdb7f7621e3"
    "cada4cd5d812d627af6b87727ade4e26d26208b7326815941492b2204c3167ab"
    "2d53df1e3a2c9153bdb7c8c2e968df97a5e7e01cc410f92c4c2c2fba529b3ee9"
    "88ebc1fca99ff5119e036d732c368acf8beba01aa2fdafa45b21e4de4928d0d403"
)

_KEYPAIR_RE = re.compile(
    r'RSAUtils\.getKeyPair\(\s*["\']([0-9a-fA-F]+)["\']\s*,\s*["\'][^"\']*["\']\s*,\s*["\']([0-9a-fA-F]+)["\']\s*\)'
)


def extract_keypair_from_js(js_text: str) -> Optional[tuple[str, str]]:
    """从 login.js 动态提取 (exponent_hex, modulus_hex)，提取不到返回 None。"""
    m = _KEYPAIR_RE.search(js_text or "")
    if not m:
        return None
    return m.group(1), m.group(2)


def _bi_high_index(value: int) -> int:
    """以 2^16 为基数时的最高非零位下标。"""
    if value <= 0:
        return 0
    return (value.bit_length() - 1) // 16


def _bi_to_hex(value: int) -> str:
    """从最高非零 16-bit 字到低位输出 4 位小写十六进制。"""
    if value <= 0:
        return "0000"
    hi = _bi_high_index(value)
    return "".join(f"{(value >> (16 * k)) & 0xFFFF:04x}" for k in range(hi, -1, -1))


def encrypt_password(
    password: str,
    exponent_hex: str = DEFAULT_EXPONENT_HEX,
    modulus_hex: str = DEFAULT_MODULUS_HEX,
) -> str:
    """按 16-bit 小端分块加密密码并输出空格分隔的十六进制块。"""
    if not password:
        raise ValueError("密码不能为空")
    e = int(exponent_hex, 16)
    n = int(modulus_hex, 16)
    chunk_size = 2 * _bi_high_index(n)
    if chunk_size <= 0:
        raise ValueError("无效的 RSA 模数")

    codes = [ord(ch) for ch in password]
    while len(codes) % chunk_size != 0:
        codes.append(0)

    blocks_hex: list[str] = []
    for i in range(0, len(codes), chunk_size):
        block = 0
        for j in range(0, chunk_size, 2):
            digit = codes[i + j] + (codes[i + j + 1] << 8)
            block += digit << (16 * (j // 2))
        crypt = pow(block, e, n)
        blocks_hex.append(_bi_to_hex(crypt))
    return " ".join(blocks_hex)
