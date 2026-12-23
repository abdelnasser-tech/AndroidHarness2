#!/usr/bin/env bash
# G14 release guard: versionCode must never go backwards against main, and
# a release changelog head must match the Gradle version exactly.
# Env overrides (for local fixture tests): AH2_GRADLE_FILE, AH2_CHANGELOG,
# AH2_MAIN_GRADLE_FILE, AH2_MAIN_CHANGELOG.
set -euo pipefail
GRADLE="${AH2_GRADLE_FILE:-app/build.gradle.kts}"
CHANGELOG="${AH2_CHANGELOG:-CHANGELOG.md}"
MAIN_GRADLE="${AH2_MAIN_GRADLE_FILE:-}"
MAIN_CHANGELOG="${AH2_MAIN_CHANGELOG:-}"

parse_code() { sed -n 's/.*versionCode[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$1" | head -n1; }
parse_name() { sed -n 's/.*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$1" | head -n1; }
# First "## x.y-z (versionCode N)" heading; prints "name code" or empty.
release_head() { sed -n 's/^##[[:space:]]\+\([^[:space:](]*\)[[:space:]]*(versionCode[[:space:]]\+\([0-9][0-9]*\)).*/\1 \2/p' "$1" | head -n1; }
head_is_unreleased() { grep -m1 '^## ' "$1" | grep -qi '^## Unreleased'; }

CODE=$(parse_code "$GRADLE"); NAME=$(parse_name "$GRADLE")
[ -n "$CODE" ] && [ -n "$NAME" ] || { echo "::error::versionCode/versionName not found in $GRADLE"; exit 1; }

if ! head_is_unreleased "$CHANGELOG"; then
  read -r HEAD_NAME HEAD_CODE <<<"$(release_head "$CHANGELOG")"
  if [ -z "${HEAD_NAME:-}" ] || [ "$HEAD_NAME" != "$NAME" ] || [ "$HEAD_CODE" != "$CODE" ]; then
    echo "::error::Changelog head '${HEAD_NAME:-?} (versionCode ${HEAD_CODE:-?})' != Gradle $NAME (versionCode $CODE)"
    exit 1
  fi
fi

if [ -n "$MAIN_GRADLE" ] && [ -f "$MAIN_GRADLE" ]; then
  MAIN_CODE=$(parse_code "$MAIN_GRADLE"); MAIN_NAME=$(parse_name "$MAIN_GRADLE")
  if [ "$CODE" -lt "$MAIN_CODE" ]; then
    echo "::error::versionCode $CODE is below main's $MAIN_CODE ($MAIN_NAME); Android refuses downgrade installs"
    exit 1
  fi
  if [ "$CODE" -eq "$MAIN_CODE" ] && [ -n "$MAIN_CHANGELOG" ] && [ -f "$MAIN_CHANGELOG" ]; then
    # Equal code is fine while developing under Unreleased or rebuilding
    # main's own release; claiming a different release head at main's
    # code is a forgotten bump.
    if ! head_is_unreleased "$CHANGELOG"; then
      read -r HEAD_NAME HEAD_CODE <<<"$(release_head "$CHANGELOG")"
      read -r MHEAD_NAME MHEAD_CODE <<<"$(release_head "$MAIN_CHANGELOG")"
      if [ "$HEAD_NAME" != "${MHEAD_NAME:-}" ] || [ "$HEAD_CODE" != "${MHEAD_CODE:-}" ]; then
        echo "::error::Release head $HEAD_NAME (versionCode $HEAD_CODE) reuses main's versionCode $MAIN_CODE; bump before shipping"
        exit 1
      fi
    fi
  fi
  echo "Version guard OK: $NAME (versionCode $CODE), main $MAIN_NAME (versionCode $MAIN_CODE)"
else
  echo "Version guard OK (no main comparison): $NAME (versionCode $CODE)"
fi
