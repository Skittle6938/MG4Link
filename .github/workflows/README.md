# CI

Android CI checks version progression and translation formats, runs car unit tests and lint,
and builds the car and phone variants. Each run has a summary and downloadable reports.
The Android toolchain is pinned in `scripts/ci_android_sdk.sh`.

In Actions, run **Publish beta** on `main` with the version (a beta such as 2.3.1-beta1, or an
official version such as 2.3.1), `main`'s head commit and the release notes; see
[docs/RELEASE.md](../../docs/RELEASE.md).
Leave **dry_run** enabled to get a signed APK and its checksum as artifacts without
changing `main` or creating a release. With dry-run disabled, the workflow increments
the Android version code, pushes the version and tag, validates the draft assets, then
publishes a prerelease. A separate tag workflow still supports the existing release path.

**UI previews** renders MG4Link screens and a startup fade as a downloadable artifact.

Publish download site deploys only `site/` to GitHub Pages after regenerating all five
language editions. Pages uses the GitHub Actions deployment source.

**Triage** labels new issues from the issue forms (severity → P1/P2/P3, area → `area:*`) and
removes `needs-info` when the author answers. **Follow-up** reminds, then closes, issues labelled
`needs-info` or `in-beta` that stay silent (4 + 3 days).

**Housekeeping** runs after each beta or release, every Monday, and on demand (dry run by
default): it keeps the 5 newest betas published (older ones are deleted, their tags kept) and
deletes branches whose commits are all on `main`; branches untouched for 30 days with their own
commits are listed in the run summary.

**Publishing needs approval:** a real **Publish beta** run and the publish job of **Release**
use the `publish` environment, which waits for the owner's approval on GitHub (Actions › the
run › Review deployments). Dry runs don't wait.

**Android CI** also checks the shrunk car release APK (`scripts/check_release_apk.py`): every
activity, service, receiver and provider of the manifest must still be in the dex after R8,
and the size is compared with the latest release (a jump over 5 % is flagged).

**MG4Play CI** and **MG4Play Release** build, test, strict-lint, sign and publish the
standalone CarPlay APK (`com.allgo.carplay.service`, `MG4Play_<version>.apk`) under tags
`carplay-v<version>` with `--latest=false` so MG4Link's `v*` releases and in-car OTA feed
stay untouched. **MG4Play Release** uses the same `dry_run` preview and `publish` approval
gate as **Publish beta**.

`scripts/install.sh APK` installs a signed build on the car the way the built-in updater
does, restarts MG4Link, then checks the version, the process, the crash log and takes a
screenshot.
