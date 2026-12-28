//! In-app updates from the project's GitHub releases (pre-releases included).
use crate::api::http;
use crate::i18n::tf;
use crate::store;
use crate::ui::{blocking, toast};
use gpui_kit::*;
use anyhow::{Context as _, Result, anyhow};
use serde_json::Value;
use std::sync::atomic::{AtomicBool, Ordering};

const REPO: &str = "sjnhnp/Stream-Tube-Desktop";
const RELEASE_REPOS: [&str; 1] = [REPO];
pub const RELEASES_PAGE: &str = "https://github.com/sjnhnp/Stream-Tube-Desktop/releases";

#[derive(Clone, Debug)]
pub struct Release {
    pub tag: String,
    pub name: String,
    pub notes: String,
    pub page: String,
    pub prerelease: bool,
    /// installer (Windows) or archive (Linux) for this platform
    pub asset: Option<Asset>,
}

#[derive(Clone, Debug)]
pub struct Asset {
    pub name: String,
    pub url: String,
    pub size: u64,
    /// SHA-256 that GitHub reports for the file (lowercase hex)
    pub sha256: Option<String>,
}

#[derive(Clone, Debug, Default)]
pub enum Status {
    #[default]
    Idle,
    Checking,
    UpToDate,
    Available(Release),
    Downloading(Release, f32),
    Error(String),
}

#[derive(Default)]
pub struct Updates {
    pub status: Status,
}
impl Global for Updates {}

static BUSY: AtomicBool = AtomicBool::new(false);

pub fn current_version() -> &'static str {
    option_env!("APP_VERSION")
        .filter(|v| !v.is_empty())
        .unwrap_or(env!("CARGO_PKG_VERSION"))
}

fn strip_tag_prefix(v: &str) -> &str {
    let v = v.trim();
    for prefix in ["windows-", "win-", "macos-", "mac-", "desktop-", "android-"] {
        if v.get(..prefix.len()).is_some_and(|p| p.eq_ignore_ascii_case(prefix)) {
            return v[prefix.len()..].trim_start_matches(['v', 'V']);
        }
    }
    v.trim_start_matches(['v', 'V'])
}

/// (major, minor, patch, stage, stage number). A plain release ranks above any
/// alpha / beta / rc of the same number.
fn parse_version(v: &str) -> (u64, u64, u64, u32, u64) {
    let v = strip_tag_prefix(v);
    let (core, pre) = v.split_once('-').unwrap_or((v, ""));
    let mut n = core.split('.').map(|p| p.parse::<u64>().unwrap_or(0));
    let (a, b, c) = (n.next().unwrap_or(0), n.next().unwrap_or(0), n.next().unwrap_or(0));
    let pre = pre.to_ascii_lowercase();
    let stage = if pre.is_empty() {
        9
    } else if pre.starts_with("rc") {
        3
    } else if pre.starts_with("beta") {
        2
    } else if pre.starts_with("alpha") {
        1
    } else {
        0
    };
    let num = pre.chars().filter(|c| c.is_ascii_digit()).collect::<String>().parse().unwrap_or(0);
    (a, b, c, stage, num)
}

pub fn is_newer(tag: &str, current: &str) -> bool {
    parse_version(tag) > parse_version(current)
}

fn want_asset_for(name: &str, os: &str, aarch64: bool) -> bool {
    let n = name.to_ascii_lowercase();
    match os {
        "windows" => {
            if !(n.ends_with(".exe") && n.contains("setup")) {
                return false;
            }
            let is_arm64 = n.contains("arm64") || n.contains("aarch64");
            if aarch64 { is_arm64 } else { !is_arm64 }
        }
        "macos" => {
            if !(n.contains("macos") && n.ends_with(".dmg")) {
                return false;
            }
            let is_arm64 = n.contains("arm64") || n.contains("aarch64");
            if aarch64 { is_arm64 } else { !is_arm64 }
        }
        _ => n.contains("linux") && (n.ends_with(".tar.gz") || n.ends_with(".appimage")),
    }
}

fn pick_asset(assets: &[Value]) -> Option<Asset> {
    let want = |name: &str| want_asset_for(name, std::env::consts::OS, cfg!(target_arch = "aarch64"));
    assets.iter().find_map(|a| {
        let name = a.get("name")?.as_str()?;
        if !want(name) {
            return None;
        }
        let url = a.get("browser_download_url")?.as_str()?;
        // only files of this project's releases, saved under a plain file name
        let plain = !name.is_empty() && !name.contains(['/', '\\', ':']) && !name.starts_with('.');
        let ours = RELEASE_REPOS.iter().any(|repo| url.starts_with(&format!("https://github.com/{repo}/releases/download/")));
        if !plain || !ours {
            return None;
        }
        let sha256 = a
            .get("digest")
            .and_then(Value::as_str)
            .and_then(|d| d.strip_prefix("sha256:"))
            .filter(|h| h.len() == 64 && h.bytes().all(|b| b.is_ascii_hexdigit()))
            .map(str::to_ascii_lowercase);
        Some(Asset { name: name.to_string(), url: url.to_string(), size: a.get("size").and_then(Value::as_u64).unwrap_or(0), sha256 })
    })
}

/// SHA-256 of a file, as lowercase hex.
pub(crate) fn file_sha256(path: &std::path::Path) -> Result<String> {
    use sha2::{Digest, Sha256};
    use std::io::Read;
    let mut f = std::fs::File::open(path)?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

/// Selects the newest non-draft release from a GitHub releases JSON array
/// that includes an installer/archive for this platform, so releases for other
/// platforms (e.g. Android APKs) never mask or trigger false desktop updates.
fn select_release(list: &[Value], current: &str) -> Option<Release> {
    let (tag, r, asset) = list
        .iter()
        .filter(|r| !r.get("draft").and_then(Value::as_bool).unwrap_or(false))
        .filter_map(|r| {
            let tag = r.get("tag_name")?.as_str()?.to_string();
            let asset = r.get("assets").and_then(Value::as_array).and_then(|a| pick_asset(a))?;
            Some((tag, r, asset))
        })
        .max_by(|a, b| parse_version(&a.0).cmp(&parse_version(&b.0)))?;
    if !is_newer(&tag, current) {
        return None;
    }
    let s = |k: &str| r.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
    Some(Release {
        name: Some(s("name")).filter(|n| !n.is_empty()).unwrap_or_else(|| tag.clone()),
        tag,
        notes: s("body"),
        page: s("html_url"),
        prerelease: r.get("prerelease").and_then(Value::as_bool).unwrap_or(false),
        asset: Some(asset),
    })
}

/// Extracts unique release tag names from GitHub's `releases.atom` feed.
fn parse_atom_tags(xml: &str) -> Vec<String> {
    let mut tags = Vec::new();
    let needle = "releases/tag/";
    let mut rest = xml;
    while let Some(idx) = rest.find(needle) {
        let after = &rest[idx + needle.len()..];
        let end = after.find(|c: char| c == '"' || c == '<' || c == '\'' || c.is_whitespace()).unwrap_or(after.len());
        let tag = after[..end].trim();
        if !tag.is_empty() && !tags.iter().any(|t| t == tag) {
            tags.push(tag.to_string());
        }
        rest = &after[end..];
    }
    tags
}

/// Extracts safe asset filenames for `repo`/`tag` from GitHub's `expanded_assets/<tag>` HTML fragment.
fn parse_expanded_assets(html: &str, repo: &str, tag: &str) -> Vec<String> {
    let prefix = format!("/{repo}/releases/download/{tag}/");
    let mut names = Vec::new();
    let mut rest = html;
    while let Some(idx) = rest.find("href=\"") {
        let after = &rest[idx + 6..];
        let Some(end) = after.find('"') else { break };
        let href = &after[..end];
        if let Some(raw) = href.strip_prefix(&prefix) {
            let raw = raw.split(['?', '#']).next().unwrap_or("");
            let name = http::urldecode(raw);
            let safe = !name.is_empty() && !name.contains(['/', '\\', ':']) && !name.starts_with('.');
            if safe && !names.iter().any(|n| n == &name) {
                names.push(name);
            }
        }
        rest = &after[end + 1..];
    }
    names
}

/// Parses a `SHA256SUMS.txt` file for the lowercase 64-hex digest matching `target_name`.
fn parse_sha256_from_sums(text: &str, target_name: &str) -> Option<String> {
    for line in text.lines() {
        let line = line.trim();
        let mut parts = line.splitn(2, char::is_whitespace);
        let Some(hash) = parts.next() else { continue };
        let Some(file) = parts.next() else { continue };
        let hash = hash.trim();
        let file = file.trim().trim_start_matches('*');
        if file == target_name && hash.len() == 64 && hash.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Some(hash.to_ascii_lowercase());
        }
    }
    None
}

/// Fallback when unauthenticated `api.github.com` hits the shared-IP 60 req/hr rate limit (HTTP 403/429).
/// Uses `github.com` web endpoints (`releases.atom` + `expanded_assets/<tag>` + `SHA256SUMS.txt`).
fn check_from_web(current: &str) -> Result<Option<Release>> {
    let atom = http::get_text(&format!("https://github.com/{REPO}/releases.atom"))?;
    let mut candidates: Vec<String> = parse_atom_tags(&atom)
        .into_iter()
        .filter(|tag| !tag.to_ascii_lowercase().starts_with("android-") && is_newer(tag, current))
        .collect();
    candidates.sort_by(|a, b| parse_version(b).cmp(&parse_version(a)));
    for tag in candidates.into_iter().take(5) {
        let html = match http::get_text(&format!("https://github.com/{REPO}/releases/expanded_assets/{tag}")) {
            Ok(h) => h,
            Err(_) => continue,
        };
        let names = parse_expanded_assets(&html, REPO, &tag);
        let Some(name) = names
            .iter()
            .find(|n| want_asset_for(n, std::env::consts::OS, cfg!(target_arch = "aarch64")))
            .cloned()
        else {
            continue;
        };
        let base_dl = format!("https://github.com/{REPO}/releases/download/{tag}");
        let sha256 = if names.iter().any(|n| n == "SHA256SUMS.txt") {
            http::get_text(&format!("{base_dl}/SHA256SUMS.txt"))
                .ok()
                .and_then(|txt| parse_sha256_from_sums(&txt, &name))
        } else {
            None
        };
        let release_name = format!("Stream Tube {}", strip_tag_prefix(&tag));
        return Ok(Some(Release {
            name: release_name,
            page: format!("https://github.com/{REPO}/releases/tag/{tag}"),
            tag,
            notes: String::new(),
            prerelease: false,
            asset: Some(Asset {
                url: format!("{base_dl}/{name}"),
                name,
                size: 0,
                sha256,
            }),
        }));
    }
    Ok(None)
}

/// The newest published release, if it is newer than this build.
pub fn check() -> Result<Option<Release>> {
    let url = format!("https://api.github.com/repos/{REPO}/releases?per_page=30");
    match http::get_json_status(&url) {
        Ok((200..=299, v)) => {
            let list = v.as_array().ok_or_else(|| anyhow!("unexpected reply from GitHub"))?;
            Ok(select_release(list, current_version()))
        }
        Ok((403 | 429, _)) => check_from_web(current_version()),
        Ok((status, _)) => anyhow::bail!("GitHub returned HTTP {status}"),
        Err(e) => check_from_web(current_version()).or(Err(e)),
    }
}

fn set_status(st: Status, cx: &mut App) {
    cx.default_global::<Updates>().status = st;
    cx.refresh_windows();
}

/// Checks GitHub. `manual` reports "up to date" and errors; the startup check stays
/// quiet unless there is something new (and not skipped).
pub fn check_now(manual: bool, cx: &mut App) {
    if matches!(cx.default_global::<Updates>().status, Status::Downloading(_, _)) || BUSY.swap(true, Ordering::SeqCst) {
        return;
    }
    set_status(Status::Checking, cx);
    cx.spawn(async move |cx| {
        let res = blocking(check).await;
        BUSY.store(false, Ordering::SeqCst);
        let _ = cx.update(|cx| match res {
            Ok(Some(rel)) => {
                let skipped = store::kv_get("update_skip").as_deref() == Some(rel.tag.as_str());
                set_status(Status::Available(rel.clone()), cx);
                if manual || !skipped {
                    show_dialog(cx);
                }
            }
            Ok(None) => {
                set_status(Status::UpToDate, cx);
                if manual {
                    toast(cx, tf!("Stream Tube {0} is the latest version", current_version()));
                }
            }
            Err(e) => {
                set_status(if manual { Status::Error(e.to_string()) } else { Status::Idle }, cx);
                if manual {
                    toast(cx, tf!("Could not check for updates: {0}", e));
                }
            }
        });
    })
    .detach();
}

/// Startup check, a few seconds after launch. Also cleans up any previously
/// downloaded installer if `delete_installer_after_update` is enabled.
pub fn check_on_startup(cx: &mut App) {
    if store::settings_snapshot().delete_installer_after_update {
        std::thread::spawn(|| {
            // the installer that just opened this version may still be closing, and
            // Windows doesn't delete a running program
            for _ in 0..12 {
                if delete_installers() {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_secs(5));
            }
        });
    }
    if !store::settings_snapshot().check_updates {
        return;
    }
    cx.spawn(async move |cx| {
        cx.background_executor().timer(std::time::Duration::from_secs(6)).await;
        let _ = cx.update(|cx| check_now(false, cx));
    })
    .detach();
}

/// Where updates keep the installers they download: the app's own folder, and the
/// temp folder the first versions used.
fn installer_dirs() -> Vec<std::path::PathBuf> {
    let mut dirs = vec![store::data_dir().join("update")];
    if cfg!(windows) {
        dirs.push(std::env::temp_dir().join("streamtube-update"));
    }
    dirs
}

/// True from the start of a download until it fails: the installer is about to run.
static INSTALLER_IN_USE: parking_lot::Mutex<bool> = parking_lot::Mutex::new(false);

/// Bytes taken by installers left from earlier updates.
pub fn installers_size() -> u64 {
    if *INSTALLER_IN_USE.lock() { 0 } else { size_of_files(&installer_dirs()) }
}

/// Deletes them. False when some could not be deleted yet.
pub fn delete_installers() -> bool {
    let in_use = INSTALLER_IN_USE.lock();
    *in_use || remove_dirs(&installer_dirs())
}

fn size_of_files(dirs: &[std::path::PathBuf]) -> u64 {
    let files = dirs.iter().filter_map(|d| std::fs::read_dir(d).ok()).flatten().flatten();
    files.filter_map(|f| f.metadata().ok()).filter(|m| m.is_file()).map(|m| m.len()).sum()
}

fn remove_dirs(dirs: &[std::path::PathBuf]) -> bool {
    dirs.iter().fold(true, |ok, d| (std::fs::remove_dir_all(d).is_ok() || !d.exists()) && ok)
}

fn show_dialog(cx: &mut App) {
    if let Some(w) = cx.active_window().or_else(|| cx.windows().into_iter().next()) {
        let _ = w.update(cx, |_, window, cx| crate::ui::app::open_dialog(crate::ui::app::Dialog::Update, window, cx));
    }
}

pub fn skip(cx: &mut App) {
    if let Status::Available(r) = &cx.default_global::<Updates>().status {
        store::kv_set("update_skip", &r.tag);
    }
}

/// Downloads the new version and starts installing it. On Windows the installer
/// runs silently, replaces the app and opens it again.
pub fn install(cx: &mut App) {
    let rel = match &cx.default_global::<Updates>().status {
        Status::Available(r) => r.clone(),
        _ => return,
    };
    let Some(Asset { name, url, size, sha256 }) = rel.asset.clone().filter(|_| cfg!(windows)) else {
        // no installer for this platform: the release page has the downloads
        let _ = open::that(&rel.page);
        return;
    };
    set_status(Status::Downloading(rel.clone(), 0.0), cx);
    let progress = std::sync::Arc::new(parking_lot::Mutex::new(0.0f32));
    let p2 = progress.clone();
    let result: std::sync::Arc<parking_lot::Mutex<Option<Result<std::path::PathBuf>>>> = Default::default();
    let r2 = result.clone();
    *INSTALLER_IN_USE.lock() = true;
    std::thread::spawn(move || {
        let res = (|| -> Result<std::path::PathBuf> {
            // the app's own folder, not a predictable path in a shared temp folder
            let dir = crate::store::data_dir().join("update");
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir)?;
            let path = dir.join(&name);
            let mut f = std::fs::File::create(&path)?;
            http::download_to(&url, &mut f, |done, total| {
                let total = total.unwrap_or(size).max(1);
                *p2.lock() = (done as f32 / total as f32).min(1.0);
                true
            })
            .context("download failed")?;
            drop(f);
            if size > 0 && std::fs::metadata(&path)?.len() != size {
                anyhow::bail!("the download is incomplete");
            }
            // the installer runs only if it is exactly the file GitHub has on the release
            let Some(want) = sha256 else {
                let _ = std::fs::remove_file(&path);
                anyhow::bail!("GitHub gave no checksum for the installer. Download it from the releases page");
            };
            if file_sha256(&path)? != want {
                let _ = std::fs::remove_file(&path);
                anyhow::bail!("the download doesn't match the release's checksum");
            }
            Ok(path)
        })();
        *r2.lock() = Some(res);
    });
    cx.spawn(async move |cx| {
        let mut last_pct = -1.0f32;
        let res = loop {
            cx.background_executor().timer(std::time::Duration::from_millis(250)).await;
            if let Some(r) = result.lock().take() {
                break r;
            }
            let p = *progress.lock();
            if (p - last_pct).abs() >= 0.005 || (p >= 1.0 && last_pct < 1.0) {
                last_pct = p;
                let rel2 = rel.clone();
                cx.update(|cx| set_status(Status::Downloading(rel2, p), cx));
            }
        };
        cx.update(|cx| match res {
            Ok(path) => run_installer(&path, rel, cx),
            Err(e) => {
                *INSTALLER_IN_USE.lock() = false;
                set_status(Status::Available(rel), cx);
                toast(cx, tf!("Update failed: {0}", e));
            }
        });
    })
    .detach();
}

fn installer_command(path: &std::path::Path, executable: Option<&std::path::Path>) -> std::process::Command {
    let mut command = std::process::Command::new(path);
    command.args(["/SP-", "/SILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/CLOSEAPPLICATIONS", "/RESTARTAPPLICATIONS"]);
    if let Some(dir) = executable.and_then(portable_dir) {
        let mut destination = std::ffi::OsString::from("/DIR=");
        destination.push(dir);
        command.arg("/PORTABLEUPDATE=1").arg(destination);
    }
    command
}

fn portable_dir(executable: &std::path::Path) -> Option<&std::path::Path> {
    let dir = executable.parent()?;
    let name = executable.file_name()?.to_str()?;
    let portable = dir.join("streamtube.portable").is_file() || dir.join("README.md").is_file();
    (name.eq_ignore_ascii_case("streamtube.exe") && portable && dir.join("libmpv-2.dll").is_file()).then_some(dir)
}

fn run_installer(path: &std::path::Path, rel: Release, cx: &mut App) {
    let executable = std::env::current_exe().ok();
    let mut command = installer_command(path, executable.as_deref());
    match command.spawn() {
        Ok(_) => {
            store::kv_set("update_skip", "");
            crate::flush_watch_history(cx);
            cx.quit();
        }
        Err(e) => {
            *INSTALLER_IN_USE.lock() = false;
            set_status(Status::Available(rel), cx);
            toast(cx, tf!("Could not start the installer: {0}", e));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{installer_command, is_newer, pick_asset, remove_dirs, size_of_files};

    #[test]
    fn leftover_installers_are_counted_and_deleted() {
        let base = crate::store::data_dir().join("leftover-installers");
        let dirs = [base.join("update"), base.join("older"), base.join("missing")];
        std::fs::create_dir_all(&dirs[0]).unwrap();
        std::fs::create_dir_all(&dirs[1]).unwrap();
        std::fs::write(dirs[0].join("StreamTube-1.0.0-setup.exe"), [0; 30]).unwrap();
        std::fs::write(dirs[1].join("StreamTube-0.1.0-setup.exe"), [0; 12]).unwrap();
        std::fs::write(base.join("keep.txt"), "x").unwrap();
        assert_eq!(size_of_files(&dirs), 42);
        assert!(remove_dirs(&dirs));
        assert_eq!(size_of_files(&dirs), 0);
        assert!(!dirs[0].exists() && !dirs[1].exists() && base.join("keep.txt").exists());
    }

    #[test]
    fn portable_update_targets_the_running_copy() {
        let dir = crate::store::data_dir().join("Папка Stream Tube");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let executable = dir.join("streamtube.exe");
        let setup = std::path::Path::new("update-setup.exe");
        std::fs::write(dir.join("libmpv-2.dll"), []).unwrap();
        assert!(!installer_command(setup, Some(&executable)).get_args().any(|arg| arg == "/PORTABLEUPDATE=1"));

        // ZIPs released before the marker shipped include the README.
        std::fs::write(dir.join("README.md"), []).unwrap();
        let command = installer_command(setup, Some(&executable));
        let mut destination = std::ffi::OsString::from("/DIR=");
        destination.push(&dir);
        assert!(command.get_args().any(|arg| arg == "/PORTABLEUPDATE=1"));
        assert!(command.get_args().any(|arg| arg == destination));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn prefers_newest_release_with_matching_platform_asset() {
        let (tag_prefix, ext) = if cfg!(all(windows, target_arch = "aarch64")) {
            ("win-v", "windows-arm64-setup.exe")
        } else if cfg!(windows) {
            ("win-v", "windows-x64-setup.exe")
        } else if cfg!(all(target_os = "macos", target_arch = "aarch64")) {
            ("macos-v", "macos-arm64.dmg")
        } else if cfg!(target_os = "macos") {
            ("macos-v", "macos-x64.dmg")
        } else {
            ("v", "linux-x86_64.tar.gz")
        };
        let release_tag = format!("{tag_prefix}1.0.7");
        let good = format!("StreamTube-1.0.7-{ext}");
        let android_only = serde_json::json!({
            "tag_name": "android-v2.0.0",
            "name": "Android 2.0.0",
            "draft": false,
            "prerelease": false,
            "html_url": "https://example.invalid/android",
            "body": "",
            "assets": [{ "name": "StreamTube-Android-2.0.0.apk", "browser_download_url": format!("https://github.com/{}/releases/download/android-v2.0.0/StreamTube-Android-2.0.0.apk", super::REPO), "size": 10 }]
        });
        // An Android-only release must never trigger a desktop update.
        assert!(super::select_release(std::slice::from_ref(&android_only), "1.0.6").is_none());

        let releases = vec![
            android_only,
            serde_json::json!({
                "tag_name": release_tag,
                "name": "Stream Tube 1.0.7",
                "draft": false,
                "prerelease": false,
                "html_url": "https://example.invalid/desktop",
                "body": "",
                "assets": [{ "name": good, "browser_download_url": format!("https://github.com/{}/releases/download/{release_tag}/{good}", super::REPO), "size": 10 }]
            }),
        ];
        let picked = super::select_release(&releases, "1.0.6").expect("desktop release");
        assert_eq!(picked.tag, release_tag);
        assert!(picked.asset.is_some());
        assert!(super::select_release(&releases, "1.0.7").is_none());
    }

    #[test]
    fn matches_windows_and_macos_architecture_assets() {
        assert!(super::want_asset_for("StreamTube-1.0.7-windows-x64-setup.exe", "windows", false));
        assert!(super::want_asset_for("StreamTube-1.0.6-setup.exe", "windows", false));
        assert!(!super::want_asset_for("StreamTube-1.0.7-windows-arm64-setup.exe", "windows", false));
        assert!(super::want_asset_for("StreamTube-1.0.7-windows-arm64-setup.exe", "windows", true));
        assert!(!super::want_asset_for("StreamTube-1.0.7-windows-x64-setup.exe", "windows", true));
        assert!(!super::want_asset_for("StreamTube-1.0.6-setup.exe", "windows", true));
        assert!(!super::want_asset_for("StreamTube-1.0.7-windows-arm64.zip", "windows", true));

        assert!(super::want_asset_for("StreamTube-1.0.7-macos-arm64.dmg", "macos", true));
        assert!(!super::want_asset_for("StreamTube-1.0.7-macos-x64.dmg", "macos", true));
        assert!(super::want_asset_for("StreamTube-1.0.7-macos-x64.dmg", "macos", false));
        assert!(!super::want_asset_for("StreamTube-1.0.7-macos-arm64.dmg", "macos", false));
        assert!(!super::want_asset_for("StreamTube-1.0.7-windows-x64-setup.exe", "macos", false));
    }
    #[test]
    fn versions() {
        assert!(is_newer("v0.1.0", "0.1.0-alpha"));
        assert!(is_newer("v0.1.0-beta", "0.1.0-alpha"));
        assert!(is_newer("v0.1.0-alpha.2", "0.1.0-alpha"));
        assert!(is_newer("v0.2.0-alpha", "0.1.0"));
        assert!(!is_newer("v0.1.0-alpha", "0.1.0-alpha"));
        assert!(!is_newer("v0.1.0-alpha", "0.1.0"));
        assert!(is_newer("win-v1.0.7", "1.0.6"));
        assert!(!is_newer("win-v1.0.6", "1.0.6"));
        assert!(is_newer("win-v1.2", "1.1"));
        assert!(is_newer("macos-v1.0.7", "1.0.6"));
        assert!(!is_newer("macos-v1.0.6", "1.0.6"));
    }

    #[test]
    fn assets_come_from_this_repo_with_a_checksum() {
        let ext = if cfg!(all(windows, target_arch = "aarch64")) {
            "windows-arm64-setup.exe"
        } else if cfg!(windows) {
            "windows-x64-setup.exe"
        } else if cfg!(all(target_os = "macos", target_arch = "aarch64")) {
            "macos-arm64.dmg"
        } else if cfg!(target_os = "macos") {
            "macos-x64.dmg"
        } else {
            "linux-x86_64.tar.gz"
        };
        let asset = |name: &str, url: &str| {
            serde_json::json!({ "name": name, "browser_download_url": url, "size": 5, "digest": format!("sha256:{}", "AB".repeat(32)) })
        };
        let good = format!("StreamTube-1.0.0-{ext}");
        let ok = pick_asset(&[asset(&good, &format!("https://github.com/{}/releases/download/win-v1.0.0/{good}", super::REPO))]).unwrap();
        assert_eq!(ok.sha256.as_deref(), Some("ab".repeat(32).as_str()));
        // other repositories or path traversal names are rejected
        assert!(pick_asset(&[asset(&good, &format!("https://github.com/someone/else/releases/download/v1.0.0/{good}"))]).is_none());
        assert!(pick_asset(&[asset(&format!("..\\{good}"), &format!("https://github.com/{}/releases/download/v1.0.0/x", super::REPO))]).is_none());
        assert!(pick_asset(&[asset(&good, &format!("https://github.com/Avaneesh-Inamdar/Stream-Tube-Desktop/releases/download/v1.0.0/{good}"))]).is_none());
        assert!(pick_asset(&[asset(&good, &format!("https://github.com/StreamTubeProject/Stream-Tube-Desktop/releases/download/v1.0.0/{good}"))]).is_none());
        assert!(pick_asset(&[asset(&good, &format!("https://github.com/{}-fork/releases/download/v1.0.0/{good}", super::REPO))]).is_none());
    }

    #[test]
    fn parses_github_web_fallback_atom_assets_and_sums() {
        let atom = r#"<feed><entry><link href="https://github.com/sjnhnp/Stream-Tube-Desktop/releases/tag/v1.0.11"/></entry><entry><link href="https://github.com/sjnhnp/Stream-Tube-Desktop/releases/tag/win-v1.0.10"/></entry></feed>"#;
        assert_eq!(super::parse_atom_tags(atom), vec!["v1.0.11".to_string(), "win-v1.0.10".to_string()]);

        let html = r#"<a href="/sjnhnp/Stream-Tube-Desktop/releases/download/v1.0.11/SHA256SUMS.txt">s</a><a href="/sjnhnp/Stream-Tube-Desktop/releases/download/v1.0.11/StreamTube-1.0.11-windows-x64-setup.exe">w</a><a href="/other/repo/releases/download/v1.0.11/bad.exe">b</a>"#;
        assert_eq!(
            super::parse_expanded_assets(html, "sjnhnp/Stream-Tube-Desktop", "v1.0.11"),
            vec!["SHA256SUMS.txt".to_string(), "StreamTube-1.0.11-windows-x64-setup.exe".to_string()]
        );

        let hash = "a".repeat(64);
        let sums = format!("{hash}  StreamTube-1.0.11-windows-x64-setup.exe\n");
        assert_eq!(super::parse_sha256_from_sums(&sums, "StreamTube-1.0.11-windows-x64-setup.exe").as_deref(), Some(hash.as_str()));
        assert!(super::parse_sha256_from_sums(&sums, "missing.exe").is_none());
    }
}
