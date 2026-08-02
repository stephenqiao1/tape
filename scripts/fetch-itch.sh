#!/usr/bin/env bash
#
# Fetch a prefix of a real NASDAQ TotalView-ITCH 5.0 sample into data/raw/itch/.
#
# A *prefix*, because the full day is 3.5 GB compressed and roughly 12 GB raw, and nothing here
# needs a whole session: the parser is exercised by message variety, not by message count. gzip is
# a stream, so the first N bytes of the archive decompress to the first M bytes of the original
# file; the result is truncated mid-message, and `itch-trim` below cuts back to the last complete
# frame so what lands on disk is a valid, self-terminating ITCH byte stream.
#
# Deterministic: the same byte range of the same archive decompresses to the same bytes, and the
# trim is a pure function of those bytes. The digest below is therefore pinnable in the same way
# fetch-data.sh pins the LOBSTER CSVs, and for the same reason -- a parser tested against data that
# can change is a parser whose test results mean nothing.
#
# Usage:
#   scripts/fetch-itch.sh              # fetch and verify, no-op if already present
#   scripts/fetch-itch.sh --force      # re-download

set -Eeuo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/data/raw/itch"

# 2019-12-30, the smallest full-day archive NASDAQ publishes (3.5 GB). Which day does not matter --
# the format is what is under test -- so the smallest one is the least rude thing to pull from
# somebody else's server.
BASE_URL="https://emi.nasdaq.com/ITCH/Nasdaq%20ITCH"
ARCHIVE="12302019.NASDAQ_ITCH50.gz"
SESSION_DATE="2019-12-30"

# Bytes of the compressed archive to take. Sized so the result reaches *regular trading hours*
# rather than stopping in the pre-market: it decompresses to ~821 MB covering 03:04 to 09:46, which
# is the administrative preamble (a Stock Directory message per symbol), the pre-market, the open,
# and sixteen minutes of continuous trading.
#
# 48 MiB was the first attempt and was not enough. It stopped at 08:59 and contained no `C`
# messages at all -- an execution at a price other than the order's display price is rare before
# the open -- so a whole message type would have gone unexercised against real data.
PREFIX_BYTES="${ITCH_PREFIX_BYTES:-335544320}" # 320 MiB -> ~821 MB raw, 03:04 to 09:46

OUT="${DEST}/${SESSION_DATE}.itch50"
DIGEST_FILE="${DEST}/${SESSION_DATE}.itch50.sha256"

# Pinned after the first successful fetch; see the note printed when it is absent.
EXPECTED_SHA256="${ITCH_EXPECTED_SHA256:-1f210929b9e56fe1c6c5bc1e916445006e327782564698fab02b572f85dc65db}"

log() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

sha256() {
  if command -v shasum > /dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    sha256sum "$1" | cut -d' ' -f1
  fi
}

if [[ "${1:-}" != "--force" && -s "${OUT}" ]]; then
  echo "already present: ${OUT} ($(wc -c < "${OUT}" | tr -d ' ') bytes)"
  exit 0
fi

mkdir -p "${DEST}"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP}"' EXIT

log "fetching the first ${PREFIX_BYTES} bytes of ${ARCHIVE}"
# --fail so an HTML error page is never mistaken for data, which is exactly the trap fetch-data.sh
# documents for the LOBSTER download.
curl --fail --silent --show-error --location \
  --range "0-$((PREFIX_BYTES - 1))" \
  "${BASE_URL}/${ARCHIVE}" \
  --output "${TMP}/prefix.gz"

log "decompressing (the tail is expected to be truncated)"
# gzip exits non-zero on a truncated stream, which is precisely what a prefix is. The bytes it
# produced before giving up are what we want, so its status is ignored *here specifically* rather
# than as a habit -- and the size check below is what actually decides whether it worked.
gzip -dc "${TMP}/prefix.gz" > "${TMP}/raw.itch50" 2> /dev/null || true

RAW_BYTES="$(wc -c < "${TMP}/raw.itch50" | tr -d ' ')"
if [[ "${RAW_BYTES}" -lt 1000000 ]]; then
  echo "decompressed only ${RAW_BYTES} bytes; the download did not produce usable data" >&2
  exit 1
fi
log "decompressed ${RAW_BYTES} bytes"

log "trimming to the last complete frame"
# Walks the 2-byte big-endian length prefixes and stops at the last frame that is wholly present,
# so the file on disk never ends mid-message. A parser that had to tolerate a torn tail would be
# tolerating a condition the real feed does not have.
python3 - "${TMP}/raw.itch50" "${TMP}/trimmed.itch50" <<'PY'
import sys

source, target = sys.argv[1], sys.argv[2]
with open(source, 'rb') as handle:
    data = handle.read()

offset = 0
frames = 0
while offset + 2 <= len(data):
    length = int.from_bytes(data[offset:offset + 2], 'big')
    if length == 0 or offset + 2 + length > len(data):
        break
    offset += 2 + length
    frames += 1

with open(target, 'wb') as handle:
    handle.write(data[:offset])
print(f'{frames} complete frames, {offset} bytes')
PY

ACTUAL="$(sha256 "${TMP}/trimmed.itch50")"
if [[ -n "${EXPECTED_SHA256}" && "${ACTUAL}" != "${EXPECTED_SHA256}" ]]; then
  echo "digest mismatch: expected ${EXPECTED_SHA256}, got ${ACTUAL}" >&2
  exit 1
fi

mv "${TMP}/trimmed.itch50" "${OUT}"
printf '%s  %s\n' "${ACTUAL}" "$(basename "${OUT}")" > "${DIGEST_FILE}"

log "wrote ${OUT}"
echo "  bytes  $(wc -c < "${OUT}" | tr -d ' ')"
echo "  sha256 ${ACTUAL}"
if [[ -z "${EXPECTED_SHA256}" ]]; then
  cat <<EOF

  No digest was pinned for this fetch. To pin it, set EXPECTED_SHA256 in this script to the value
  above, or export ITCH_EXPECTED_SHA256 before running. Until it is pinned, this script trusts the
  network -- which is fine for a first fetch and not fine for a test fixture.
EOF
fi
