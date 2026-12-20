#!/usr/bin/env bash
# Verifies that the model constants baked into
# app/src/main/java/ai/shosta/app/ModelConfig.kt match the authoritative
# Hugging Face metadata for gguf/Qwen3.5-2B-GGUF / qwen3.5-2b-Q4_K_M.gguf.
#
# Three layers:
#   1. constant self-checks (exact filename/repo/size/sha/url invariants)
#   2. vendored API snapshot   scripts/fixtures/hf-tree-main-qwen35-2b.json
#      (deterministic; fetched 2026-12-03 from the HF tree API)
#   3. live HF API re-check    (3 attempts; a reachable API that DISAGREES is
#      a hard failure; an unreachable/rate-limited API is a warning, because
#      the vendored snapshot is the CI source of truth)
#
# Usage:
#   scripts/verify-model-spec.sh                       # constants vs snapshot (+live if reachable)
#   scripts/verify-model-spec.sh path/to/model.gguf    # ...and SHA-256 a local file
#
# Exits non-zero on any mismatch. Used by CI (job: model-spec).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CFG="$ROOT/app/src/main/java/ai/shosta/app/ModelConfig.kt"
FIXTURE="$ROOT/scripts/fixtures/hf-tree-main-qwen35-2b.json"
API="https://huggingface.co/api/models/gguf/Qwen3.5-2B-GGUF/tree/main"

fail=0
warn() { echo "WARN: $*" >&2; }
err()  { echo "FAIL: $*" >&2; fail=1; }
ok()   { echo "ok:   $*"; }

check_against_metadata() {
    # $1 = size, $2 = sha256, $3 = source label
    if [ "$1" = "1312164352" ]; then ok "$3 size     = $1 bytes (matches spec)"
    else err "$3 size $1 != spec 1312164352"; fi
    if [ "$2" = "9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d" ]; then
        ok "$3 sha256   = $2 (matches spec)"
    else
        err "$3 sha256 $2 != spec 9a3d0aa6c920f096441139b6a254542da855223fdad06855ea00c6c087fd713d"
    fi
}

# ---------------------------------------------------------------- 1. constants
[ -f "$CFG" ] || { echo "error: $CFG not found" >&2; exit 2; }

cfg() { grep -oE "const val $1 = \"[^\"]*\"|const val $1 = [0-9_]+" "$CFG" | head -1 | sed "s/const val $1 = //; s/\"//g"; }

FILE="$(cfg FILE_NAME)";  SIZE="$(cfg SIZE_BYTES | tr -d '_')"
SHA="$(cfg SHA256)";      URL="$(cfg DOWNLOAD_URL)"
REPO="$(cfg HF_REPO)";    DISP="$(cfg DISPLAY_NAME)"
QUANT="$(cfg QUANTIZATION)"; MODEL="$(cfg MODEL_NAME)"

[ "$FILE"  = "qwen3.5-2b-Q4_K_M.gguf" ] && ok "FILE_NAME  = $FILE" || err "FILE_NAME is '$FILE' (spec: qwen3.5-2b-Q4_K_M.gguf)"
[ "$REPO"  = "gguf/Qwen3.5-2B-GGUF" ]   && ok "HF_REPO    = $REPO" || err "HF_REPO is '$REPO'"
[ "$MODEL" = "Qwen3.5-2B" ]             && ok "MODEL_NAME = $MODEL" || err "MODEL_NAME is '$MODEL'"
[ "$QUANT" = "Q4_K_M" ]                 && ok "QUANT      = $QUANT" || err "QUANTIZATION is '$QUANT'"
[ "$DISP"  = "Shosta AI" ]             && ok "DISPLAY    = $DISP" || err "DISPLAY_NAME is '$DISP' (expected Shosta AI since 0.2.0 identity scrub)"
[ "$SIZE"  = "1312164352" ]             && ok "SIZE_BYTES = $SIZE" || err "SIZE_BYTES is '$SIZE' (spec: 1312164352)"
check_against_metadata "$SIZE" "$SHA" "ModelConfig"

# DOWNLOAD_URL in ModelConfig.kt is a Kotlin string template over other
# constants; expand $HF_REPO / $FILE_NAME before comparing.
URL_EXPANDED="${URL//\$HF_REPO/$REPO}"
URL_EXPANDED="${URL_EXPANDED//\$FILE_NAME/$FILE}"
case "$URL_EXPANDED" in
    https://huggingface.co/gguf/Qwen3.5-2B-GGUF/resolve/main/qwen3.5-2b-Q4_K_M.gguf)
        ok "DOWNLOAD_URL = $URL_EXPANDED" ;;
    *) err "DOWNLOAD_URL expands to '$URL_EXPANDED' (source: '$URL')" ;;
esac
case "$URL_EXPANDED" in
    *mmproj*) err "DOWNLOAD_URL points at the vision projector - forbidden (text-only prototype)" ;;
    *)        ok "no vision-projector download (text-only)" ;;
esac
case "$SHA" in
    *[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ok "SHA256 is 64-char lowercase hex" ;;
    *) err "SHA256 is not 64-char lowercase hex" ;;
esac

# ------------------------------------------------- 2. vendored API snapshot
if [ -f "$FIXTURE" ]; then
    read -r fx_size fx_sha <<<"$(python3 - "$FIXTURE" <<'PY'
import json, sys
with open(sys.argv[1]) as fh:
    data = json.load(fh)
for e in data:
    if e.get("path") == "qwen3.5-2b-Q4_K_M.gguf":
        lfs = e.get("lfs") or {}
        print(lfs.get("size", e.get("size", -1)), lfs.get("oid", ""))
        break
else:
    print(-1, "")
PY
)"
    check_against_metadata "$fx_size" "$fx_sha" "fixture"
else
    err "vendored snapshot $FIXTURE missing"
fi

# ---------------------------------------------------- 3. live HF API (retry)
live_ok=0
if command -v curl >/dev/null 2>&1; then
    for attempt in 1 2 3; do
        if json="$(curl -fsSL --max-time 45 "$API" 2>/dev/null)"; then
            live_ok=1
            break
        fi
        echo "live check attempt $attempt failed (network/rate-limit?); retrying..." >&2
        sleep $((attempt * 5))
    done
fi

if [ "$live_ok" = "1" ]; then
    read -r hub_size hub_sha <<<"$(printf '%s' "$json" | python3 -c '
import json, sys
data = json.load(sys.stdin)
for e in data:
    if e.get("path") == "qwen3.5-2b-Q4_K_M.gguf":
        lfs = e.get("lfs") or {}
        print(lfs.get("size", e.get("size", -1)), lfs.get("oid", ""))
        break
else:
    print(-1, "")
')"
    check_against_metadata "$hub_size" "$hub_sha" "HF-live"
elif [ "$fail" = "0" ]; then
    warn "Hugging Face API unreachable from this machine - constants were verified against the vendored snapshot only"
fi

# ------------------------------------------------------ 4. optional local file
if [ $# -ge 1 ]; then
    f="$1"
    [ -f "$f" ] || { echo "error: '$f' not found" >&2; exit 2; }
    actual_size=$(stat -c %s "$f" 2>/dev/null || stat -f %z "$f")
    [ "$actual_size" = "$SIZE" ] && ok "local file size   = $actual_size" \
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