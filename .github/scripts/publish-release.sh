#!/usr/bin/env bash
# Upload every release asset before making a draft release public. Safe to retry after a failed upload.
set -euo pipefail

tag=${1:?usage: publish-release.sh <tag> <dist>}
dist=${2:?usage: publish-release.sh <tag> <dist>}
assets=(
  floci-linux-amd64/floci-linux-amd64
  floci-linux-arm64/floci-linux-arm64
  floci-darwin-amd64/floci-darwin-amd64
  floci-darwin-arm64/floci-darwin-arm64
  floci-windows-amd64/floci-windows-amd64.exe
  floci-jar/floci.jar
  sha256sums.txt
)
files=()
for asset in "${assets[@]}"; do
  if [[ ! -s "$dist/$asset" ]]; then
    echo "Missing or empty release asset: $dist/$asset. Rebuild all release artifacts before publishing." >&2
    exit 1
  fi
  files+=("$dist/$asset")
done
# Check the local payload before touching a release, including the JAR as well as native binaries.
if command -v sha256sum >/dev/null 2>&1; then
  (cd "$dist" && sha256sum --check sha256sums.txt)
elif command -v shasum >/dev/null 2>&1; then
  (cd "$dist" && shasum -a 256 --check sha256sums.txt)
else
  echo "Install sha256sum or shasum to verify release assets before publishing." >&2
  exit 1
fi

# A recovery run may target an already published release. Never turn it back into a draft.
if ! draft=$(gh release view "$tag" --json isDraft --jq .isDraft); then
  # A failed lookup can also mean bad credentials or an outage. Create only after an HTTP 404.
  if response=$(gh api --include "repos/${GH_REPO:?Set GH_REPO to owner/repository}/releases/tags/$tag" 2>&1); then
    echo "Could not read release metadata. Retry this workflow before publishing." >&2
    exit 1
  fi
  if ! printf '%s\n' "$response" | grep -Eq '^HTTP/[0-9.]+ 404([[:space:]]|$)'; then
    printf '%s\n' "$response" >&2
    echo "Could not look up the release. Check GitHub access and retry this workflow." >&2
    exit 1
  fi
  gh release create "$tag" --draft --verify-tag --title "floci $tag" --generate-notes
  draft=true
fi
gh release upload "$tag" "${files[@]}" --clobber
uploaded=$(gh release view "$tag" --json assets --jq '.assets[] | select(.state == "uploaded") | .name')
for asset in "${assets[@]}"; do
  if ! printf '%s\n' "$uploaded" | grep -Fxq "${asset##*/}"; then
    echo "Release asset ${asset##*/} is not uploaded. Retry this workflow before publishing." >&2
    exit 1
  fi
done
if [[ "$draft" == true ]]; then
  gh release edit "$tag" --draft=false --title "floci $tag"
fi
