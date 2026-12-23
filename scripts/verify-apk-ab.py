#!/usr/bin/env python3
"""Verify a built APK packages libshosta_ai.so + the voice native libraries for BOTH required ABIs.

Usage: verify-apk-ab.py path/to/app.apk

Checks the zip contents for the llama.cpp engine lib and the sherpa-onnx
voice libs for both ABIs and reads each embedded ELF header to confirm
e_machine (0x28 for ARMv7, 0xb7 for AArch64). Exits non-zero on failure.
"""
import struct
import sys
import zipfile

WANT = {
    "lib/armeabi-v7a/libshosta_ai.so": 0x28,
    "lib/arm64-v8a/libshosta_ai.so": 0xB7,
    # Offline voice engine (Chunk 6): prebuilt sherpa-onnx + onnxruntime,
    # fetched by scripts/fetch-sherpa-onnx.sh into jniLibs/ at build time.
    "lib/armeabi-v7a/libsherpa-onnx-jni.so": 0x28,
    "lib/arm64-v8a/libsherpa-onnx-jni.so": 0xB7,
    "lib/armeabi-v7a/libonnxruntime.so": 0x28,
    "lib/arm64-v8a/libonnxruntime.so": 0xB7,
}


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    apk = sys.argv[1]
    try:
        zf = zipfile.ZipFile(apk)
    except OSError as e:
        print(f"FAIL: cannot open {apk}: {e}", file=sys.stderr)
        return 1

    names = set(zf.namelist())
    failures = 0
    for path, machine in WANT.items():
        if path not in names:
            print(f"FAIL: {apk} is missing {path}", file=sys.stderr)
            failures += 1
            continue
        data = zf.read(path)[:20]
        if data[:4] != b"\x7fELF":
            print(f"FAIL: {path} is not an ELF file", file=sys.stderr)
            failures += 1
            continue
        ei_class = data[4]
        got = struct.unpack("<H", data[18:20])[0]
        want_class = 1 if machine == 0x28 else 2
        if got == machine and ei_class == want_class:
            print(f"ok:   {path} (ELF class {'64' if ei_class == 2 else '32'}, "
                  f"e_machine=0x{got:x})")
        else:
            print(f"FAIL: {path} has e_machine=0x{got:x}, expected 0x{machine:x}",
                  file=sys.stderr)
            failures += 1

    # Sanity: no unexpected extra ABI folders sneaking in.
    abis = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2})
    print(f"jni ABIs present: {abis}")
    unexpected = [a for a in abis if f"lib/{a}/" not in WANT and not a.startswith("lib/")]
    if unexpected:
        print(f"note: extra ABI directories in APK: {unexpected}", file=sys.stderr)

    if failures:
        print("APK ABI VERIFICATION FAILED", file=sys.stderr)
        return 1
    print("APK ABI VERIFICATION OK: universal APK contains both required ABIs")
    return 0


if __name__ == "__main__":
    sys.exit(main())