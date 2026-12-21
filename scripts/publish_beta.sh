#!/usr/bin/env bash
# Publishes a beta (2.3.1-beta1) or an official version (2.3.1) built by the Publish beta
# workflow from the exact commit it was given ($COMMIT, which must still be main's head).
#
#   publish_beta.sh draft VERSION    (build job)   commits the version locally into
#       release.bundle and prepares the release as a hidden draft with the APK;
#   publish_beta.sh publish VERSION  (publish job, after approval)  pushes main and the tag
#       together from the bundle, then makes the draft visible.
#
# One commit "Prepare MG4Link X" carries the version, CHANGELOG.md and, for an official
# version, README's "Latest stable version" line. Nothing reaches main or the release page
# before the approval; a failure before the push only leaves a draft, which is deleted.
set -euo pipefail

step=${1:?Missing step: draft or publish}
version=${2:?Missing version}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-beta[1-9][0-9]*)?$ ]]
stable=false
[[ "$version" == *-* ]] || stable=true
tag="v$version"
apk="MG4Link_$version.apk"
notes="$RUNNER_TEMP/release-notes.md"
bot=(-c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com')
if $stable; then flags=(--latest); else flags=(--prerelease --latest=false); fi

check_main() {
    git fetch --tags origin main
    test "$(git rev-parse FETCH_HEAD)" = "$COMMIT" ||
        { echo "::error::main moved on since $COMMIT; dispatch again with main's new head"; exit 1; }
    ! git ls-remote --exit-code --tags origin "refs/tags/$tag" >/dev/null ||
        { echo "::error::Tag $tag already exists"; exit 1; }
}

case "$step" in
draft)
    sha256sum --check "$apk.sha256"
    check_main
    # Same changes as the build step made; the scripts leave what is already done.
    python3 scripts/ci_version.py --prepare "$version"
    python3 scripts/changelog.py "$version" "$notes"
    if ! git diff --quiet -- app/build.gradle.kts CHANGELOG.md README.md; then
        git "${bot[@]}" commit -m "Prepare MG4Link $version" -- app/build.gradle.kts CHANGELOG.md README.md
    fi
    git bundle create release.bundle "$COMMIT..HEAD" 2>/dev/null || git bundle create release.bundle HEAD
    printf '\nBuilt by the [Publish beta workflow](%s/%s/actions/runs/%s) from `%s`.\n' \
        "$GITHUB_SERVER_URL" "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID" "$(git rev-parse HEAD)" >> "$notes"
    cp "$notes" release-notes.md
    # A draft creates no tag and is visible only to the repository's owner.
    gh release delete "$tag" --yes 2>/dev/null || true
    gh release create "$tag" --draft "${flags[@]}" --title "MG4Link $version" --notes-file "$notes"
    gh release upload "$tag" "$apk" "$apk.sha256" --clobber
    for file in "$apk" "$apk.sha256"; do
        local_digest=$(sha256sum "$file" | cut -d' ' -f1)
        uploaded_digest=$(gh release view "$tag" --json assets \
            --jq ".assets[] | select(.name == \"$file\" and .state == \"uploaded\") | .digest")
        test "$uploaded_digest" = "sha256:$local_digest" ||
            { echo "::error::Digest verification failed for $file"; exit 1; }
    done
    echo "## Draft MG4Link $version ready, waiting for approval" >> "$GITHUB_STEP_SUMMARY"
    ;;
publish)
    check_main
    git fetch release.bundle HEAD
    sha=$(git rev-parse FETCH_HEAD)
    test "$(git rev-parse "$sha^")" = "$COMMIT" || test "$sha" = "$COMMIT" ||
        { echo "::error::The bundle does not follow $COMMIT"; exit 1; }
    git tag "$tag" "$sha"
    # Both refs are updated together, without force. A concurrent main update fails the push.
    git push --atomic origin "$sha:refs/heads/main" "refs/tags/$tag"
    gh release edit "$tag" --draft=false "${flags[@]}" --tag "$tag" --notes-file release-notes.md
    echo "## Published MG4Link $version" >> "$GITHUB_STEP_SUMMARY"
    gh release view "$tag" --json url --jq .url >> "$GITHUB_STEP_SUMMARY"
    # An official version: each issue still waiting for beta feedback is told its changes are in it.
    # They stay open; closing them is the owner's call.
    if $stable; then
        gh issue list --label in-beta --state open --json number --jq '.[].number' | while read -r issue; do
            gh issue comment "$issue" --body "Included in MG4Link $version, the new official version: https://github.com/$GITHUB_REPOSITORY/releases/tag/$tag" &&
                echo "- commented #$issue" >> "$GITHUB_STEP_SUMMARY"
        done
    fi
    ;;
*)
    echo "Unknown step: $step" >&2; exit 1 ;;
esac
