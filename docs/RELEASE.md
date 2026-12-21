# Releasing MG4Link

Betas and official versions go out through the same workflow, **Publish beta**
(`.github/workflows/beta-release.yml`). Nothing is published without the owner's approval.

## Before publishing

1. Everything to ship is on `main` and **Android CI** is green on that commit.
2. The release notes are written in English, as the testers will read them. For an official
   version, they gather the betas since the last one, grouped as **New**, **Improvements**,
   **Fixes** and **Notable changes**, and start with "Stable release gathering X-beta1 to betaN."
   Put them at the top of `CHANGELOG.md` under `# MG4Link X.Y.Z` in a commit on `main`, or give
   them in the workflow's notes field.

## Publishing

Actions › **Publish beta** › Run workflow on `main`:

| Input | What to give |
| --- | --- |
| version | `2.3.1-beta1` for a beta, `2.3.1` for an official version. It must be newer than every published version; versionCode goes up by itself. |
| commit | `main`'s head, the full SHA (`git rev-parse origin/main`). If `main` has moved on, the run stops before building. |
| notes | The release notes (Markdown). For an official version whose `CHANGELOG.md` section exists, leave it empty: that section is used. |
| dry_run | On: build, test, sign and keep the APK as an artifact, publish nothing. Off: publish. |

The **build** job:

1. sets the version, adds the notes to `CHANGELOG.md` (bundled in the APK) and, for an official
   version, updates README's "Latest stable version" line;
2. tests, lints, builds the shrunk car APK, signs it with the platform key, verifies and
   attests it;
3. commits "Prepare MG4Link X" locally only, and prepares the release as a hidden draft with
   the APK and its checksum (check it on the Releases page if you want).

The **publish** job then waits for approval: open the run, **Review deployments** › `publish`
› Approve. It pushes the commit and the tag `vX` together (refused if `main` moved on), makes
the release visible (a beta as a pre-release, an official version as Latest) and, for an
official version, comments "Included in MG4Link X" on each open issue labelled `in-beta`. Closing
them stays a manual decision.

Nothing reaches `main` or the release page before the approval, so a failure leaves at most a
hidden draft, deleted by the publish job when it fails before pushing. **Housekeeping** then
keeps only the 5 newest betas.

## Builds made elsewhere

A release built on a computer is named `X-dev` (for example `2.3.0-dev`), so it is never taken
for a published build. Only the publishing workflows, which set `MG4LINK_RELEASE=1`, build the
bare version. MG4Link's updater treats `X-dev` as version X.

## Logs

An official version starts with logs off; betas and local builds start with them on, so
testers' reports come with logs. This is decided at build time (`LOGS_ON_BY_DEFAULT` in
`app/build.gradle.kts`), and only for drivers who never touched the switch: a driver's own choice
is kept across updates.

The **Release** workflow (`.github/workflows/release.yml`) still builds and verifies the signed
APK of any commit on demand, and publishes a pushed `v*` tag after the same approval.

## After an official version

- Check the release page and the README line.
- Run `py scripts/settings_history.py` and commit `settings-history.tsv`, so the settings
  upgrade test covers the new version.
