#!/usr/bin/env sh
# Cuts a release: tag, push, and the CI (.github/workflows/android.yml) builds, signs and publishes
# the APKs as a GitHub release. The app's own update check reads those releases, so a new tag is
# also a new update offered inside the app.
#
#   tools/release.sh 1.0.0          a stable release (v1.0.0)
#   tools/release.sh 1.1.0-beta.1   a pre-release, offered to beta builds only
#
# Keep the version in strict semver and above the last tag: the app compares them to decide what
# is newer, and tools/check_tag.py refuses one that would not sort right.
set -eu

VERSION="${1:-}"
if [ -z "$VERSION" ]; then
  echo "usage: tools/release.sh <version>   (for example 1.0.0 or 1.1.0-beta.1)" >&2
  exit 2
fi
TAG="v$VERSION"

case "$VERSION" in
  v*) echo "give the version without the leading v ($VERSION -> $TAG)" >&2; exit 2 ;;
esac

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -n "$(git status --porcelain)" ]; then
  echo "the tree has uncommitted changes: commit or stash them before a release" >&2
  exit 1
fi

if git rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then
  echo "tag $TAG already exists" >&2
  exit 1
fi

# python3 everywhere but Windows, where the launcher is `py -3`.
if command -v python3 >/dev/null 2>&1; then PY=python3; elif command -v python >/dev/null 2>&1; then PY=python; else PY="py -3"; fi
$PY tools/check_tag.py "$TAG"

git tag -a "$TAG" -m "$TAG"
git push origin "$TAG"

echo "pushed $TAG: the release is built and published by the Android workflow."
echo "The app checks $(git remote get-url origin) releases on its own."
