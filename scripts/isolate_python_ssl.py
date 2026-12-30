"""ARM64 Chaquopy workaround for MediaTek SSL symbol collisions."""
import os
import sys
from pathlib import Path
from zipfile import ZipFile

try:
    import lief
except ImportError:
    raise SystemExit("Install the ARM64 build dependency with python3 -m pip install lief==1.0.0") from None

NAMES = {"SSL_ctrl": "ALA_ctrl", "SSL_CTX_ctrl": "ALA_CTX_ctrl"}


def isolate(data, imported):
    binary = lief.ELF.parse(data)
    for old, new in NAMES.items():
        symbol = binary.get_dynamic_symbol(old)
        if symbol is None or symbol.imported != imported or binary.has_dynamic_symbol(new):
            raise ValueError(f"Unexpected Chaquopy symbol layout for {old}")
        symbol.name = new
    # Rebuild the dynamic string table and both ELF symbol hash tables together.
    output = bytes(binary.write_to_bytes())
    check = lief.ELF.parse(output)
    for old, new in NAMES.items():
        if check.has_dynamic_symbol(old) or check.get_dynamic_symbol(new).imported != imported:
            raise ValueError(f"Failed to isolate {old}")
    return output


def patch(path):
    temporary = path.with_suffix(".isolated")
    if path.suffix == ".so":
        temporary.write_bytes(isolate(path.read_bytes(), False))
    else:
        with ZipFile(path) as source, ZipFile(temporary, "w") as target:
            module = source.getinfo("_ssl.cpython-312.so")
            for item in source.infolist():
                data = source.read(item)
                if item == module:
                    data = isolate(data, True)
                target.writestr(item, data)
    os.replace(temporary, path)


if __name__ == "__main__":
    patch(Path(sys.argv[1]))
