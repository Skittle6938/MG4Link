#!/usr/bin/env bash
# Publishes an MG4Play beta (0.1.0-beta1) or stable version (0.1.0) built by the
# "MG4Play Release" workflow from the exact commit given ($COMMIT, which must be main's head).
#
#   publish_carplay.sh draft VERSION    (build job)   commits carplay/build.gradle.kts +
#       carplay/CHANGELOG.md locally into release.bundle and prepares a hidden draft release;
#   publish_carplay.sh publish VERSION  (publish job, after approval)  pushes main and the
#       carplay-v<VERSION> tag atomically from the bundle, then makes the release visible.
#
# IMPORTANT: Always passes --latest=false so GitHub's repository "Latest" release ALWAYS
# remains MG4Link (v*), preventing MG4Link's in-car OTA updater from ever seeing MG4Play.
set -euo pipefail

step=${1:?Missing step: draft or publish}
version=${2:?Missing version}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-beta[1-9][0-9]*)?$ ]]
stable=false
[[ "$version" == *-* ]] || stable=true
tag="carplay-v$version"
apk="MG4Play_$version.apk"
notes="$RUNNER_TEMP/release-notes.md"
bot=(-c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com')
if $stable; then flags=(--latest=false); else flags=(--prerelease --latest=false); fi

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
    python3 scripts/ci_version.py \
        --build-file carplay/build.gradle.kts \
        --tag-prefix carplay-v \
        --no-readme \
        --prepare "$version"
    python3 scripts/changelog.py --file carplay/CHANGELOG.md --product MG4Play "$version" "$notes"
    if ! git diff --quiet -- carplay/build.gradle.kts carplay/CHANGELOG.md; then
        git "${bot[@]}" commit -m "Prepare MG4Play $version" -- carplay/build.gradle.kts carplay/CHANGELOG.md
    fi
    git bundle create release.bundle "$COMMIT..HEAD" 2>/dev/null || git bundle create release.bundle HEAD
    printf '\nBuilt by the [MG4Play Release workflow](%s/%s/actions/runs/%s) from `%s`.\n' \
        "$GITHUB_SERVER_URL" "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID" "$(git rev-parse HEAD)" >> "$notes"
    cp "$notes" release-notes.md
    # A draft creates no tag and is visible only to the repository's owner.
    gh release delete "$tag" --yes 2>/dev/null || true
    gh release create "$tag" --draft "${flags[@]}" --title "MG4Play $version" --notes-file "$notes"
    gh release upload "$tag" "$apk" "$apk.sha256" --clobber
    for file in "$apk" "$apk.sha256"; do
        local_digest=$(sha256sum "$file" | cut -d' ' -f1)
        uploaded_digest=$(gh release view "$tag" --json assets \
            --jq ".assets[] | select(.name == \"$file\" and .state == \"uploaded\") | .digest")
        test "$uploaded_digest" = "sha256:$local_digest" ||
            { echo "::error::Digest verification failed for $file"; exit 1; }
    done
    echo "## Draft MG4Play $version ready, waiting for approval" >> "$GITHUB_STEP_SUMMARY"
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
    echo "## Published MG4Play $version" >> "$GITHUB_STEP_SUMMARY"
    gh release view "$tag" --json url --jq .url >> "$GITHUB_STEP_SUMMARY"
    ;;
*)
    echo "Unknown step: $step" >&2; exit 1 ;;
esac
