#!/usr/bin/env python3
"""Self-test for verify_16kb_alignment.py using synthetic ELF64 headers."""

import struct
import tempfile
from pathlib import Path

from verify_16kb_alignment import check_elf_16kb


def make_synthetic_elf64(p_align: int) -> bytes:
    # 64-byte ELF64 header + 1 x 56-byte PT_LOAD program header
    e_ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    ehdr = e_ident + struct.pack(
        "<HHIQQQIHHHHHH",
        3,    # ET_DYN
        183,  # EM_AARCH64
        1,    # EV_CURRENT
        0,    # e_entry
        64,   # e_phoff
        0,    # e_shoff
        0,    # e_flags
        64,   # e_ehsize
        56,   # e_phentsize
        1,    # e_phnum
        0,    # e_shentsize
        0,    # e_shnum
        0,    # e_shstrndx
    )
    phdr = struct.pack(
        "<IIQQQQQQ",
        1,        # PT_LOAD
        5,        # PF_R | PF_X
        0,        # p_offset
        0,        # p_vaddr
        0,        # p_paddr
        4096,     # p_filesz
        4096,     # p_memsz
        p_align,  # p_align
    )
    return ehdr + phdr


def main() -> None:
    with tempfile.TemporaryDirectory() as td:
        bad_so = Path(td) / "libbad_4kb.so"
        good_so = Path(td) / "libgood_16kb.so"
        good64_so = Path(td) / "libgood_64kb.so"

        bad_so.write_bytes(make_synthetic_elf64(4096))
        good_so.write_bytes(make_synthetic_elf64(16384))
        good64_so.write_bytes(make_synthetic_elf64(65536))

        ok_bad, msg_bad = check_elf_16kb(bad_so)
        ok_16, msg_16 = check_elf_16kb(good_so)
        ok_64, msg_64 = check_elf_16kb(good64_so)

        assert not ok_bad, f"Expected 4KB ELF to FAIL, got: {msg_bad}"
        assert ok_16, f"Expected 16KB ELF to PASS, got: {msg_16}"
        assert ok_64, f"Expected 64KB ELF to PASS, got: {msg_64}"

        print("PASS: 4KB rejected ->", msg_bad)
        print("PASS: 16KB accepted ->", msg_16)
        print("PASS: 64KB accepted ->", msg_64)


if __name__ == "__main__":
    main()
