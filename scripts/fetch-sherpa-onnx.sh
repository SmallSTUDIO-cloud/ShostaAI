#!/usr/bin/env bash
# Downloads the pre-built sherpa-onnx Android shared libraries (Apache-2.0)
# and installs them into app/src/main/jniLibs/<abi>/.
#
# The JNI surface (CMake-built llama.cpp engine) is untouched; these are
# ADDITIONAL prebuilt libraries used exclusively by the offline voice
# engine (Chunk 6). Nothing else links them.
#
# Usage: bash scripts/fetch-sherpa-onnx.sh
set -euo pipefail

VERSION="2.0.4"
URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VERSION}/sherpa-onnx-v${VERSION}-android.tar.bz2"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${ROOT}/app/src/main/jniLibs"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP}"' EXIT

echo "fetching ${URL}"
curl -fL --retry 5 --retry-delay 5 -o "${TMP}/android.tar.bz2" "${URL}"
mkdir -p "${TMP}/x"
tar -xjf "${TMP}/android.tar.bz2" -C "${TMP}/x"

declare -A INSTALLED=()
for abi in arm64-v8a armeabi-v7a; do
    mkdir -p "${DEST}/${abi}"
    # The archive ships one directory per ABI; locate the ABI folder by name.
    abi_dir="$(find "${TMP}/x" -type d -name "${abi}" | head -n 1 || true)"
    if [ -z "${abi_dir}" ]; then
        # Some layouts nest libs directly; fall back to scanning for the JNI lib.
        abi_dir="$(find "${TMP}/x" -type f -name 'libsherpa-onnx-jni.so' -path "*${abi}*" -printf '%h\n' 2>/dev/null | head -n 1 || true)"
    fi
    if [ -z "${abi_dir}" ]; then
        echo "error: no prebuilt libraries found for ${abi} in the release archive" >&2
        exit 1
    fi
    copied=0
    while IFS= read -r -d '' so; do
        cp "${so}" "${DEST}/${abi}/$(basename "${so}")"
        copied=$((copied + 1))
    done < <(find "${abi_dir}" -maxdepth 1 -type f -name 'lib*.so' -print0)
    ls -la "${DEST}/${abi}/"
    INSTALLED[${abi}]=${copied}
done

for abi in arm64-v8a armeabi-v7a; do
    n=${INSTALLED[${abi}]:-0}
    if [ "${n}" -lt 2 ]; then
        echo "error: ${abi} has only ${n} native librar(ies); expected libsherpa-onnx-jni.so + libonnxruntime.so" >&2
        exit 1
    fi
done
echo "OK: sherpa-onnx ${VERSION} native libraries installed to ${DEST}"
