# Custom Piko maintenance (ytseel/piko)

This fork tracks [crimera/piko](https://github.com/crimera/piko) and adds one
custom feature: an opt-in **Convert DASH video to H.264** setting for
Instagram downloads (Piko Settings → Downloads, alongside
**Convert DASH audio to AAC**). See
[dash-video-h264-testing.md](dash-video-h264-testing.md) for behaviour and
the on-device acceptance checklist.

## Add to Morphe Manager

Open this link on the Android device with Morphe Manager installed:

https://morphe.software/add-source?github=ytseel/piko

Or in Morphe Manager: **Sources → + → Remote**, paste
`https://github.com/ytseel/piko`, and add it. Morphe reads
`patches-bundle.json` from this repository's `main` branch and downloads the
`.mpp` bundle attached to the latest release, so new custom releases are
discovered automatically.

Disable (or remove) the upstream `crimera/piko` source while using this one,
otherwise the same patches appear twice.

## Automation

`.github/workflows/custom-maintenance.yml` runs:

- **Weekly:** Mondays 09:00 IST (03:30 UTC).
- **Manually:** Actions → *Custom Piko maintenance* → *Run workflow*
  (tick *force_build* to rebuild/release even when upstream is unchanged).
- **When the automation itself changes** on `main`.

Each run:

1. Fetches `crimera/piko` `main` and merges it into this fork's `main`.
   Merge conflicts in generated metadata (`patches-bundle.json`,
   `patches-list.json`, `CHANGELOG.md`, `README.md`, `gradle.properties`)
   and upstream-only workflows are resolved by taking upstream and then
   regenerating/re-guarding them. **Any other conflict stops the run**,
   opens/comments an issue listing the conflicting files, and publishes
   nothing — the last successful release stays available.
2. Re-applies and verifies the H.264 feature wiring
   (`.github/scripts/custom_maintenance.py`): the settings toggle, the
   `videoToH264` request flag, the setting/preference/strings, and the
   transcoder. If upstream moved the anchors, the run fails loudly instead
   of silently dropping the feature.
3. Skips the build when upstream is already merged and the current
   `patches-bundle.json` version is already published (unless forced).
   If a previous run merged upstream but failed before publishing, the
   next run rebuilds and publishes instead of skipping.
4. Builds with Java 17 (Temurin), Android SDK 36 and the Gradle wrapper:
   `./gradlew clean buildAndroid generatePatchesList` plus the upstream
   Instagram unit test. The bundle version is
   `<upstream-version>-custom.<n>` (for example `3.13.0-custom.1`).
5. Regenerates `patches-bundle.json` / `patches-list.json` / the README
   patch list for this repository, commits the sync, and only then
   publishes a GitHub release with `patches-<version>.mpp` attached.
   Failed or incomplete builds are never published, and previous releases
   are preserved.
6. Verifies the published release asset and the committed
   `patches-bundle.json` (version and download URL).

Upstream's own release/Crowdin/PR workflows are disabled in this fork by
the maintenance job itself (they need upstream secrets and branches), and
upstream changes to `.github/workflows/` are excluded from sync commits
because the built-in Actions token may not edit workflow files — review
upstream CI changes manually. The upstream *Test pull request* workflow
still runs for pull requests against this fork.

Permissions are the minimum the job needs (`contents: write`,
`packages: read` for the Morphe/crimera GitHub Packages registries,
`issues: write` for conflict reports, `actions: write` to disable
upstream-only workflows and enable this schedule), runs never overlap
(concurrency group, no cancellation), and no secrets beyond the built-in
`GITHUB_TOKEN` are used.

## One-time setup note

GitHub disables **scheduled** workflows in public forks until they are
enabled. The maintenance job tries to enable its own schedule via the API
on every run; if the Monday run still does not happen, open
**Actions → Custom Piko maintenance** in this repository and click
**Enable workflow** once. Manual runs work regardless.
