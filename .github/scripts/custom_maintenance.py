#!/usr/bin/env python3
"""Maintenance helpers for the ytseel/piko custom fork.

The fork's only custom feature is the opt-in "Convert DASH video to H.264"
setting for Instagram downloads. Upstream (crimera/piko) periodically
refactors the settings/download code that the feature is wired into, which
can silently drop the toggle or the request flag during a merge. This script
re-applies that wiring idempotently after each upstream sync and verifies
every marker of the feature before a release is built. If an anchor it
depends on has moved or changed shape, it fails loudly instead of guessing,
so the workflow stops and the last good release stays published.

Subcommands:
  apply-wiring   re-insert the H.264 toggle / request flag if missing
  verify         check every custom-feature marker is present
  guard          keep upstream-only workflows disabled in this fork
  readme         point the Morphe add-source button at this fork
  metadata       write patches-bundle.json / patches-list.json version
"""

import argparse
import json
import subprocess
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

DOWNLOAD_UTILS = (
    "extensions/instagram/src/main/java/app/morphe/extension/instagram/"
    "patches/download/DownloadUtils.java"
)
PREFERENCE_DIR = (
    "extensions/instagram/src/main/java/app/morphe/extension/instagram/"
    "settings/preference"
)
UPSTREAM_ONLY_WORKFLOWS = [
    ".github/workflows/release.yml",
    ".github/workflows/crowdin_pull.yml",
    ".github/workflows/crowdin_push.yml",
    ".github/workflows/open_pull_request.yml",
]
GUARD = "github.repository == 'crimera/piko'"


def fail(message):
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def read(rel):
    path = ROOT / rel
    if not path.exists():
        fail(f"Expected file is missing: {rel}")
    return path.read_text(encoding="utf-8")


def write(rel, text):
    (ROOT / rel).write_text(text, encoding="utf-8")


# ---------------------------------------------------------------- wiring

def apply_download_utils_wiring():
    text = read(DOWNLOAD_UTILS)
    if "request.videoToH264" in text:
        print("DownloadUtils: videoToH264 wiring already present")
        return
    anchor = "request.audioToAacLc = Pref.dashAudioAacLc();"
    if anchor not in text:
        fail(
            "DownloadUtils: anchor 'request.audioToAacLc = Pref.dashAudioAacLc();' "
            "not found; upstream download code changed shape. Resolve manually."
        )
    text = text.replace(
        anchor,
        anchor + "\n            request.videoToH264 = Pref.dashVideoH264();",
        1,
    )
    write(DOWNLOAD_UTILS, text)
    print("DownloadUtils: re-inserted request.videoToH264 wiring")


def find_preference_statement(lines, anchor_index):
    """Return (start, end) line indexes of the addPreference statement that
    contains lines[anchor_index], by scanning for the statement start and
    balancing parentheses to its terminating semicolon."""
    start = None
    for i in range(anchor_index, max(-1, anchor_index - 8), -1):
        if "addPreference(" in lines[i]:
            start = i
            break
    if start is None:
        return None
    depth = 0
    for i in range(start, min(len(lines), anchor_index + 12)):
        depth += lines[i].count("(") - lines[i].count(")")
        if i >= anchor_index and depth <= 0 and lines[i].rstrip().endswith(";"):
            return start, i
    return None


def apply_settings_toggle_wiring():
    pref_dir = ROOT / PREFERENCE_DIR
    java_files = sorted(pref_dir.rglob("*.java"))
    for path in java_files:
        if "piko_dash_video_h264" in path.read_text(encoding="utf-8"):
            print(f"Settings UI: H.264 toggle already present in {path.name}")
            return
    # Toggle was dropped (e.g. upstream moved the download settings screen).
    # Clone the AAC-LC toggle statement, which has the same shape, and
    # retarget it at the H.264 setting.
    for path in java_files:
        text = path.read_text(encoding="utf-8")
        if "piko_dash_audio_aac_lc" not in text:
            continue
        lines = text.split("\n")
        anchor = next(i for i, l in enumerate(lines) if "piko_dash_audio_aac_lc" in l)
        span = find_preference_statement(lines, anchor)
        if span is None:
            fail(
                f"Settings UI: could not parse the AAC-LC toggle statement in "
                f"{path.relative_to(ROOT)}; upstream settings code changed "
                "shape. Resolve manually."
            )
        start, end = span
        block = "\n".join(lines[start : end + 1])
        block = (
            block.replace("piko_dash_audio_aac_lc_desc", "piko_dash_video_h264_desc")
            .replace("piko_dash_audio_aac_lc", "piko_dash_video_h264")
            .replace("DASH_AUDIO_AAC_LC", "DASH_VIDEO_H264")
        )
        if "piko_dash_video_h264" not in block or "DASH_VIDEO_H264" not in block:
            fail("Settings UI: cloned toggle block did not retarget correctly.")
        new_lines = lines[: end + 1] + ["", *block.split("\n")] + lines[end + 1 :]
        path.write_text("\n".join(new_lines), encoding="utf-8")
        print(f"Settings UI: re-inserted H.264 toggle into {path.relative_to(ROOT)}")
        return
    fail(
        "Settings UI: no file contains the AAC-LC toggle anchor "
        "'piko_dash_audio_aac_lc'; upstream settings code changed shape. "
        "Resolve manually."
    )


def cmd_apply_wiring(_args):
    apply_download_utils_wiring()
    apply_settings_toggle_wiring()


# ---------------------------------------------------------------- verify

CHECKS = [
    (
        "extensions/instagram/src/main/java/app/morphe/extension/instagram/settings/Settings.java",
        ["DASH_VIDEO_H264", '"dash_video_h264"'],
    ),
    (
        "extensions/instagram/src/main/java/app/morphe/extension/instagram/utils/Pref.java",
        ["dashVideoH264()", "Settings.DASH_VIDEO_H264"],
    ),
    (
        "patches/src/main/resources/addresources/values/instagram/strings.xml",
        ["piko_dash_video_h264", "Convert DASH video to H.264"],
    ),
    (
        "extensions/shared/library/src/main/java/app/morphe/extension/crimera/legacydownloader/H264Transcoder.java",
        ["needsConversion", "transcode", "MIMETYPE_VIDEO_AVC"],
    ),
    (
        "extensions/shared/library/src/main/java/app/morphe/extension/crimera/legacydownloader/MediaDownloader.java",
        ["toH264(", "request.videoToH264", "keeping the original video"],
    ),
    (
        "extensions/shared/library/src/main/java/app/morphe/extension/crimera/legacydownloader/DownloadRequest.java",
        ["videoToH264"],
    ),
    (
        "extensions/shared/library/src/main/java/app/morphe/extension/crimera/legacydownloader/Mp4Remuxer.java",
        ["audioOnly"],
    ),
    (DOWNLOAD_UTILS, ["request.videoToH264 = Pref.dashVideoH264();"]),
]


def cmd_verify(_args):
    missing = []
    for rel, markers in CHECKS:
        path = ROOT / rel
        if not path.exists():
            missing.append(f"{rel} (file missing)")
            continue
        text = path.read_text(encoding="utf-8")
        for marker in markers:
            if marker not in text:
                missing.append(f"{rel}: missing '{marker}'")
    pref_dir = ROOT / PREFERENCE_DIR
    toggle_found = any(
        "piko_dash_video_h264" in (text := p.read_text(encoding="utf-8"))
        and "Settings.DASH_VIDEO_H264" in text
        for p in pref_dir.rglob("*.java")
    )
    if not toggle_found:
        missing.append("settings UI: 'piko_dash_video_h264' toggle not found")
    if missing:
        for item in missing:
            print(f"::error::Custom feature check failed: {item}", file=sys.stderr)
        sys.exit(1)
    print("Custom feature verified: H.264 setting, toggle, wiring and transcoder present")


# ---------------------------------------------------------------- guard

def cmd_guard(_args):
    for rel in UPSTREAM_ONLY_WORKFLOWS:
        path = ROOT / rel
        if not path.exists():
            print(f"guard: {rel} not present, skipping")
            continue
        lines = path.read_text(encoding="utf-8").split("\n")
        # Split into: preamble (through "jobs:"), then one block per job.
        try:
            jobs_at = next(i for i, l in enumerate(lines) if re.match(r"^jobs:\s*$", l))
        except StopIteration:
            print(f"guard: {rel} has no jobs, skipping")
            continue
        blocks = []  # (header_line_or_None, [lines])
        current = (None, lines[: jobs_at + 1])
        blocks.append(current)
        for line in lines[jobs_at + 1 :]:
            if re.match(r"^  [\w-]+:\s*$", line):
                current = (line, [line])
                blocks.append(current)
            elif line and not line[0].isspace():
                current = (None, [line])
                blocks.append(current)
            else:
                current[1].append(line)
        changed = False
        out = []
        for header, block in blocks:
            if header is None:
                out.extend(block)
                continue
            if_index = next(
                (i for i, l in enumerate(block) if re.match(r"^    if:\s*", l)), None
            )
            if if_index is not None:
                condition = block[if_index].split("if:", 1)[1].strip()
                if GUARD not in condition:
                    block[if_index] = f"    if: {GUARD} && ({condition})"
                    changed = True
            else:
                block.insert(1, f"    if: {GUARD}")
                changed = True
            out.extend(block)
        if changed:
            path.write_text("\n".join(out), encoding="utf-8")
            print(f"guard: restricted {rel} to upstream repository")
        else:
            print(f"guard: {rel} already restricted")


# ---------------------------------------------------------------- readme

CUSTOM_NOTE = """<!-- ytseel-custom -->
> **Custom fork (ytseel/piko):** this build adds an opt-in
> **Convert DASH video to H.264** setting for Instagram downloads
> (Settings → Downloads, alongside Convert DASH audio to AAC) and is
> synced weekly from [crimera/piko](https://github.com/crimera/piko).
> Add **this** repository as the Morphe patch source and disable the
> upstream Piko source to avoid duplicate patches.
"""


def cmd_readme(_args):
    text = read("README.md")
    original = text
    text = text.replace(
        "https://morphe.software/add-source?github=crimera/piko",
        "https://morphe.software/add-source?github=ytseel/piko",
    )
    if "<!-- ytseel-custom -->" not in text:
        marker = "</a>"
        idx = text.find("add-source?github=ytseel/piko")
        end = text.find(marker, idx) if idx != -1 else -1
        if end == -1:
            fail("README: Morphe add-source button not found; resolve manually.")
        insert_at = end + len(marker)
        text = text[:insert_at] + "\n\n" + CUSTOM_NOTE + text[insert_at:]
    if text != original:
        write("README.md", text)
        print("README: add-source button points at ytseel/piko")
    else:
        print("README: already points at ytseel/piko")


# ---------------------------------------------------------------- metadata

def cmd_metadata(args):
    notes = Path(args.notes).read_text(encoding="utf-8").strip()
    bundle = {
        "created_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S"),
        "description": notes,
        "download_url": (
            f"https://github.com/{args.repo}/releases/download/"
            f"v{args.version}/patches-{args.version}.mpp"
        ),
        # No GPG signature is produced for custom builds; an empty value is
        # the documented "no signature" form. Advertising a .asc URL that
        # does not exist would break Morphe's metadata check.
        "signature_download_url": "",
        "version": args.version,
    }
    write("patches-bundle.json", json.dumps(bundle, indent=2) + "\n")
    list_path = ROOT / "patches-list.json"
    if list_path.exists():
        data = json.loads(list_path.read_text(encoding="utf-8"))
        data["version"] = args.version
        list_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        count = len(data.get("patches", []))
        print(f"metadata: patches-bundle.json + patches-list.json at {args.version} ({count} patches)")
        if count == 0:
            fail("patches-list.json contains no patches; refusing to publish.")
    else:
        fail("patches-list.json missing; generatePatchesList did not run.")


def cmd_publish(args):
    """Create the GitHub release and upload the bundle, surfacing the exact
    API error as a workflow annotation if creation fails."""
    tag = f"v{args.version}"
    notes = Path(args.notes).read_text(encoding="utf-8")
    payload = json.dumps({
        "tag_name": tag,
        "target_commitish": args.target,
        "name": f"Piko {args.version} (custom H.264)",
        "body": notes,
        "draft": False,
        "prerelease": False,
        "make_latest": "true",
    })
    result = subprocess.run(
        ["gh", "api", "-X", "POST", f"repos/{args.repo}/releases",
         "--input", "-"],
        input=payload, capture_output=True, text=True,
    )
    if result.returncode != 0:
        fail(f"Release creation failed for {tag}: {result.stderr.strip() or result.stdout.strip()}")
    release = json.loads(result.stdout)
    upload = subprocess.run(
        ["gh", "release", "upload", tag, args.asset, "--repo", args.repo],
        capture_output=True, text=True,
    )
    if upload.returncode != 0:
        fail(f"Asset upload failed for {tag}: {upload.stderr.strip() or upload.stdout.strip()}")
    print(f"Published {release.get('html_url', tag)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("apply-wiring").set_defaults(func=cmd_apply_wiring)
    sub.add_parser("verify").set_defaults(func=cmd_verify)
    sub.add_parser("guard").set_defaults(func=cmd_guard)
    sub.add_parser("readme").set_defaults(func=cmd_readme)
    meta = sub.add_parser("metadata")
    meta.add_argument("--version", required=True)
    meta.add_argument("--repo", required=True)
    meta.add_argument("--notes", required=True)
    meta.set_defaults(func=cmd_metadata)
    pub = sub.add_parser("publish")
    pub.add_argument("--version", required=True)
    pub.add_argument("--repo", required=True)
    pub.add_argument("--notes", required=True)
    pub.add_argument("--asset", required=True)
    pub.add_argument("--target", required=True)
    pub.set_defaults(func=cmd_publish)
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
