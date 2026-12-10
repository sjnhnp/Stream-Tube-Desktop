#!/usr/bin/env bash
set -euo pipefail

# Packages a self-contained macOS .app bundle (with libmpv + transitive dylibs)
# and wraps it in a compressed UDZO .dmg installer.
#
# Usage:
#   packaging/macos/package_dmg.sh <version> <arch> [binary_path] [out_dir]
# Example:
#   packaging/macos/package_dmg.sh 1.0.7 arm64 target/release/streamtube dist

VERSION="${1:?version required}"
ARCH="${2:?arch required (arm64 or x64)}"
BINARY="${3:-target/release/streamtube}"
OUT_DIR="${4:-dist}"

if [ ! -f "$BINARY" ]; then
  echo "Error: binary not found at $BINARY" >&2
  exit 1
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/streamtube-macos-pkg.XXXXXX")"
trap 'rm -rf "$WORK_DIR"' EXIT

APP_NAME="Stream Tube.app"
STAGE_DIR="$WORK_DIR/dmg-stage"
APP_DIR="$STAGE_DIR/$APP_NAME"
CONTENTS="$APP_DIR/Contents"
MACOS_DIR="$CONTENTS/MacOS"
FRAMEWORKS_DIR="$CONTENTS/Frameworks"
RESOURCES_DIR="$CONTENTS/Resources"

mkdir -p "$MACOS_DIR" "$FRAMEWORKS_DIR" "$RESOURCES_DIR" "$OUT_DIR"

echo "==> Copying streamtube binary ($ARCH)..."
cp "$BINARY" "$MACOS_DIR/streamtube"
chmod 0755 "$MACOS_DIR/streamtube"

echo "==> Generating AppIcon.icns..."
ICONSET="$WORK_DIR/AppIcon.iconset"
mkdir -p "$ICONSET"
for spec in \
  "16:icon_16x16.png" \
  "32:icon_16x16@2x.png" \
  "32:icon_32x32.png" \
  "64:icon_32x32@2x.png" \
  "128:icon_128x128.png" \
  "256:icon_128x128@2x.png" \
  "256:icon_256x256.png" \
  "512:icon_256x256@2x.png" \
  "512:icon_512x512.png" \
  "1024:icon_512x512@2x.png"
do
  size="${spec%%:*}"
  fname="${spec#*:}"
  sips -z "$size" "$size" assets/logo.png --out "$ICONSET/$fname" >/dev/null
done
iconutil -c icns "$ICONSET" -o "$RESOURCES_DIR/AppIcon.icns"

echo "==> Writing Info.plist..."
cat > "$CONTENTS/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>Stream Tube</string>
  <key>CFBundleDisplayName</key>
  <string>Stream Tube</string>
  <key>CFBundleIdentifier</key>
  <string>io.github.sjnhnp.streamtube</string>
  <key>CFBundleVersion</key>
  <string>${VERSION}</string>
  <key>CFBundleShortVersionString</key>
  <string>${VERSION}</string>
  <key>CFBundleExecutable</key>
  <string>streamtube</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>LSMinimumSystemVersion</key>
  <string>13.0</string>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSSupportsAutomaticGraphicsSwitching</key>
  <true/>
  <key>CFBundleURLTypes</key>
  <array>
    <dict>
      <key>CFBundleURLName</key>
      <string>Stream Tube URL</string>
      <key>CFBundleURLSchemes</key>
      <array>
        <string>streamtube</string>
      </array>
    </dict>
  </array>
</dict>
</plist>
EOF

echo "==> Bundling libmpv.2.dylib and all transitive non-system dylibs..."
BREW_PREFIX="$(brew --prefix)"
LIBMPV_SRC=""
for cand in "$BREW_PREFIX/opt/mpv/lib/libmpv.2.dylib" "$BREW_PREFIX/lib/libmpv.2.dylib"; do
  if [ -f "$cand" ]; then
    LIBMPV_SRC="$cand"
    break
  fi
done
if [ -z "$LIBMPV_SRC" ]; then
  echo "Error: libmpv.2.dylib not found under $BREW_PREFIX" >&2
  exit 1
fi
echo "    Found libmpv: $LIBMPV_SRC"

python3 - "$MACOS_DIR/streamtube" "$LIBMPV_SRC" "$FRAMEWORKS_DIR" "$BREW_PREFIX" <<'PY'
import os
import shutil
import subprocess
import sys
from collections import deque
from pathlib import Path

main_bin = Path(sys.argv[1])
libmpv_src = Path(sys.argv[2])
frameworks_dir = Path(sys.argv[3])
brew_prefix = Path(sys.argv[4])

SYSTEM_PREFIXES = ("/usr/lib/", "/System/Library/")

def is_system_lib(ref: str) -> bool:
    return ref.startswith(SYSTEM_PREFIXES)

def otool_deps(path: Path) -> list[str]:
    out = subprocess.check_output(["otool", "-L", str(path)], text=True)
    lines = out.splitlines()[1:]
    deps = []
    for line in lines:
        s = line.strip()
        if not s:
            continue
        dep = s.split(" (", 1)[0].strip()
        if dep:
            deps.append(dep)
    return deps

def otool_id(path: Path) -> str | None:
    out = subprocess.check_output(["otool", "-D", str(path)], text=True)
    lines = [l.strip() for l in out.splitlines()[1:] if l.strip()]
    return lines[0] if lines else None

def otool_rpaths(path: Path) -> list[str]:
    out = subprocess.check_output(["otool", "-l", str(path)], text=True)
    rpaths = []
    lines = out.splitlines()
    for i, line in enumerate(lines):
        if "cmd LC_RPATH" in line:
            for j in range(i + 1, min(i + 6, len(lines))):
                s = lines[j].strip()
                if s.startswith("path "):
                    rpaths.append(s[5:].split(" (offset", 1)[0].strip())
                    break
    return rpaths

# Build fallback index of all Homebrew dylibs in case an @rpath entry lives in opt/*/lib.
brew_lib_index: dict[str, Path] = {}
for base in [brew_prefix / "lib", brew_prefix / "opt"]:
    if not base.exists():
        continue
    if base.name == "lib":
        for p in base.glob("*.dylib"):
            brew_lib_index.setdefault(p.name, p)
    else:
        for opt_dir in base.iterdir():
            lib_dir = opt_dir / "lib"
            if lib_dir.is_dir():
                for p in lib_dir.glob("*.dylib"):
                    brew_lib_index.setdefault(p.name, p)

def resolve_dep(ref: str, loader_src: Path, rpaths: list[str]) -> Path:
    loader_dirs = [loader_src.parent]
    resolved_parent = loader_src.resolve().parent
    if resolved_parent != loader_src.parent:
        loader_dirs.append(resolved_parent)

    if ref.startswith("/"):
        p = Path(ref)
        if p.exists():
            return p
    elif ref.startswith("@loader_path/"):
        rel = ref[len("@loader_path/"):]
        for d in loader_dirs:
            cand = (d / rel)
            if cand.exists():
                return cand
    elif ref.startswith("@executable_path/"):
        rel = ref[len("@executable_path/"):]
        for d in loader_dirs:
            cand = (d / rel)
            if cand.exists():
                return cand
    elif ref.startswith("@rpath/"):
        rel = ref[len("@rpath/"):]
        for rp in rpaths:
            if rp.startswith("@loader_path"):
                tail = rp[len("@loader_path"):].lstrip("/")
                for d in loader_dirs:
                    cand = (d / tail / rel) if tail else (d / rel)
                    if cand.exists():
                        return cand
            elif rp.startswith("/"):
                cand = Path(rp) / rel
                if cand.exists():
                    return cand
        for d in loader_dirs:
            cand = d / rel
            if cand.exists():
                return cand

    name = Path(ref).name
    if name in brew_lib_index:
        return brew_lib_index[name]
    raise RuntimeError(f"Could not resolve dylib dependency '{ref}' referenced by '{loader_src}'")

# Map canonical realpath -> bundled primary filename in Frameworks/
realpath_to_primary: dict[Path, str] = {}
# Map bundled filename -> original source path (for BFS processing)
processed_files: set[str] = set()
queue: deque[tuple[Path, Path, bool]] = deque()

def ensure_bundled(src: Path, requested_name: str) -> str:
    real = src.resolve()
    if real in realpath_to_primary:
        primary = realpath_to_primary[real]
        if requested_name != primary:
            alias = frameworks_dir / requested_name
            if not alias.exists() and not alias.is_symlink():
                alias.symlink_to(primary)
        return primary

    dst = frameworks_dir / requested_name
    shutil.copy2(real, dst)
    os.chmod(dst, 0o755)
    realpath_to_primary[real] = requested_name
    queue.append((src, dst, False))
    return requested_name

# Seed BFS with main binary and libmpv.2.dylib
queue.append((main_bin, main_bin, True))
ensure_bundled(libmpv_src, "libmpv.2.dylib")

while queue:
    src_path, dst_path, is_main = queue.popleft()
    key = "__MAIN__" if is_main else dst_path.name
    if key in processed_files:
        continue
    processed_files.add(key)

    own_id = None if is_main else otool_id(src_path)
    rpaths = otool_rpaths(src_path)
    deps = otool_deps(src_path)

    if not is_main:
        subprocess.run(
            ["install_name_tool", "-id", f"@loader_path/{dst_path.name}", str(dst_path)],
            check=True,
        )

    for ref in deps:
        if is_system_lib(ref):
            continue
        if own_id and ref == own_id:
            continue
        dep_src = resolve_dep(ref, src_path, rpaths)
        req_name = Path(ref).name
        primary_name = ensure_bundled(dep_src, req_name)
        new_ref = (
            f"@executable_path/../Frameworks/{primary_name}"
            if is_main
            else f"@loader_path/{primary_name}"
        )
        if ref != new_ref:
            subprocess.run(
                ["install_name_tool", "-change", ref, new_ref, str(dst_path)],
                check=True,
            )

# Ensure main binary has @executable_path/../Frameworks in LC_RPATH
subprocess.run(
    ["install_name_tool", "-add_rpath", "@executable_path/../Frameworks", str(main_bin)],
    check=False,
    stderr=subprocess.DEVNULL,
)

# Verify no non-system external references remain anywhere in the bundle
bad = []
check_targets = [main_bin] + sorted(
    p for p in frameworks_dir.iterdir() if p.is_file() and not p.is_symlink()
)
for target in check_targets:
    own = None if target == main_bin else otool_id(target)
    for ref in otool_deps(target):
        if own and ref == own:
            continue
        if is_system_lib(ref):
            continue
        if ref.startswith(("@loader_path/", "@executable_path/")):
            continue
        bad.append(f"{target.name} -> {ref}")

if bad:
    raise RuntimeError("Unrelocated dylib references remain:\n  " + "\n  ".join(bad))

real_count = len([p for p in frameworks_dir.iterdir() if p.is_file() and not p.is_symlink()])
print(f"    Bundled and verified {real_count} self-contained dylibs in Contents/Frameworks/")
PY

echo "==> Ad-hoc code signing bundled Frameworks and .app..."
for bin in "$FRAMEWORKS_DIR"/*; do
  if [ -f "$bin" ] && [ ! -L "$bin" ]; then
    codesign --force --sign - "$bin"
  fi
done
codesign --force --sign - "$MACOS_DIR/streamtube"
codesign --force --deep --sign - "$APP_DIR"
codesign --verify --deep --strict "$APP_DIR"

echo "==> Smoke testing bundled libmpv.2.dylib in isolated environment..."
env -u DYLD_LIBRARY_PATH -u DYLD_FALLBACK_LIBRARY_PATH python3 - "$FRAMEWORKS_DIR/libmpv.2.dylib" <<'PY'
import ctypes, sys
lib = ctypes.CDLL(sys.argv[1])
lib.mpv_client_api_version.restype = ctypes.c_ulong
ver = lib.mpv_client_api_version()
print(f"    Bundled libmpv loaded successfully! mpv_client_api_version = {ver:#x}")
assert ver > 0, "unexpected mpv client api version"
PY

echo "==> Creating DMG image..."
ln -s /Applications "$STAGE_DIR/Applications"
DMG_NAME="StreamTube-${VERSION}-macos-${ARCH}.dmg"
DMG_PATH="$OUT_DIR/$DMG_NAME"
rm -f "$DMG_PATH"
hdiutil create \
  -volname "Stream Tube ${VERSION}" \
  -srcfolder "$STAGE_DIR" \
  -ov \
  -format UDZO \
  "$DMG_PATH"

echo "==> Writing SHA256SUMS-macos-${ARCH}.txt..."
(
  cd "$OUT_DIR"
  shasum -a 256 "$DMG_NAME" > "SHA256SUMS-macos-${ARCH}.txt"
  cat "SHA256SUMS-macos-${ARCH}.txt"
)
ls -lh "$DMG_PATH"
