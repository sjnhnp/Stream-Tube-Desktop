#!/usr/bin/env python3
"""Unified release helper for Stream Tube (Windows / macOS / Android).

Subcommands:
  prepare   Resolve unified release tag, platform versions, build matrices, and initial notes.
  finalize  Clean up superseded APKs, merge SHA256SUMS.txt, and regenerate final release notes.
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import re
import subprocess
import sys
from pathlib import Path

WIN_ARCH_MATRIX = {
    "x64": {
        "arch": "x64",
        "runner": "windows-latest",
        "cmake_arch": "x64",
        "mpv_url": "https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261111/mpv-dev-x86_64-20261111-git-bcde6b93cc.7z",
        "mpv_sha256": "273c079b11ea5575822f972756f4c9a71149a5c10130353abeb8586738938452",
    },
    "arm64": {
        "arch": "arm64",
        "runner": "windows-11-arm",
        "cmake_arch": "ARM64",
        "mpv_url": "https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261111/mpv-dev-aarch64-20261111-git-bcde6b93cc.7z",
        "mpv_sha256": "a42c1cebf7366a957c7c321a20df414b80d4a55bbc65ded032d78b749c8d6445",
    },
}

MAC_ARCH_MATRIX = {
    "arm64": {
        "arch": "arm64",
        "runner": "macos-15",
    },
    "x64": {
        "arch": "x64",
        "runner": "macos-15-intel",
    },
}

VERSION_RE = re.compile(r"^\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?$")


def strip_prefix(s: str) -> str:
    s = re.sub(r"^(?:windows-|win-|macos-|mac-|desktop-|android-)", "", s.strip(), flags=re.IGNORECASE)
    s = re.sub(r"^[vV]", "", s)
    return s.strip()


def parse_ver(v: str) -> tuple[int, int, int, int, int]:
    v = strip_prefix(v)
    core, pre = (v.split("-", 1) + [""])[:2]
    nums = [int(p) if p.isdigit() else 0 for p in core.split(".")]
    while len(nums) < 3:
        nums.append(0)
    pre_low = pre.lower()
    if not pre_low:
        stage = 9
    elif pre_low.startswith("rc"):
        stage = 3
    elif pre_low.startswith("beta"):
        stage = 2
    elif pre_low.startswith("alpha"):
        stage = 1
    else:
        stage = 0
    digits = "".join(c for c in pre_low if c.isdigit())
    pre_num = int(digits) if digits else 0
    return (nums[0], nums[1], nums[2], stage, pre_num)


def bump_version(ver: str) -> str:
    if "-" in ver:
        base, pre = ver.split("-", 1)
        m = re.match(r"^(.*?)(\d+)$", pre)
        if m:
            return f"{base}-{m.group(1)}{int(m.group(2)) + 1}"
        ver = base
    parts = ver.split(".")
    if parts and parts[-1].isdigit():
        parts[-1] = str(int(parts[-1]) + 1)
        return ".".join(parts)
    raise ValueError(f"Cannot increment version: {ver}")


def read_cargo_version() -> str:
    text = Path("Cargo.toml").read_text(encoding="utf-8")
    m = re.search(r'^version\s*=\s*"([^"]+)"', text, flags=re.MULTILINE)
    return m.group(1) if m else "1.0.7"


def read_gradle_version() -> str:
    text = Path("Android/StreamTube-Android/app/build.gradle.kts").read_text(encoding="utf-8")
    m = re.search(r'versionName\b[^\n]*(?:\?:|=)\s*"([^"]+)"', text)
    return m.group(1) if m else "1.2.3"


def is_desktop_or_unified_release(rel: dict) -> bool:
    tag = (rel.get("tag_name") or "").strip().lower()
    if tag.startswith("android-"):
        return False
    if tag.startswith(("v", "win-v", "windows-v", "macos-v", "mac-v")):
        return True
    for asset in rel.get("assets") or []:
        name = (asset.get("name") or "").lower()
        if (name.endswith(".exe") and "setup" in name) or name.endswith(".dmg") or ("windows" in name and name.endswith(".zip")):
            return True
    return False


def is_android_release(rel: dict) -> bool:
    tag = (rel.get("tag_name") or "").strip().lower()
    if tag.startswith("android-v"):
        return True
    for asset in rel.get("assets") or []:
        name = (asset.get("name") or "").lower()
        if name.endswith(".apk"):
            return True
    return False


def extract_apk_version(name: str) -> str | None:
    if not name.lower().endswith(".apk"):
        return None
    m = re.search(r"(\d+\.\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?)", name[:-4])
    return m.group(1) if m else None


def extract_android_version(rel: dict) -> str | None:
    best = None
    for asset in rel.get("assets") or []:
        v = extract_apk_version((asset.get("name") or "").strip())
        if v and (best is None or parse_ver(v) > parse_ver(best)):
            best = v
    if best:
        return best
    tag = (rel.get("tag_name") or "").strip()
    if tag.lower().startswith("android-"):
        ver = strip_prefix(tag)
        if VERSION_RE.match(ver):
            return ver
    return None


def git(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(["git", *args], capture_output=True, text=True, check=False)


def fetch_releases(repo: str) -> list[dict]:
    proc = subprocess.run(
        ["gh", "api", f"repos/{repo}/releases?per_page=50"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0 or not proc.stdout.strip():
        return []
    data = json.loads(proc.stdout)
    if not isinstance(data, list):
        return []
    data.sort(key=lambda r: r.get("created_at") or "", reverse=True)
    return [r for r in data if isinstance(r, dict)]


def build_changelog_details(repo: str, tag: str, prev_tag: str) -> list[str]:
    rev_range = None
    if prev_tag and git("rev-parse", "--verify", f"refs/tags/{prev_tag}").returncode == 0:
        rev_range = f"{prev_tag}..HEAD"

    if rev_range:
        log = git("log", rev_range, "--first-parent", "--pretty=format:%h%x1f%s%x1f%b%x1e").stdout
        entries = [e.strip() for e in log.split("\x1e") if e.strip()]
        summary = f"更新内容（自 {prev_tag} 以来，共 {len(entries)} 条提交，点击展开）"
    else:
        log = git("log", "-n", "15", "--first-parent", "--pretty=format:%h%x1f%s%x1f%b%x1e").stdout
        entries = [e.strip() for e in log.split("\x1e") if e.strip()]
        summary = f"最近更新内容（共 {len(entries)} 条提交，点击展开）"

    lines = [
        "<details>",
        f"<summary>{summary}</summary>",
        "",
    ]

    if not entries:
        lines.append("- 基于相同代码提交重新构建，无新增代码变更。")
    else:
        for entry in entries:
            parts = entry.split("\x1f")
            short_sha = parts[0].strip()
            subject = parts[1].strip() if len(parts) > 1 else ""
            body = parts[2].strip() if len(parts) > 2 else ""
            lines.append(f"- **{subject}** (`{short_sha}`)")
            # Keep concise bullet summaries only for upstream sync commits so the changelog stays tidy.
            if body and subject.lower().startswith(("chore(sync)", "merge ")):
                added = 0
                for b_line in body.splitlines():
                    b_line = b_line.strip()
                    if not b_line:
                        continue
                    if b_line.startswith(("- ", "* ")):
                        lines.append(f"  {b_line}")
                    else:
                        lines.append(f"  - {b_line}")
                    added += 1
                    if added >= 8:
                        break

    if prev_tag:
        lines.extend([
            "",
            f"**完整提交对比**: https://github.com/{repo}/compare/{prev_tag}...{tag}",
        ])

    lines.extend(["", "</details>"])
    return lines


def build_download_section_from_assets(asset_names: list[str]) -> list[str]:
    names = sorted(asset_names)
    win_x64 = [n for n in names if "windows-x64" in n.lower()]
    win_arm64 = [n for n in names if "windows-arm64" in n.lower()]
    mac_arm64 = [n for n in names if "macos-arm64" in n.lower() and n.lower().endswith(".dmg")]
    mac_x64 = [n for n in names if "macos-x64" in n.lower() and n.lower().endswith(".dmg")]
    apks = [n for n in names if n.lower().endswith(".apk")]

    lines = ["## Download", ""]
    if win_x64:
        joined = " / ".join(f"**`{n}`**" for n in win_x64)
        lines.append(f"- **Windows x64（常规 Intel / AMD）**：{joined}")
    if win_arm64:
        joined = " / ".join(f"**`{n}`**" for n in win_arm64)
        lines.append(f"- **Windows ARM64（骁龙 / ARM 电脑）**：{joined}")
    if mac_arm64 or mac_x64:
        mac_parts = []
        if mac_arm64:
            mac_parts.append(f"Apple Silicon: **`{mac_arm64[0]}`**")
        if mac_x64:
            mac_parts.append(f"Intel: **`{mac_x64[0]}`**")
        lines.append(f"- **macOS（内置 libmpv，macOS 13.0+）**：{' / '.join(mac_parts)}")
        lines.append("  - 首次打开若提示无法验证开发者或已损坏，在终端运行：`xattr -cr \"/Applications/Stream Tube.app\"`")
    if apks:
        lines.append(f"- **Android（车机 / 手机 32 & 64 位通用，Android 8.0+）**：**`{apks[-1]}`**")
    if len(lines) == 2:
        lines.append("- 下载下方对应平台安装包即可，支持各平台应用内自动更新。")
    return lines


def build_release_notes(
    repo: str,
    tag: str,
    desktop_version: str,
    prev_tag: str,
    asset_names: list[str],
) -> str:
    lines = [
        f"# Stream Tube {desktop_version}",
        "",
        *build_download_section_from_assets(asset_names),
        "",
        *build_changelog_details(repo, tag, prev_tag),
    ]
    return "\n".join(lines) + "\n"


def planned_assets(
    desktop_version: str,
    android_version: str,
    win_arches: list[str],
    mac_arches: list[str],
    build_android: bool,
) -> list[str]:
    assets: list[str] = []
    for a in win_arches:
        assets.append(f"StreamTube-{desktop_version}-windows-{a}-setup.exe")
        assets.append(f"StreamTube-{desktop_version}-windows-{a}.zip")
    for a in mac_arches:
        assets.append(f"StreamTube-{desktop_version}-macos-{a}.dmg")
    if build_android:
        assets.append(f"StreamTube-Android-{android_version}.apk")
    return assets


def cmd_prepare(args: argparse.Namespace) -> None:
    target = os.environ["INPUT_TARGET"].strip()
    raw_version = os.environ.get("INPUT_VERSION", "").strip()
    raw_android = os.environ.get("INPUT_ANDROID_VERSION", "").strip()
    append_to_latest = os.environ.get("INPUT_APPEND_TO_LATEST", "false").strip().lower() == "true"
    repo = os.environ["GH_REPO"]
    run_number = int(os.environ.get("RUN_NUMBER", "1"))

    if target == "windows-x64":
        win_arches, mac_arches, build_android = ["x64"], [], False
    elif target == "windows-x64-android":
        win_arches, mac_arches, build_android = ["x64"], [], True
    elif target == "windows-arm64":
        win_arches, mac_arches, build_android = ["arm64"], [], False
    elif target == "windows-all":
        win_arches, mac_arches, build_android = ["x64", "arm64"], [], False
    elif target == "macos-arm64":
        win_arches, mac_arches, build_android = [], ["arm64"], False
    elif target == "macos-x64":
        win_arches, mac_arches, build_android = [], ["x64"], False
    elif target == "macos-all":
        win_arches, mac_arches, build_android = [], ["arm64", "x64"], False
    elif target == "android":
        win_arches, mac_arches, build_android = [], [], True
    else:  # all
        win_arches, mac_arches, build_android = ["x64", "arm64"], ["arm64", "x64"], True

    releases = fetch_releases(repo)
    published = [r for r in releases if not r.get("draft")]
    published_tags = {r.get("tag_name", "") for r in published}

    best_desktop_ver = None
    for r in published:
        if not is_desktop_or_unified_release(r):
            continue
        v = strip_prefix(r.get("tag_name") or "")
        if VERSION_RE.match(v) and (best_desktop_ver is None or parse_ver(v) > parse_ver(best_desktop_ver)):
            best_desktop_ver = v

    best_android_ver = None
    for r in published:
        if not is_android_release(r):
            continue
        v = extract_android_version(r)
        if v and (best_android_ver is None or parse_ver(v) > parse_ver(best_android_ver)):
            best_android_ver = v

    cargo_ver = read_cargo_version()
    gradle_ver = read_gradle_version()

    existing_release: dict | None = None
    if raw_version:
        desktop_version = strip_prefix(raw_version)
        if not VERSION_RE.match(desktop_version):
            sys.exit(f"Invalid version format: {raw_version}")
        tag = f"v{desktop_version}"
        existing_release = next((r for r in published if r.get("tag_name") == tag), None)
    elif append_to_latest and published:
        existing_release = published[0]
        tag = (existing_release.get("tag_name") or "").strip()
        parsed_existing = strip_prefix(tag)
        desktop_version = parsed_existing if VERSION_RE.match(parsed_existing) else (best_desktop_ver or cargo_ver)
    else:
        if best_desktop_ver is None:
            desktop_version = cargo_ver
        elif parse_ver(cargo_ver) > parse_ver(best_desktop_ver):
            desktop_version = cargo_ver
        else:
            desktop_version = bump_version(best_desktop_ver)
        tag = f"v{desktop_version}"
        while tag in published_tags:
            desktop_version = bump_version(desktop_version)
            tag = f"v{desktop_version}"

    if raw_android:
        android_version = strip_prefix(raw_android)
        if not VERSION_RE.match(android_version):
            sys.exit(f"Invalid Android version format: {raw_android}")
    else:
        if best_android_ver is None:
            android_version = gradle_ver
        elif parse_ver(gradle_ver) > parse_ver(best_android_ver):
            android_version = gradle_ver
        else:
            android_version = bump_version(best_android_ver)

    prev_tag = ""
    for r in published:
        t = (r.get("tag_name") or "").strip()
        if t and t != tag and git("rev-parse", "--verify", f"refs/tags/{t}").returncode == 0:
            prev_tag = t
            break

    existing_asset_names = [
        (a.get("name") or "").strip()
        for a in (existing_release.get("assets") or [])
        if (a.get("name") or "").strip()
    ] if existing_release else []
    preview_assets = sorted(
        set(existing_asset_names)
        | set(planned_assets(desktop_version, android_version, win_arches, mac_arches, build_android))
    )

    notes = build_release_notes(repo, tag, desktop_version, prev_tag, preview_assets)
    notes_path = Path(args.notes_out)
    notes_path.parent.mkdir(parents=True, exist_ok=True)
    notes_path.write_text(notes, encoding="utf-8")

    android_version_code = 100 + run_number
    win_matrix = [WIN_ARCH_MATRIX[a] for a in win_arches]
    mac_matrix = [MAC_ARCH_MATRIX[a] for a in mac_arches]

    print(
        f"Resolved unified tag={tag}, desktop_version={desktop_version}, "
        f"android_version={android_version} (code={android_version_code}), "
        f"prev_tag={prev_tag}, append={bool(existing_release)}, "
        f"win={win_arches}, mac={mac_arches}, android={build_android}"
    )

    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        out.write(f"tag={tag}\n")
        out.write(f"desktop_version={desktop_version}\n")
        out.write(f"android_version={android_version}\n")
        out.write(f"android_version_code={android_version_code}\n")
        out.write(f"prev_tag={prev_tag}\n")
        out.write(f"build_windows={'true' if win_arches else 'false'}\n")
        out.write(f"build_macos={'true' if mac_arches else 'false'}\n")
        out.write(f"build_android={'true' if build_android else 'false'}\n")
        out.write(f"win_matrix={json.dumps(win_matrix)}\n")
        out.write(f"mac_matrix={json.dumps(mac_matrix)}\n")


def cmd_finalize(args: argparse.Namespace) -> None:
    repo = os.environ["GH_REPO"]
    tag = os.environ["RELEASE_TAG"]
    desktop_version = os.environ["DESKTOP_VERSION"]
    android_version = os.environ.get("ANDROID_VERSION", "").strip()
    prev_tag = os.environ.get("PREV_TAG", "").strip()
    built_android = os.environ.get("BUILT_ANDROID", "false").strip().lower() == "true"

    info = json.loads(subprocess.check_output(["gh", "release", "view", tag, "--json", "assets"], text=True))
    asset_names = {a["name"] for a in info.get("assets", [])}

    # Remove older APK assets if a newly built APK was uploaded into an existing release.
    superseded_assets: list[str] = []
    if built_android and android_version:
        expected_apk = f"StreamTube-Android-{android_version}.apk"
        if expected_apk in asset_names:
            for name in sorted(asset_names):
                if name.lower().endswith(".apk") and name != expected_apk:
                    superseded_assets.append(name)
                    asset_names.discard(name)

    temp_sum_assets = sorted(
        n for n in asset_names
        if re.match(r"^SHA256SUMS-(?:windows|macos|android).*\.txt$", n)
    )

    merged: dict[str, str] = {}
    ordered_files: list[str] = []
    sums_dir = Path(args.sums_dir)
    if (sums_dir / "SHA256SUMS.txt").is_file():
        ordered_files.append(str(sums_dir / "SHA256SUMS.txt"))
    ordered_files.extend(sorted(glob.glob(str(sums_dir / "SHA256SUMS-*.txt"))))

    for path in ordered_files:
        with open(path, encoding="utf-8") as f:
            for line in f:
                parts = line.strip().split(None, 1)
                if len(parts) == 2:
                    digest, fname = parts[0].lower(), parts[1].lstrip("*")
                    if fname in asset_names and not fname.startswith("SHA256SUMS"):
                        merged[fname] = digest

    sum_lines = [f"{merged[k]}  {k}" for k in sorted(merged)]
    Path(args.sums_out).write_text(("\n".join(sum_lines) + "\n") if sum_lines else "", encoding="utf-8", newline="\n")
    print("\n".join(sum_lines))

    assets_to_delete = sorted(set(temp_sum_assets) | set(superseded_assets))
    Path(args.delete_list).write_text(
        ("\n".join(assets_to_delete) + "\n") if assets_to_delete else "",
        encoding="utf-8",
        newline="\n",
    )

    final_assets = [n for n in sorted(asset_names) if not n.startswith("SHA256SUMS")]
    notes = build_release_notes(repo, tag, desktop_version, prev_tag, final_assets)
    Path(args.notes_out).write_text(notes, encoding="utf-8", newline="\n")


def main() -> None:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_prep = sub.add_parser("prepare")
    p_prep.add_argument("--notes-out", required=True)

    p_fin = sub.add_parser("finalize")
    p_fin.add_argument("--sums-dir", required=True)
    p_fin.add_argument("--sums-out", required=True)
    p_fin.add_argument("--delete-list", required=True)
    p_fin.add_argument("--notes-out", required=True)

    args = parser.parse_args()
    if args.cmd == "prepare":
        cmd_prepare(args)
    else:
        cmd_finalize(args)


if __name__ == "__main__":
    main()
