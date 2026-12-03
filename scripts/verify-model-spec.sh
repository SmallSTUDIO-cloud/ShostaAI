#!/usr/bin/env bash
# Verifies that the model constants baked into app/src/main/java/ai/shosta/app/ModelConfig.kt
# still match the authoritative Hugging Face repository metadata, and (optionally)
# hashes a local model file when given as $1.
#
# Usage:
#   scripts/verify-model-spec.sh                # check constants vs the HF API
#   scripts/verify-model-spec.sh path/to/model.gguf   # ...and SHA-256 a local file
#
# Exits non-zero on any mismatch. Used by CI (model-spec job).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CFG="$ROOT/app/src/main/java/ai/shosta/app/ModelConfig.kt"

API="https://huggingface.co/api/models/gguf/Qwen3.5-2B-GGUF/tree/main"

fail=0
err() { echo "FAIL: $*" >&2; fail=1; }
ok()  { echo "ok:   $*"; }

# ---------------------------------------------------------------- constants
[ -f "$CFG" ] || { echo "error: $CFG not found" >&2; exit 2; }

cfg_file()   { grep -oE 'const val FILE_NAME = "[^"]+"'   "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_size()   { grep -oE 'const val SIZE_BYTES = [0-9_]+'  "$CFG" | grep -oE '[0-9_]+' | tr -d '_'; }
cfg_sha()    { grep -oE 'const val SHA256 = "[0-9a-f]+"' "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_url()    { grep -oE 'const val DOWNLOAD_URL = "[^"]+"' "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_repo()   { grep -oE 'const val HF_REPO = "[^"]+"'     "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_disp()   { grep -oE 'const val DISPLAY_NAME = "[^"]+"' "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_quant()  { grep -oE 'const val QUANTIZATION = "[^"]+"' "$CFG" | sed 's/.*"\(.*\)"/\1/'; }
cfg_model()  { grep -oE 'const val MODEL_NAME = "[^"]+"'  "$CFG" | sed 's/.*"\(.*\)"/\1/'; }

FILE="$(cfg_file)";   SIZE="$(cfg_size)";  SHA="$(cfg_sha)"
URL="$(cfg_url)";     REPO="$(cfg_repo)";  DISP="$(cfg_disp)"
QUANT="$(cfg_quant)"; MODEL="$(cfg_model)"

[ "$FILE"  = "qwen3.5-2b-Q4_K_M.gguf" ]        && ok "FILE_NAME  = $FILE"        || err "FILE_NAME is '$FILE' (spec: qwen3.5-2b-Q4_K_M.gguf)"
[ "$REPO"  = "gguf/Qwen3.5-2B-GGUF" ]          && ok "HF_REPO    = $REPO"        || err "HF_REPO is '$REPO'"
[ "$MODEL" = "Qwen3.5-2B" ]                    && ok "MODEL_NAME = $MODEL"       || err "MODEL_NAME is '$MODEL'"
[ "$QUANT" = "Q4_K_M" ]                        && ok "QUANT      = $QUANT"       || err "QUANTIZATION is '$QUANT'"
[ "$DISP"  = "Qwen3.5-2B Q4_K_M" ]             && ok "DISPLAY    = $DISP"        || err "DISPLAY_NAME is '$DISP'"
[ "$SIZE"  = "1312164352" ]                    && ok "SIZE_BYTES = $SIZE"        || err "SIZE_BYTES is '$SIZE' (spec: 1312164352)"
[ "$SHA"   = "9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d" ] \
    && ok "SHA256     = $SHA" || err "SHA256 does not match the pinned spec hash"

case "$URL" in
    https://huggingface.co/gguf/Qwen3.5-2B-GGUF/resolve/main/qwen3.5-2b-Q4_K_M.gguf)
        ok "DOWNLOAD_URL = $URL" ;;
    *) err "DOWNLOAD_URL is '$URL'" ;;
esac

# The text-only prototype must NOT pull the separate vision projector file.
case "$URL" in *mmproj*) err "DOWNLOAD_URL points at the vision projector - forbidden";;
                    *) ok "no vision-projector download (text-only)" ;;
esac

# ------------------------------------------------------------- HF API check
if command -v curl >/dev/null 2>&1; then
    echo "--- querying $API"
    if json="$(curl -fsSL --max-time 60 "$API")"; then
        read -r hub_size hub_sha <<<"$(printf '%s' "$json" | python3 -c '
import json, sys
data = json.load(sys.stdin)
for e in data:
    if e.get("path") == "qwen3.5-2b-Q4_K_M.gguf":
        lfs = e.get("lfs") or {}
        print(lfs.get("size", -1), lfs.get("oid", ""))
        break
else:
    print(-1, "")
')"
        if [ "$hub_size" = "$SIZE" ]; then ok "HF size     = $hub_size bytes (matches ModelConfig)"
        else err "HF size $hub_size != ModelConfig $SIZE"; fi
        if [ "$hub_sha" = "$SHA" ]; then ok "HF sha256   = $hub_sha (matches ModelConfig)"
        else err "HF sha256 $hub_sha != ModelConfig $SHA"; fi
    else
        err "could not query the Hugging Face API (offline?); constants NOT cross-checked"
    fi
else
    err "curl not available; constants NOT cross-checked"
fi

# ------------------------------------------------------- optional local file
if [ $# -ge 1 ]; then
    f="$1"
    [ -f "$f" ] || { echo "error: '$f' not found" >&2; exit 2; }
    actual_size=$(stat -c %s "$f" 2>/dev/null || stat -f %z "$f")
    [ "$actual_size" = "$SIZE" ] && ok "local file size = $actual_size" \
        || err "local file size $actual_size != expected $SIZE"
    actual_sha=$(sha256sum "$f" 2>/dev/null | cut -d' ' -f1 || shasum -a 256 "$f" | cut -d' ' -f1)
    [ "$actual_sha" = "$SHA" ] && ok "local file sha256 = $actual_sha" \
        || err "local file sha256 $actual_sha != expected $SHA"
fi

if [ "$fail" -eq 0 ]; then
    echo "MODEL SPEC OK - ModelConfig.kt matches gguf/Qwen3.5-2B-GGUF (qwen3.5-2b-Q4_K_M.gguf)"
else
    echo "MODEL SPEC MISMATCH - see FAIL lines above" >&2
fi
exit $fail