#!/usr/bin/env bash
#
# Fetch the LOBSTER sample dataset (AAPL, 2012-06-21, level 10) into data/raw/.
#
# Sourcing, in order of preference:
#   1. A zip you placed in the target directory yourself (from lobsterdata.com).
#   2. The historical public URL on lobsterdata.com.
#   3. A checksum-pinned mirror on GitHub.
#
# Whatever the source, the resulting CSVs must match the SHA-256 digests pinned
# below or the script deletes them and exits non-zero. See docs/data-format.md.
#
# Usage:
#   scripts/fetch-data.sh                 # try official, fall back to mirror
#   scripts/fetch-data.sh --official-only # never touch the mirror
#   scripts/fetch-data.sh --force         # re-download even if verified data exists

set -Eeuo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/data/raw/nasdaq/AAPL/2012-06-21"

SYMBOL="AAPL"
TRADE_DATE="2012-06-21"
LEVELS=10
# Session bounds in ms after midnight, part of LOBSTER's file naming: 09:30-16:00.
START_MS=34200000
END_MS=57600000

BASE="${SYMBOL}_${TRADE_DATE}_${START_MS}_${END_MS}"
MSG_FILE="${BASE}_message_${LEVELS}.csv"
BOOK_FILE="${BASE}_orderbook_${LEVELS}.csv"
ZIP_NAME="LOBSTER_SampleFile_${SYMBOL}_${TRADE_DATE}_${LEVELS}.zip"

# --- pinned digests -----------------------------------------------------------
# Verified 2026-08-01. The message digest is corroborated by two independent
# mirrors that agree byte-for-byte; the orderbook digest comes from one mirror
# only (see docs/data-format.md, "Provenance").
MSG_SHA256="6562394b996138d5c4527b1282e77a1a385e844110550c34628fbd73bc5411e5"
BOOK_SHA256="ed75450031996e81bdc5fc985f6afe6851c81d7b2b39bccf13c56d845fe6ff5d"
MSG_BYTES=16641275
BOOK_BYTES=93481244

OFFICIAL_URL="https://lobsterdata.com/info/sample/${ZIP_NAME}"

# Mirrors pinned to immutable commit SHAs, never to a branch.
MIRROR_MSG_URL="https://raw.githubusercontent.com/ademismkv/mp-orderbook/8deb4fc432552dc1eb312bb4dc283f8bb5eab6c2/data/${MSG_FILE}"
MIRROR_BOOK_URL="https://raw.githubusercontent.com/sohaibelkarmi/High-Frequency-Trading-Simulator/780809e655fe6ba7a3bd74d91966ed3b408da273/data/lobster/LOBSTER_SampleFile_${SYMBOL}_${TRADE_DATE}_${LEVELS}/${BOOK_FILE}"

OFFICIAL_ONLY=0
FORCE=0
for arg in "$@"; do
    case "$arg" in
        --official-only) OFFICIAL_ONLY=1 ;;
        --force) FORCE=1 ;;
        -h | --help)
            sed -n '2,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *)
            echo "unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

log() { printf '%s\n' "$*" >&2; }
die() {
    printf '\n' >&2
    printf 'ERROR: %s\n' "$1" >&2
    shift
    for line in "$@"; do printf '  %s\n' "$line" >&2; done
    printf '\n' >&2
    exit 1
}

need() { command -v "$1" >/dev/null 2>&1 || die "required tool not found: $1"; }
need curl
need unzip
need awk

# macOS ships shasum; most Linux images ship sha256sum.
sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

size_of() { wc -c <"$1" | tr -d ' '; }

# A file is only accepted if BOTH size and digest match. Size is checked first
# purely so the failure message is more useful on a truncated download.
verify() {
    local path="$1" want_sha="$2" want_bytes="$3" got_sha got_bytes
    [[ -f "$path" ]] || return 1
    got_bytes="$(size_of "$path")"
    if [[ "$got_bytes" != "$want_bytes" ]]; then
        log "  size mismatch for $(basename "$path"): expected ${want_bytes} bytes, got ${got_bytes}"
        return 1
    fi
    got_sha="$(sha256_of "$path")"
    if [[ "$got_sha" != "$want_sha" ]]; then
        log "  sha256 mismatch for $(basename "$path")"
        log "    expected ${want_sha}"
        log "    actual   ${got_sha}"
        return 1
    fi
    return 0
}

manual_instructions=(
    "The LOBSTER website was rebuilt and the free sample is no longer served at"
    "a stable public URL. Its web server now answers HTTP 200 with an HTML"
    "single-page-app shell for *every* path, including .zip paths, so an"
    "unchecked download would silently write a web page to disk."
    ""
    "To obtain the data yourself:"
    "  1. Register for a trial at https://lobsterdata.com/trial  (or use"
    "     https://lobsterdata.com/book-sample if you own the LOBSTER book)."
    "  2. Download the sample for ${SYMBOL}, ${TRADE_DATE}, level ${LEVELS}."
    "  3. Put the zip here, then re-run this script:"
    "       ${DEST}/${ZIP_NAME}"
    ""
    "Or re-run without --official-only to use the checksum-pinned mirror."
)

mkdir -p "$DEST"

if [[ $FORCE -eq 0 ]] &&
    verify "${DEST}/${MSG_FILE}" "$MSG_SHA256" "$MSG_BYTES" 2>/dev/null &&
    verify "${DEST}/${BOOK_FILE}" "$BOOK_SHA256" "$BOOK_BYTES" 2>/dev/null; then
    log "==> verified data already present; skipping download (use --force to redo)"
    SOURCE_USED="cache"
else
    SOURCE_USED=""
    WORK="$(mktemp -d)"
    trap 'rm -rf "$WORK"' EXIT

    # --- 1. a zip the user supplied -------------------------------------------
    if [[ -f "${DEST}/${ZIP_NAME}" ]]; then
        log "==> found ${ZIP_NAME} in ${DEST}"
        if unzip -tqq "${DEST}/${ZIP_NAME}" >/dev/null 2>&1; then
            unzip -o -j -q "${DEST}/${ZIP_NAME}" -d "$WORK"
            SOURCE_USED="local zip: ${DEST}/${ZIP_NAME}"
        else
            die "the file at ${DEST}/${ZIP_NAME} is not a readable zip archive" \
                "Delete it and re-run, or replace it with a real LOBSTER sample zip."
        fi
    fi

    # --- 2. the official URL ---------------------------------------------------
    if [[ -z "$SOURCE_USED" ]]; then
        log "==> trying official source: ${OFFICIAL_URL}"
        http_code="$(curl -sSL --max-time 120 -o "${WORK}/official.zip" \
            -w '%{http_code}' "$OFFICIAL_URL" 2>/dev/null || echo "000")"

        if [[ "$http_code" != "200" ]]; then
            log "  official source returned HTTP ${http_code}"
        elif ! unzip -tqq "${WORK}/official.zip" >/dev/null 2>&1; then
            # This is the case that actually happens today: 200 OK, HTML body.
            log "  official source returned HTTP 200 but the body is NOT a zip archive"
            log "  (first bytes: $(head -c 60 "${WORK}/official.zip" | tr -d '\r\n' | cut -c1-60))"
            rm -f "${WORK}/official.zip"
        else
            unzip -o -j -q "${WORK}/official.zip" -d "$WORK"
            SOURCE_USED="official: ${OFFICIAL_URL}"
        fi
    fi

    # --- 3. the pinned mirror --------------------------------------------------
    if [[ -z "$SOURCE_USED" ]]; then
        if [[ $OFFICIAL_ONLY -eq 1 ]]; then
            die "could not obtain the LOBSTER sample from an official source" \
                "${manual_instructions[@]}"
        fi
        log "==> official source unusable; falling back to checksum-pinned mirror"
        log "    message:   ${MIRROR_MSG_URL}"
        log "    orderbook: ${MIRROR_BOOK_URL}"
        curl -fsSL --max-time 900 -o "${WORK}/${MSG_FILE}" "$MIRROR_MSG_URL" ||
            die "mirror download failed for ${MSG_FILE}" "${manual_instructions[@]}"
        curl -fsSL --max-time 900 -o "${WORK}/${BOOK_FILE}" "$MIRROR_BOOK_URL" ||
            die "mirror download failed for ${BOOK_FILE}" "${manual_instructions[@]}"
        SOURCE_USED="mirror (pinned commits)"
    fi

    # --- verify before anything lands in data/ ---------------------------------
    for f in "$MSG_FILE" "$BOOK_FILE"; do
        [[ -f "${WORK}/${f}" ]] || die "source did not provide ${f}" \
            "Got: $(ls -1 "$WORK" | tr '\n' ' ')" "${manual_instructions[@]}"
    done

    log "==> verifying checksums"
    verify "${WORK}/${MSG_FILE}" "$MSG_SHA256" "$MSG_BYTES" ||
        die "checksum verification failed for ${MSG_FILE} (source: ${SOURCE_USED})" \
            "Nothing was written to data/. Do not use this file."
    verify "${WORK}/${BOOK_FILE}" "$BOOK_SHA256" "$BOOK_BYTES" ||
        die "checksum verification failed for ${BOOK_FILE} (source: ${SOURCE_USED})" \
            "Nothing was written to data/. Do not use this file."

    mv -f "${WORK}/${MSG_FILE}" "${DEST}/${MSG_FILE}"
    mv -f "${WORK}/${BOOK_FILE}" "${DEST}/${BOOK_FILE}"
fi

# --- report -------------------------------------------------------------------
msg_rows="$(awk 'END {print NR}' "${DEST}/${MSG_FILE}")"
book_rows="$(awk 'END {print NR}' "${DEST}/${BOOK_FILE}")"
first_t="$(head -n 1 "${DEST}/${MSG_FILE}" | cut -d, -f1)"
last_t="$(tail -n 1 "${DEST}/${MSG_FILE}" | cut -d, -f1)"

hhmmss() {
    awk -v s="$1" 'BEGIN {
    h = int(s / 3600); m = int((s % 3600) / 60); sec = s - h * 3600 - m * 60
    printf "%02d:%02d:%09.6f", h, m, sec
  }'
}

cat >&2 <<EOF

==> done
    source        : ${SOURCE_USED}
    symbol / date : ${SYMBOL} ${TRADE_DATE}  (levels: ${LEVELS})

    $(printf '%-12s %s' 'message:' "${DEST}/${MSG_FILE}")
      rows        : ${msg_rows}
      sha256      : ${MSG_SHA256}
    $(printf '%-12s %s' 'orderbook:' "${DEST}/${BOOK_FILE}")
      rows        : ${book_rows}
      sha256      : ${BOOK_SHA256}

    time range    : $(hhmmss "$first_t") -> $(hhmmss "$last_t")  (seconds after midnight: ${first_t} -> ${last_t})
EOF

if [[ "$msg_rows" != "$book_rows" ]]; then
    die "row count mismatch: message has ${msg_rows}, orderbook has ${book_rows}" \
        "LOBSTER guarantees one orderbook row per message row. Do not use this data."
fi
