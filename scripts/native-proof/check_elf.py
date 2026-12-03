#!/usr/bin/env python3
"""Verify ELF machine type of shared libraries in a directory.

Usage: check_elf.py <armv7|aarch64> <dir>

Fails (exit 1) if any lib*.so* regular file in <dir> is missing, is not a
shared object, or has the wrong e_machine (0x28 for 32-bit ARM, 0xb7 for
AArch64). This is the automated half of the phase-1 native proof: it shows
the cross-compiled llama.cpp binaries really target the required ISA.
"""
import struct
import sys
from pathlib import Path

EXPECTED = {
    "armv7": 0x28,    # EM_ARM
    "aarch64": 0xB7,  # EM_AARCH64
}

NAMES = {0x28: "ARM (32-bit)", 0xB7: "AArch64"}


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    arch, directory = sys.argv[1], Path(sys.argv[2])
    if arch not in EXPECTED:
        print(f"unknown arch '{arch}' (want armv7|aarch64)", file=sys.stderr)
        return 2
    if not directory.is_dir():
        print(f"not a directory: {directory}", file=sys.stderr)
        return 2

    want = EXPECTED[arch]
    libs = sorted(
        p for p in directory.iterdir()
        if p.name.startswith("lib") and ".so" in p.name and p.is_file() and not p.is_symlink()
    )
    if not libs:
        print(f"no shared libraries found in {directory}", file=sys.stderr)
        return 1

    failures = 0
    for p in libs:
        data = p.read_bytes()[:20]
        if data[:4] != b"\x7fELF":
            print(f"FAIL {p.name}: not an ELF file", file=sys.stderr)
            failures += 1
            continue
        ei_class = data[4]
        machine = struct.unpack("<H", data[18:20])[0]
        want_class = 1 if arch == "armv7" else 2
        status = "ok" if (machine == want and ei_class == want_class) else "FAIL"
        if status == "FAIL":
            failures += 1
        print(
            f"{status} {p.name}: ELF class={'64' if ei_class == 2 else '32'} "
            f"e_machine=0x{machine:x} ({NAMES.get(machine, 'unknown')}) "
            f"[expected 0x{want:x}]"
        )

    if failures:
        print(f"{failures} library/libraries failed verification", file=sys.stderr)
        return 1
    print(f"ALL OK: {len(libs)} libraries target {arch}")
    return 0


if __name__ == "__main__":
    sys.exit(main())