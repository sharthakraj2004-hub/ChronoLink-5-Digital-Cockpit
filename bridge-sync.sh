#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

PROJECT="VISTEON_PRoject"
REMOTE="gdrive"
MAX_SNAPSHOT_BYTES=204800

AS_DOCS=0
for arg in "$@"; do
  case "$arg" in
    --as-docs)
      AS_DOCS=1
      ;;
    -h|--help)
      echo "Usage: $0 [--as-docs]"
      exit 0
      ;;
    *)
      echo "Error: unknown option '$arg'" >&2
      echo "Usage: $0 [--as-docs]" >&2
      exit 1
      ;;
  esac
done

mkdir -p .bridge/in .bridge/out

IS_GIT_REPO=0
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  IS_GIT_REPO=1
fi

if [[ "$IS_GIT_REPO" -eq 1 ]]; then
  git status -s > .bridge/in/STATUS.txt
  if git rev-parse --verify HEAD >/dev/null 2>&1; then
    git diff HEAD > .bridge/in/DIFF.txt
  else
    git diff > .bridge/in/DIFF.txt
  fi
else
  : > .bridge/in/STATUS.txt
  : > .bridge/in/DIFF.txt
fi

should_exclude_file() {
  local path="$1"
  local base
  base="$(basename "$path")"

  case "$path" in
    .bridge/*|.git/*|.agents/*|.pio/*|.gradle/*|*/.gradle/*|lib_target/*|node_modules/*|*/node_modules/*|build/*|*/build/*|dist/*|*/dist/*|target/*|*/target/*|.cxx/*|*/.cxx/*|docs/reports/*)
      return 0
      ;;
  esac

  case "$base" in
    package-lock.json|yarn.lock|pnpm-lock.yaml|google-services.json|GoogleService-Info.plist|.env|.env.*)
      return 0
      ;;
    *.pem|*.key|*.p12|*.jks|*.keystore|*credentials*|*secret*|*.min.js|*.min.css|*.map)
      return 0
      ;;
    *.jar|*.bin|*.elf|*.apk|*.aab|*.so|*.o|*.a|*.dll|*.exe|*.dylib|*.class|*.dex|\
    *.png|*.jpg|*.jpeg|*.gif|*.webp|*.ico|*.pdf|*.zip|*.tar|*.gz|*.7z|\
    *.mp3|*.mp4|*.wav|*.ttf|*.otf|*.woff|*.woff2)
      return 0
      ;;
  esac

  return 1
}

is_text_file() {
  local path="$1"
  [[ -f "$path" ]] || return 1
  if command -v file >/dev/null 2>&1; then
    local enc
    enc="$(file -b --mime-encoding "$path" 2>/dev/null || true)"
    [[ "$enc" != "binary" ]]
  else
    ! LC_ALL=C grep -q $'\x00' "$path" 2>/dev/null
  fi
}

append_file_if_fits() {
  local out_file="$1"
  local path="$2"
  local max_bytes="$3"
  local current_bytes entry_bytes tmp_entry

  [[ -f "$path" ]] || return 1
  should_exclude_file "$path" && return 1
  is_text_file "$path" || return 1

  tmp_entry="$(mktemp)"
  {
    printf '===== FILE: %s =====\n' "$path"
    cat "$path"
    printf '\n\n'
  } > "$tmp_entry"

  current_bytes="$(wc -c < "$out_file")"
  entry_bytes="$(wc -c < "$tmp_entry")"
  if [[ $((current_bytes + entry_bytes)) -le "$max_bytes" ]]; then
    cat "$tmp_entry" >> "$out_file"
    rm -f "$tmp_entry"
    return 0
  fi
  rm -f "$tmp_entry"
  return 1
}

append_worklog_tail_if_fits() {
  local out_file="$1"
  local max_bytes="$2"
  local worklog="docs/WORK_LOG.md"
  local current_bytes entry_bytes tmp_entry

  [[ -f "$worklog" ]] || return 0
  tmp_entry="$(mktemp)"
  {
    printf '===== FILE: %s (last 120 lines) =====\n' "$worklog"
    tail -n 120 "$worklog"
    printf '\n\n'
  } > "$tmp_entry"

  current_bytes="$(wc -c < "$out_file")"
  entry_bytes="$(wc -c < "$tmp_entry")"
  if [[ $((current_bytes + entry_bytes)) -le "$max_bytes" ]]; then
    cat "$tmp_entry" >> "$out_file"
  fi
  rm -f "$tmp_entry"
}

pack_snapshot_from_list() {
  local out_file="$1"
  : > "$out_file"
  while IFS= read -r path; do
    [[ -n "$path" ]] || continue
    [[ -f "$path" ]] || continue
    if should_exclude_file "$path"; then
      continue
    fi
    if ! is_text_file "$path"; then
      continue
    fi
    {
      printf '===== FILE: %s =====\n' "$path"
      cat "$path"
      printf '\n\n'
    } >> "$out_file"
  done
}

pack_priority_fallback_snapshot() {
  local out_file="$1"
  local max_bytes="$2"
  local omitted=0
  local seen_list=""
  local diff_files=""

  : > "$out_file"

  diff_files="$({
    git diff --name-only HEAD 2>/dev/null || true
    git diff --name-only --cached 2>/dev/null || true
    git diff --name-only 2>/dev/null || true
  } | awk 'NF' | LC_ALL=C sort -u)"

  # Priority 1: core firmware, Android production sources, build config & bridge script
  # Priority 2: other non-test uncommitted/untracked files
  # Priority 3: explicitly modified test files (also present in DIFF.txt)
  while IFS= read -r path; do
    if printf '%s\n' "$seen_list" | grep -Fxq "$path"; then
      continue
    fi
    seen_list+="${path}"$'\n'

    # Skip tests and full WORK_LOG unless explicitly changed in git diff
    if ! printf '%s\n' "$diff_files" | grep -Fxq "$path"; then
      case "$path" in
        docs/WORK_LOG.md|tests/*|*/src/test/*|*/src/androidTest/*)
          continue
          ;;
      esac
    fi

    if ! append_file_if_fits "$out_file" "$path" "$((max_bytes - 128))"; then
      if [[ -f "$path" ]] && ! should_exclude_file "$path" && is_text_file "$path"; then
        omitted=$((omitted + 1))
      fi
    fi
  done < <(
    {
      printf 'platformio.ini\n'
      printf 'bridge-sync.sh\n'
      printf 'android/app/proguard-rules.pro\n'
      printf 'android/app/build.gradle.kts\n'
      git ls-files 'include/*' 'src/*' 2>/dev/null | LC_ALL=C sort -u || true
      git ls-files \
        'android/app/src/main/AndroidManifest.xml' \
        'android/app/src/main/java/*' \
        'android/app/src/main/kotlin/*' 2>/dev/null | LC_ALL=C sort -u || true
      printf 'README.md\n'
      printf 'AGENTS.md\n'
      printf '%s\n' "$diff_files" | while IFS= read -r cand; do
        case "$cand" in
          docs/WORK_LOG.md|tests/*|*/src/test/*|*/src/androidTest/*)
            continue
            ;;
        esac
        printf '%s\n' "$cand"
      done
      {
        git log -n 5 --name-only --pretty=format: 2>/dev/null || true
        git ls-files --others --exclude-standard 2>/dev/null || true
      } | awk 'NF' | while IFS= read -r cand; do
        case "$cand" in
          docs/WORK_LOG.md|tests/*|*/src/test/*|*/src/androidTest/*)
            continue
            ;;
        esac
        printf '%s\n' "$cand"
      done
      printf '%s\n' "$diff_files"
    } | awk 'NF'
  )

  append_worklog_tail_if_fits "$out_file" "$((max_bytes - 128))"
  if [[ "$omitted" -gt 0 ]]; then
    printf '===== NOTE: %d file(s) omitted to stay under %d-byte cap =====\n' "$omitted" "$max_bytes" >> "$out_file"
  fi
}

if [[ "$IS_GIT_REPO" -eq 1 ]]; then
  git ls-files | LC_ALL=C sort -u | pack_snapshot_from_list .bridge/in/SNAPSHOT.txt

  snapshot_bytes="$(wc -c < .bridge/in/SNAPSHOT.txt)"
  if [[ "$snapshot_bytes" -gt "$MAX_SNAPSHOT_BYTES" ]]; then
    echo "Warning: SNAPSHOT.txt is ${snapshot_bytes} bytes (> ${MAX_SNAPSHOT_BYTES} bytes). Packing prioritized firmware/app sources under ${MAX_SNAPSHOT_BYTES} bytes." >&2
    pack_priority_fallback_snapshot .bridge/in/SNAPSHOT.txt "$MAX_SNAPSHOT_BYTES"
  fi
else
  find . -maxdepth 4 -type f | sed 's|^\./||' | LC_ALL=C sort -u | pack_snapshot_from_list .bridge/in/SNAPSHOT.txt
fi

touch .bridge/in/TEST_LOG.txt .bridge/in/HANDOFF.txt

sync_args=(sync .bridge/in "$REMOTE:agy-bridge/$PROJECT/from-agy")
if [[ "$AS_DOCS" -eq 1 ]]; then
  sync_args+=(--drive-import-formats txt --drive-allow-import-name-change)
fi
rclone "${sync_args[@]}"

rclone mkdir "$REMOTE:agy-bridge/$PROJECT/from-gemini"
rclone copy "$REMOTE:agy-bridge/$PROJECT/from-gemini" .bridge/out --drive-export-formats txt

echo "=== Bridge Sync Summary ($PROJECT) ==="
echo "Pushed to $REMOTE:agy-bridge/$PROJECT/from-agy/:"
for f in .bridge/in/*; do
  [[ -e "$f" ]] || continue
  printf '  %-20s %8d bytes\n' "$(basename "$f")" "$(wc -c < "$f")"
done

echo "Pulled from $REMOTE:agy-bridge/$PROJECT/from-gemini/:"
shopt -s nullglob
out_files=(.bridge/out/*)
shopt -u nullglob
if [[ "${#out_files[@]}" -eq 0 ]]; then
  echo "  (none)"
else
  for f in "${out_files[@]}"; do
    printf '  %-20s %8d bytes\n' "$(basename "$f")" "$(wc -c < "$f")"
  done
fi
