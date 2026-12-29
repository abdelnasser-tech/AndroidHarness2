#!/usr/bin/env bash
# Version collision guard (2026-12-29 spec item 4). Refuses a
# versioned APK build when versionName/versionCode already exists
# on repo main or the latest GitHub release at a different commit.
# Usage: scripts/version-collision-check.sh [repo-slug]
set -u
REPO="${1:-abdelnasser-tech/AndroidHarness2}"
GRADLE_FILE="app/build.gradle.kts"
VERSION=$(sed -n 's/.*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$GRADLE_FILE" | head -n 1)
CODE=$(sed -n 's/.*versionCode[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$GRADLE_FILE" | head -n 1)
CURRENT_SHA=$(git rev-parse HEAD 2>/dev/null || echo unknown)
if [ -z "$VERSION" ] || [ -z "$CODE" ]; then
  echo "[version collision] Refused build: could not read versionName/versionCode from $GRADLE_FILE." >&2
  exit 1
fi
# Latest release tag for this version, if any, and its commit.
if command -v gh >/dev/null 2>&1; then
  TAG="v$VERSION"
  EXISTING_SHA=$(gh api "repos/$REPO/git/ref/tags/$TAG" --jq '.object.sha' 2>/dev/null) || EXISTING_SHA=""
  case "$EXISTING_SHA" in *[!0-9a-f]*|"") EXISTING_SHA="";; esac
  if [ -n "${EXISTING_SHA:-}" ]; then
    # Dereference annotated tags to the commit.
    OBJ_TYPE=$(gh api "repos/$REPO/git/ref/tags/$TAG" --jq '.object.type' 2>/dev/null) || OBJ_TYPE=""
    if [ "$OBJ_TYPE" = "tag" ]; then
      EXISTING_SHA=$(gh api "repos/$REPO/git/tags/$EXISTING_SHA" --jq '.object.sha' 2>/dev/null || echo "$EXISTING_SHA")
    fi
    if [ "$EXISTING_SHA" != "$CURRENT_SHA" ]; then
      echo "[version collision] Refused build: versionName=$VERSION (versionCode=$CODE) already exists on latest release at commit $EXISTING_SHA, current commit is $CURRENT_SHA. Bump versionName/versionCode before building." >&2
      exit 1
    fi
  fi
  # Main branch version at a different commit also collides when
  # building from a non-main checkout with the same version.
  MAIN_VERSION=$(gh api "repos/$REPO/contents/$GRADLE_FILE?ref=main" --jq '.content' 2>/dev/null | base64 -d 2>/dev/null | sed -n 's/.*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)
  MAIN_SHA=$(gh api "repos/$REPO/commits/main" --jq '.sha' 2>/dev/null) || MAIN_SHA=""
  case "$MAIN_SHA" in *[!0-9a-f]*|"") MAIN_SHA="";; esac
  if [ -n "${MAIN_VERSION:-}" ] && [ "$MAIN_VERSION" = "$VERSION" ] && \
     [ -n "${MAIN_SHA:-}" ] && [ "$MAIN_SHA" != "$CURRENT_SHA" ] && \
     ! git merge-base --is-ancestor "$MAIN_SHA" "$CURRENT_SHA" 2>/dev/null; then
    echo "[version collision] Refused build: versionName=$VERSION (versionCode=$CODE) already exists on main at commit $MAIN_SHA, current commit is $CURRENT_SHA. Bump versionName/versionCode before building." >&2
    exit 1
  fi
fi
echo "[version check ok] versionName=$VERSION (versionCode=$CODE) at $CURRENT_SHA does not collide with main or latest release."
