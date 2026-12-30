"""Portable password-encrypted AI-Lamp bundles."""

import os
from contextlib import contextmanager

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt

MAGIC = b"AILAMP\x00\x01"
_SALT_SIZE = 16
_NONCE_SIZE = 12
_TAG_SIZE = 16
_BLOCK_SIZE = 1024 * 1024


def _key(password, salt):
    return Scrypt(salt=salt, length=32, n=2**16, r=8, p=2).derive(password.encode("utf-8"))


class _EncryptedWriter:
    """Allow zipfile to stream into AES-GCM as an unseekable destination."""

    def __init__(self, output, encryptor):
        self.output = output
        self.encryptor = encryptor

    def write(self, data):
        self.output.write(self.encryptor.update(data))
        return len(data)

    def flush(self):
        self.output.flush()


@contextmanager
def encrypted_zip(archive, password):
    salt, nonce = os.urandom(_SALT_SIZE), os.urandom(_NONCE_SIZE)
    header = MAGIC + salt + nonce
    encryptor = Cipher(algorithms.AES(_key(password, salt)), modes.GCM(nonce)).encryptor()
    encryptor.authenticate_additional_data(header)
    with archive.open("wb") as target:
        target.write(header)
        yield _EncryptedWriter(target, encryptor)
        target.write(encryptor.finalize())
        target.write(encryptor.tag)


def encrypt_archive(source, destination, password):
    from pathlib import Path
    from shutil import copyfileobj

    with Path(source).open("rb") as raw, encrypted_zip(Path(destination), password) as encrypted:
        copyfileobj(raw, encrypted, _BLOCK_SIZE)


def decrypt_zip(archive, destination, password):
    with archive.open("rb") as source:
        header = source.read(len(MAGIC) + _SALT_SIZE + _NONCE_SIZE)
        if not header.startswith(MAGIC) or len(header) != len(MAGIC) + _SALT_SIZE + _NONCE_SIZE:
            raise ValueError("Invalid encrypted bundle header")
        source.seek(-_TAG_SIZE, os.SEEK_END)
        end = source.tell()
        if end <= len(header):
            raise ValueError("Truncated encrypted bundle")
        tag = source.read(_TAG_SIZE)
        salt, nonce = header[len(MAGIC):-_NONCE_SIZE], header[-_NONCE_SIZE:]
        decryptor = Cipher(algorithms.AES(_key(password, salt)), modes.GCM(nonce, tag)).decryptor()
        decryptor.authenticate_additional_data(header)
        source.seek(len(header))
        try:
            with destination.open("xb") as target:
                remaining = end - len(header)
                while remaining:
                    block = source.read(min(remaining, _BLOCK_SIZE))
                    if not block:
                        raise ValueError("Truncated encrypted bundle")
                    target.write(decryptor.update(block))
                    remaining -= len(block)
                target.write(decryptor.finalize())
        except (InvalidTag, OSError, ValueError):
            destination.unlink(missing_ok=True)
            raise
