#!/usr/bin/env python3
"""
Kestrel 16KB ELF Alignment Verifier (Android 15+ Compliance Gate).

Parses ELF64 program headers natively using Python stdlib (no external readelf
required) and verifies every PT_LOAD segment has p_align >= 16384 (16KB).
"""

from __future__ import annotations

import os
import struct
import sys
from pathlib import Path

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
PT_LOAD = 1
MIN_PAGE_ALIGN = 16384


def check_elf_16kb(path: Path) -> tuple[bool, str]:
    with path.open("rb") as f:
        header = f.read(64)
        if len(header) < 64 or header[:4] != ELF_MAGIC:
            return True, "skip (not ELF)"

        ei_class = header[4]
        ei_data = header[5]
        if ei_class != ELFCLASS64 or ei_data != ELFDATA2LSB:
            return False, f"unsupported ELF class/endian (class={ei_class}, data={ei_data})"

        # ELF64 header fields (little-endian)
        e_phoff = struct.unpack_from("<Q", header, 32)[0]
        e_phentsize = struct.unpack_from("<H", header, 54)[0]
        e_phnum = struct.unpack_from("<H", header, 56)[0]

        if e_phnum == 0 or e_phentsize < 56:
            return False, f"invalid program header table (phnum={e_phnum}, phentsize={e_phentsize})"

        min_align: int | None = None
        load_count = 0

        for idx in range(e_phnum):
            f.seek(e_phoff + idx * e_phentsize)
            phdr = f.read(56)
            if len(phdr) < 56:
                return False, f"truncated program header #{idx}"

            p_type, _p_flags, _p_offset, _p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = (
                struct.unpack("<IIQQQQQQ", phdr)
            )
            if p_type == PT_LOAD:
                load_count += 1
                if min_align is None or p_align < min_align:
                    min_align = p_align

        if load_count == 0 or min_align is None:
            return False, "no PT_LOAD segments found"

        if min_align < MIN_PAGE_ALIGN or (min_align % MIN_PAGE_ALIGN) != 0:
            return False, f"FAIL: min PT_LOAD p_align={min_align} (< {MIN_PAGE_ALIGN})"

        return True, f"OK ({load_count} PT_LOAD segments, min p_align={min_align})"


def scan_target(target: Path) -> int:
    if not target.exists():
        print(f"[ERROR] Path does not exist: {target}", file=sys.stderr)
        return 2

    files: list[Path] = []
    if target.is_file():
        files.append(target)
    else:
        for root, _, filenames in os.walk(target):
            for name in filenames:
                p = Path(root) / name
                if p.suffix in (".so", "") or ".so." in name:
                    files.append(p)

    failures = 0
    checked = 0
    for fpath in sorted(files):
        ok, msg = check_elf_16kb(fpath)
        if msg.startswith("skip"):
            continue
        checked += 1
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {fpath} -> {msg}")
        if not ok:
            failures += 1

    print(f"\nSummary: checked {checked} ELF64 binary/library file(s), {failures} failure(s).")
    return 1 if failures > 0 else 0


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: verify_16kb_alignment.py <file-or-directory> [...]", file=sys.stderr)
        return 2

    rc = 0
    for arg in sys.argv[1:]:
        code = scan_target(Path(arg))
        if code != 0:
            rc = code
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
