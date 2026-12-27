#!/usr/bin/env bash
# Create a draft release, check it and only then publish it. On any earlier error the draft is deleted.
# Usage: publish.sh <tag> <commit of the build> <prerelease: true or false> <directory with the files>
set -euo pipefail
: "${GITHUB_REPOSITORY:?Set GITHUB_REPOSITORY to owner/name}"
tag=${1:?tag} commit=${2:?commit} prerelease=${3:?prerelease} dist=${4:?directory}
helper=$(dirname "$0")/release_module.py

fail() {
    printf '::error::%s\n' "$1" >&2
    exit 1
}

case "$prerelease" in
    true) kind=(--prerelease --latest=false) ;;
    false) kind=() ;;
    *) fail "prerelease must be true or false, got $prerelease" ;;
esac

# gh finds drafts by tag, so there must be no other release to confuse the new one with.
tags=$(gh api --paginate "repos/$GITHUB_REPOSITORY/releases" --jq '.[].tag_name')
if grep -Fxq -- "$tag" <<< "$tags"; then
    fail "A release or a draft for $tag already exists; delete it by hand to build it again"
fi

discard() {
    local status=$?
    # A request that has failed here may have succeeded there: only what is still a draft is deleted.
    if [[ $(gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json isDraft --jq .isDraft) == true ]]; then
        gh release delete "$tag" --repo "$GITHUB_REPOSITORY" --yes ||
            printf '::warning::The draft of %s is left behind; delete it by hand\n' "$tag" >&2
    fi
    exit "$status"
}
trap discard EXIT

gh release create "$tag" "$dist"/* \
    --repo "$GITHUB_REPOSITORY" \
    --title "Robby $tag" \
    --notes "$(cat "$dist/module-compatibility.md")" \
    --generate-notes \
    --verify-tag \
    --draft \
    "${kind[@]}"

gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json assets \
    --jq '.assets[] | select(.state == "uploaded") | .name' | python3 "$helper" check-assets "$tag"
current=$(gh api "repos/$GITHUB_REPOSITORY/commits/refs/tags/$tag" --jq .sha)
[[ "$current" == "$commit" ]] || fail "Tag $tag points to $current, but the files were built from $commit"

gh release edit "$tag" --repo "$GITHUB_REPOSITORY" --draft=false "${kind[@]}"
trap - EXIT
