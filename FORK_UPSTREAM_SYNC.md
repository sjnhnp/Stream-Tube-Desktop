# 上游同步与自定义保留指引（AI 协作手册）

> 本文档供 AI 编程助手（Antigravity / Claude Code / Codex / Cursor 等）在同步合并上游仓库时直接遵循，目标是：**完整吸收上游新功能与 YouTube 接口修复，同时 100% 保留本 Fork 的 2GB 32 位竖屏车机优化、Windows 桌面端稳定性/安全/性能加固与免 Artifact 直发 Release 流程。**

---

## 1. 仓库与目标设备画像

- **本 Fork 仓库（`origin`）**：`https://github.com/sjnhnp/Stream-Tube-Desktop.git`
- **上游仓库（`upstream`）**：`https://github.com/Avaneesh-Inamdar/Stream-Tube-Desktop.git`
- **定制覆盖范围**：
  - **桌面端**（`src/`、`build.rs`、`vendor/`、`installer/`）：本 Fork 保留了一组 **Windows 桌面端 Bug 修复、安全加固、性能优化、应用内更新指向本 Fork 及后台播放三档暂停设置**（详见第 3.1 与 3.4 节）。合并上游时：
    - `Cargo.toml` / `Cargo.lock` / `README.md` 等非定制文件冲突直接 `--theirs`；
    - `src/updater.rs`、`build.rs`、`installer/streamtube.iss` 及第 3.4 节涉及的桌面端文件冲突需**逐项核对**：保留更新源指向本 Fork、动态 `APP_VERSION` 注入，以及上游尚未修复的安全/性能/Bug 修复。
  - **统一 CI / Release**（`.github/workflows/build-release.yml`）：本 Fork 已将 Windows 与 Android 合并为单一手动工作流（零 Artifact、双端独立版本号自动递增、直发 Release），并移除了上游的 `android.yml`、`android-release.yml`、`windows.yml`、`linux.yml`、`release.yml`；合并上游时保持这 5 个旧文件删除状态，仅将上游升级的依赖版本（`MPV_URL`/`MPV_SHA256`/`VULKAN_LOADER_TAG`、Android SDK/JDK、离线单测类）增量同步进 `build-release.yml`。
  - **Android 端**（`Android/StreamTube-Android/`）：本 Fork 的车机专项优化集中在此，必须严格按本文档第 3.1–3.3 节规则合并。
- **核心目标设备画像**：
  - **哪吒 V 2021 标准续航娱乐版**：**2GB RAM / 32 位 ARM（`armeabi-v7a`）/ 固定竖屏中控 / Android 9（API 28）**。
  - 所有改动需同时保持对普通 4GB+ Android 手机/平板无副作用（通过 `DeviceProfile` 动态分流）。

---

## 2. AI 同步上游标准步骤

请严格按以下顺序执行，不要跳过检查点：

### Step 1：拉取上游并分析差异
```bash
git status -sb
git remote get-url upstream || git remote add upstream https://github.com/Avaneesh-Inamdar/Stream-Tube-Desktop.git
git fetch upstream --tags
git log HEAD..upstream/main --oneline
git diff --stat HEAD..upstream/main -- Android/ .github/workflows/ src/ build.rs vendor/ installer/
```

### Step 2：检查上游是否有“破坏车机兼容性”的变更（高危拦截）
在合并前，检查上游 diff 中是否出现以下任意一项；**若命中任意一项，先向用户明确预警，不要盲目覆盖**：
1. `Android/StreamTube-Android/app/build.gradle.kts` 中 `minSdk` 被提高到 **> 28**（会直接导致 Android 9 车机无法安装）；
2. `build.gradle.kts` 中启用了仅限 `arm64-v8a` 的 `abiFilters` 或 `splits`，或引入了仅含 64 位 `.so` 的原生库（会破坏 32 位车机安装）；
3. 上游升级了 `gradle/libs.versions.toml` 中的 `agp` / `kotlin` / `compose` / `newpipe-extractor`，检查 `gradle-wrapper.properties` 是否与上游新的 AGP 版本匹配（**严禁本地 IDE 把 Gradle 错升到与 AGP 不兼容的 9.6+**）。

### Step 3：执行非快进合并（推荐 Merge，保留历史便于自动生成更新日志）
```bash
git merge --no-commit --no-ff upstream/main
```
- 若 `Cargo.toml`、`Cargo.lock`、`README.md`、`Android/RELEASE_NOTES.md` 等非定制文件发生冲突：直接 `git checkout --theirs <file>` 采用上游版本。
- 若 `.github/workflows/` 发生修改/删除冲突：保持上游旧的 5 个分散 workflow 文件删除（`git rm`），仅将上游升级的 `MPV_URL`/`MPV_SHA256`/`VULKAN_LOADER_TAG`、Android SDK/JDK 或新离线单测同步进 `.github/workflows/build-release.yml`。
- 若第 3.1 / 3.4 节列出的桌面端文件（`src/`、`build.rs`、`vendor/`、`installer/`）发生冲突：逐项核对，保留 Fork 更新源配置及上游尚未修复的 Bug 修复、安全加固与性能/体验优化。
- 若 Android 代码发生冲突：严格按照 **第 3.1–3.3 节的三档冲突决策矩阵** 逐项处理。

### Step 4：按第 4 节执行“合并后 13 条红线自检”
逐条确认所有红线未被上游代码意外覆盖或破坏。

### Step 5：本地编译与单元测试验证
在 `Android/StreamTube-Android` 目录下执行验证（Windows 下需确认 `JAVA_HOME` 指向兼容当前 Gradle 的 JDK 17 或 JDK 21，且设置了 `ANDROID_HOME`）：
```powershell
# 示例（Windows PowerShell）
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"   # 若本机装了 JDK 21 则优先用 JDK 21（可跑 Robolectric）
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Set-Location Android\StreamTube-Android
.\gradlew.bat compileReleaseKotlin compileDebugKotlin testDebugUnitTest --tests "com.streamtube.app.AppUpdaterTest" --tests "com.streamtube.app.NewFeaturesTest" --tests "com.streamtube.app.LiveChatTest" --tests "com.streamtube.app.EndScreenTest" --tests "com.streamtube.app.LocaleParseTest" --tests "com.streamtube.app.RotationExitTest" --tests "com.streamtube.app.PlaybackLifecycleTest" --tests "com.streamtube.app.WatchReporterTest" --no-daemon --console=plain
```
> 若本机有 JDK 21，额外加跑 `LibraryDbTest`、`LogicTest`、`AccountSyncTest`。

### Step 6：更新本文档并用中文提交
- 若本次合并发现**上游已正式修复**了第 3.3 节中的某项 Bug 且我们改用了上游实现，或我们新增了新的定制点，请同步更新本文档第 3 节，保持文档与代码 100% 一致；
- 使用**中文 commit message**（`chore(sync): 同步上游最新提交并保留车机优化与发布配置`），在 body 中简要列出：
  1. 本次吸收的上游关键更新（如 `NewPipeExtractor` 升级、新功能、上游 Bug 修复）；
  2. 保留的 Fork 定制及冲突处理说明；
- 仅在用户要求推送时执行 `git push origin main`。

---

## 3. Fork 自定义修改清单与冲突决策矩阵

### Tier 1：Fork 专属资产（绝对保留，禁止被上游整文件覆盖）

| 文件 | 必须保留的定制内容 | 合并上游时的策略 |
| :--- | :--- | :--- |
| `.github/workflows/build-release.yml`（统一替代上游 5 个 workflow）、`.github/scripts/release_helper.py`（新增）与 `packaging/macos/package_dmg.sh`（新增） | 1. 仅 `workflow_dispatch`（无 `push`/`pull_request` 自动触发），`target` 默认 `all`（Windows x64/arm64 + macOS arm64/x64 + Android APK 五端并行），亦支持按单平台/单架构选择；全部产物合入**同一个统一 `vX.Y.Z` Latest Release**（支持勾选 `append_to_latest` 向当前 Latest 追加/补发单平台，不再拆分成三个独立 Release）<br>2. **零 Artifact 占用**（禁止引入 `actions/upload-artifact`），统一采用 `prepare`（解析版本、生成默认 `<details>` 折叠更新日志并创建/更新草稿 Release）→ 三端并行构建并直传资产 → `publish`（清理旧版 APK、合并三端 `SHA256SUMS.txt`、按实际资产刷新 `## Download` 并原子发布为单一 `Latest`），支持 `publish_release` 开关<br>3. 版本号策略：桌面端与 Release 共用统一 `version`（Tag `vX.Y.Z`，留空按现有桌面/统一 Release 末位自动 `+1`），Android 保持 `android_version` 递增（兼顾老版本 `1.10` 无缝更新，APK 文件名自带版本号供 `AppUpdater` 解析）与 `APP_VERSION_CODE = 100 + run_number`<br>4. Windows 按架构校验并捆绑 `mpv-dev-x86_64` / `mpv-dev-aarch64` 与对应 `cmake -A x64/ARM64` Vulkan loader；macOS 在 `macos-15`（arm64）与 `macos-15-intel`（x64）通过 `packaging/macos/package_dmg.sh` 生成自包含 `Stream Tube.app` 与 `.dmg`；Android 保持 `keytool` 临时签名兜底与 13 套纯离线单测（含 `WatchReporterTest`、`VideoMetadataLocaleTest`、`DeArrowTest`，移除 `ScreensTest`）<br>5. `fetch-depth: 0` + 基于 `--first-parent` 生成精简中文更新日志并默认用 `<details><summary>` 折叠（桌面/Android 更新弹窗自动去除 `<details>`/`<summary>` 与 `## Download`） | **以本 Fork 为准**。合并上游时保持上游旧的 `android.yml`/`android-release.yml`/`windows.yml`/`linux.yml`/`release.yml` 删除，保留 `.github/scripts/release_helper.py` 与 `packaging/macos/package_dmg.sh`，仅增量同步上游升级的 `libmpv`（同步更新 x86_64 与 aarch64 双架构 SHA-256）、`VULKAN_LOADER_TAG`、`java-version`、Android SDK/build-tools 或纯离线单测类。 |
| `src/updater.rs`、`src/downloads.rs`、`build.rs`、`src/ui/app.rs`、`src/ui/app_icon.rs`、`src/ui/pages/settings.rs`、`installer/streamtube.iss` | 1. `updater.rs`：`REPO = "sjnhnp/Stream-Tube-Desktop"`、`RELEASE_REPOS = [REPO]`、`RELEASES_PAGE` 指向本 Fork；`current_version()` 支持编译期 `option_env!("APP_VERSION")`（配套 `build.rs` 的 `rerun-if-env-changed=APP_VERSION`）<br>2. `updater.rs` 仅选择含当前平台且**匹配 CPU 架构**（Windows `x64`/`arm64` 与 macOS `arm64`/`x64` `.dmg`）资产的非草稿 Release，`parse_version` 兼容 `win-v*`/`windows-v*`/`macos-v*`/`mac-v*` 前缀，`check()` 拉取 `per_page=30`，节流下载进度刷新；遇到 `api.github.com` HTTP 403/429 限流时自动回退至 `github.com` 网页端 `releases.atom` + `expanded_assets/<tag>` + `SHA256SUMS.txt`（保持完整 SHA-256 校验）<br>3. `downloads.rs` 与 `api/streams.rs` 在 Windows ARM64 下自动拉取 `ffmpeg-master-latest-winarm64-gpl-shared.zip` 与 `yt-dlp_arm64.exe`，在 macOS 下自动拉取 `yt-dlp_macos` 与 `eugeneware/ffmpeg-static` 的 `ffmpeg-darwin-{arm64,x64}.gz` 并扫描 Homebrew `/opt/homebrew/bin` & `/usr/local/bin`<br>4. `streamtube.iss` 支持 `/DAppArch=x64|arm64` 分别设置 `ArchitecturesAllowed=x64compatible|arm64` 并输出 `StreamTube-{ver}-windows-{arch}-setup.exe`，更新 URL 指向本 Fork；`settings.rs`/`app_icon.rs` 改用 `crate::updater::current_version()`；`app.rs` 更新弹窗剥离 `"for Windows"` / `"for macOS"` 前缀及 `# ` / `## Download` / `<details>` / `<summary>` 标签，在 macOS 顶栏为原生红绿灯预留左侧间距且隐藏 Windows 窗口控制按钮，并为侧边栏补充可拖拽垂直滚动条（`sidebar_scroll` + 复用 `always_scrollbars`）及订阅展开后的顶部收起按钮与“显示更少”置顶行（收起时自动滚回顶部） | **双向融合**：吸收上游更新器逻辑与安装脚本改进，但**绝不能**把 `REPO`/`RELEASE_REPOS`/`RELEASES_PAGE` 改回上游，也不能丢掉 `APP_VERSION` 注入、平台/架构资产过滤、403/429 网页端回退、macOS 原生顶栏与下载工具适配及 `/DAppArch` 支持。 |
| `Android/.../data/update/AppUpdater.kt` & `AppUpdaterTest.kt` | 1. `REPO = "sjnhnp/Stream-Tube-Desktop"`，`ALLOWED_REPOS = listOf(REPO)`，拉取 `per_page=30`<br>2. `extractApkVersion` 正则支持两段式与三段式：`\d+\.\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?`<br>3. tag 兜底剥离 `android-` 前缀；`formatNotesForDialog` 剥离 `## Download` 与 `<details>`/`<summary>` 标签<br>4. 当 `api.github.com` 遇到共享代理 IP 限流（HTTP 403/429）时，自动回退至 `github.com` 网页端 `releases.atom` + `expanded_assets/<tag>` + `SHA256SUMS.txt`（保持完整 SHA-256 校验） | **双向融合**：吸收上游更新器逻辑改进，但**绝不能**把 `REPO`/`ALLOWED_REPOS` 改回上游仓库，也不能丢掉两段式版本正则与 403/429 网页端回退。 |
| `Android/.../app/build.gradle.kts` | 1. `versionCode` / `versionName` 支持 `APP_VERSION_CODE` / `APP_VERSION_NAME` 环境变量覆盖<br>2. `minSdk <= 28`、`splits { abi { isEnable = false } }`（32 位通用包）<br>3. `testOptions.unitTests` 保持 `maxHeapSize = "2g"`、开启 `testLogging`、**不全局设置** `robolectric.graphicsMode=NATIVE` | **双向融合**：上游新增依赖/升级 `compileSdk` 或默认 `versionName` 时完整吸收，同时保留上述 3 项配置。 |

---

### Tier 2：2GB / 32 位 / 固定竖屏车机核心优化（必须保留并与上游新功能融合）

| 文件 | 必须保留的定制内容 | 合并注意点 |
| :--- | :--- | :--- |
| `util/DeviceProfile.kt`（新增） | 提供 `isLowRam`（`isLowRamDevice` 或物理内存 `1..3GiB`）、`isCarDevice`、`hasAccelerometer`、`prefersFixedOrientation` | Fork 独占文件，不会冲突。注意 `totalMem` 必须用 `in 1L..LOW_RAM_BYTES` 避免 Robolectric 返回 `0` 时误判。 |
| `StreamTubeApp.kt` | 1. 启动读取 `lowRam`，传入 `Http.init(cacheDir, lowRam)`<br>2. 低内存 Coil：内存缓存 `0.10`、磁盘缓存 `50MB`、`allowRgb565(lowRam)`、`if (lowRam) crossfade(false) else crossfade(180)`、跳过 GIF 动图解码器<br>3. 重写 `onTrimMemory` / `onLowMemory` 清空 Coil 缓存并调用 `container.clearMemoryCaches()` | **严禁**把 `crossfade(false)` 改成 `crossfade(0)`（Coil 会抛 `IllegalArgumentException`）。 |
| `ui/screens/watch/Seekbar.kt` | 1. `sheetCache` 采用 `android.util.LruCache<String, ImageBitmap>(MAX_STORYBOARD_SHEETS)` 限制最多 `6` 张，并禁用 Coil 二级内存缓存，防 OOM<br>2. 雪碧图启用 `allowRgb565(true)`<br>3. 导出 `clearStoryboardCache()`（调用 `evictAll()`）供 `onTrimMemory` 清理<br>4. 进度条高度常量 `SeekbarHeight = 36.dp`（同时供 `PlayerControls` 底部内边距对齐与车机大触控热区使用） | 若上游重构了 `Seekbar` 视觉，保留有界缓存、`RGB_565`、`clearStoryboardCache()` 和 `SeekbarHeight >= 36.dp` 触控热区。 |
| `player/PlayerManager.kt` | 1. 低内存 `DefaultLoadControl`：`8s–20s`、`12 MiB` 上限、`setPrioritizeTimeOverSizeThresholds(false)`；起播缓冲门槛统一优化为 `500ms`（首次）/ `1500ms`（重缓冲后）以减少开播转圈<br>2. 提供 `releaseDecoders()` 释放硬解器但保留队列/进度<br>3. 播放期间定时 `savePosition()` 间隔 `15_000ms`<br>4. 切新视频重置单曲循环 `loop = if (it.current?.id == video.id) it.loop else s.loop`<br>5. `selectAudio()` 传入组内全部受支持 track indices（不锁死 index `0`）<br>6. 后台暂停视频解码支持 `bgVideoSuspendSec` 三档（`60` = 1 分钟后、`-1` = 从不、`0` = 立即），仅在真正禁用过时才于回前台/PiP/`stop()` 恢复<br>7. 提供 `onPipExiting()` / `onPipExpanded()` / `onPipDismissed()` / `wasPipRecentlyDismissed()` / `onForeground()` 区分画中画关闭与多任务划掉（兼容 `onTaskRemoved` 早于 `onStop` 到达的竞态），并确保快速重回前台时立即恢复视频解码<br>8. `load()` 将本地 `resumePosition()` 查询与 `SponsorBlock` 拉取并行化且不阻塞 `prepare()`；非低内存设备在 `STATE_READY` 后延迟 3 秒后台预解析 `upNext` 流地址（`lowRam` 自动跳过）<br>9. `mergeDetails()` 与 `mergeItem()` 兜底：若详情缺省有效 `title`（如退化为 `videoId`）、`channelName`、`channelUrl`、`channelAvatar` 或 `thumbnail`，始终保留原视频卡片已有字段 | 吸收上游播放器新功能（如流解析/倍速/手势/字幕增强），保留上述 9 项行为。 |
| `ui/screens/shorts/ShortsScreen.kt` | 1. `ShortsPlayer` 使用 `DefaultRenderersFactory().setEnableDecoderFallback(true)` + `AudioAttributes(handleAudioFocus=true)` + `setHandleAudioBecomingNoisy(true)`<br>2. 低内存 `DefaultLoadControl`：`4s–10s`、`6 MiB` 上限<br>3. 监听 `LocalLifecycleOwner` 在 `ON_STOP` 暂停 Shorts<br>4. 进入 Shorts 时先判断 `c.isPlayerInitialized()`；低内存调用 `c.player.releaseDecoders()` 防双硬解黑屏<br>5. `beyondViewportPageCount = if (lowRam) 0 else 1` | 若上游重构了 Shorts 播放器，务必检查新实现是否仍满足：音频焦点、后台暂停、低内存不双开硬解。 |
| `data/prefs/Settings.kt` & `ui/screens/settings/SettingsScreen.kt` | 1. 新增 `fullscreenRotate`（UI：`Rotate on fullscreen`）、`videoLayout`（UI：`Video layout`，支持 `Grid` / `List`，联动 `SettingIcons.kt` 与首页/订阅页顶部 `VideoLayoutToggleButton` 及频道/搜索/相关视频列表视图）、`bgVideoSuspendSec`（UI：`Pause video in background`，支持 `After 1 minute` / `Never` / `Immediately`）与 `pipDismissAction`（UI：`When closing picture-in-picture`，支持 `Pause playback` 默认 / `Continue in background`）设置项<br>2. `Preferences.toSettings(lowRam, fixedOrientation)`：低内存默认 `qualityWifi=720`、`preferredCodec="h264"`、`seekbarThumbnails=false`、`showEndScreens=false`；固定屏默认 `rotateToFullscreen=false`、`fullscreenRotate=false`<br>3. `restore()` 校验 `sbServer`/`daServer`/`daThumbServer` 必须以 `https://` 开头 | **高频冲突点**：上游经常新增设置项。合并时保留上游所有新字段，同时维护 `toSettings(lowRam, fixedOrientation)` 签名和上述默认策略。 |
| `StreamTubeActivity.kt`（原 `MainActivity.kt`）& `ui/StreamTubeRoot.kt` | 1. `StreamTubeActivity` 追踪 `everPortrait`（`onCreate` + `onConfigurationChanged`）<br>2. `setFullscreen` 使用 `allowRotate = container.settings.current.fullscreenRotate && everPortrait`，禁止在固定竖屏/车机上强行旋转 90° 或锁死竖屏，**且上游 `#488` 的 `exitListener` 仅在 `allowRotate` 为 `true` 时启用**（防止固定竖屏车机刚进全屏就被自动踢出）<br>3. `playerListener` 在 `onDestroy()` 中调用 `removeListener` 防止泄漏<br>4. `StreamTubeRoot` 仅在屏幕方向**实际发生变化**（`prevOrientation != orientation`）且 `!hooks.isInPictureInPicture` 时触发 `rotateToFullscreen`（防进入 16:9 PiP 时误开全屏），同时保留上游 `exitFullscreen` 回调；`AppUpdateDialog` 调用 `AppUpdater.formatNotesForDialog(release.notes)` 剥离折叠标签与 `## Download`<br>5. `StreamTubeActivity` 将 `MediaController` 委托给应用级 `AppContainer.ensureMediaSession()`（`onDestroy()` 不再解绑 `PlaybackService`），在 `onPictureInPictureModeChanged(false)` / `onResume()` / `onStop()` / `onDestroy()` 中完整联动 `onPipExiting()` / `onPipExpanded()` / `onPipDismissed()`（并保留上游 `updateAppIcon()`），`onStart()` 调用 `onForeground()`，并将 `openPlayer`/`openDownloads` 改为 `Channel(Channel.BUFFERED)` 防重建丢失通知栏点击意图 | 上游改动全屏、画中画、更新弹窗或横竖屏切换时，必须复核竖屏车机全屏行为与下方“画中画（PiP）跨版本专项合并注意点”。 |
| `data/db/Database.kt`、`data/LibraryRepository.kt`、`data/HomeFeedCache.kt`（新增）、`data/PersonalFeed.kt`、`ui/Paging.kt`、`HomeScreen.kt`、`SubscriptionsScreen.kt`、`ChannelScreen.kt` | 1. `HistoryDao.watchedIds()` 仅查 `videoId` 列<br>2. `LibraryRepository.watchedIdsForFilter` 仅在 `hideWatched == true` 时订阅历史，且 `progress` / `watchedIds` 均加 `.distinctUntilChanged()`<br>3. 三个页面 ViewModel 统一用 `watchedIdsForFilter` 替代全表 `history`<br>4. `HomeScreen` 仅订阅 `player.state.map { it.current?.id }.distinctUntilChanged()`<br>5. 首页秒开磁盘缓存：`HomeFeedCache`（最多 40 条、3 天过期、按推荐源/登录态/地区/语言隔离，清观看历史时同步清除）+ `Pager.seed()` 冷启动立即渲染上次首页卡片、后台静默刷新（滚动超过 2 项不强拉回顶部）<br>6. 首页首屏提速：`PersonalFeed` 首屏收敛为 3 个观看种子并将搜索种子延后至第 2 页、所有上游请求加软超时（`4.5s` / 账号 `5.5s`）防单条慢请求拖死整页；`HomeScreen` 的 `PersonalFeed` 搜索优先走轻量 `YouTubeWeb.search`、`popularMix()` 单个 kiosk 加 `4.5s` 软超时 | 上游若新增了带 `ContentFilter` 的列表页，也应让其使用 `watchedIdsForFilter`；同步 `PersonalFeed`/`HomeScreen`/`Paging` 时保留首页缓存与首屏软超时优化。 |
| `data/net/Http.kt` & `AppContainer.kt` | 1. `Http.init(cacheDir, lowRam)`（低内存 10MB 缓存）；`clientLazy`/`mediaClientLazy` + `evictConnections()` 仅清理已初始化实例，且必须在后台线程（`dispatcher.executorService` / `Dispatchers.IO`）执行 `connectionPool.evictAll()` 防止切换 IPv4/代理时在主线程关闭 TLS Socket 触发 `NetworkOnMainThreadException` 闪退<br>2. `AppContainer`：`playerLazy` + `isPlayerInitialized()`（仅初始化后才响应轨道设置变更）；应用级懒加载 `ensureMediaSession()`/`releaseMediaSession()` 持有 `MediaController`（断开自动清理重连）；网络设置首次同步不触发 `evictConnections()`；`sbUserId` 守卫+原子 `edit`；提供 `clearMemoryCaches()`（同步调用 `WebViewJsChallengeSolver.releaseWebView()` 释放离屏 WebView）<br>3. `AppContainer.init` 仅调用 `WebViewJsChallengeSolver.init(context)`（不提前创建 `WebView`）；已登录且非低内存设备在 IO 线程静默预热 `tv-player-ias.js` + `sts`；网络设置变更与退出登录时调用 `youtube.resetBotCheckFastPath()` | 保持冷启动真正懒加载，不要在 `AppContainer.init` 中提前实例化 `ExoPlayer`、`MediaController`、`WebView` 或 `OkHttpClient`，也禁止在主线程同步调用 `evictAll()`。 |
| `data/services/Services.kt`、`data/innertube/EndScreen.kt`、`data/innertube/AuthenticatedStreamExtractor.kt`（新增）、`data/innertube/WebViewJsChallengeSolver.kt`（新增）、`assets/ejs/yt.solver.{lib,core}.min.js`（新增）、`app/proguard-rules.pro`、`data/YouTubeRepository.kt`、`data/CallToAction.kt`、`ui/screens/watch/WatchViewModel.kt` | 1. `SponsorBlock` / `ReturnYouTubeDislike` / `DeArrow`（400 条）、`EndScreen`（50 条）、`channelAvatarCache`（500 条）均为有界同步 LRU 且支持 `clearCache()`<br>2. `YouTubeRepository` 注入可选 `AccountRepository`（由 `AppContainer` 传入），保留 `avatarScope` + `try..finally` + `avatarMisses` 清理与 `video(id)` 并发去重（`videoLoads`），并维护 **15 分钟自愈机器人验证快通道**（`botCheckFastPathUntilMs` / `resetBotCheckFastPath()`：仅实测命中 bot 验证且认证回退探测通过后启用；失败、登出、切换网络设置或 `clearCaches()` 立即清空），且透传 `LiveManifestMissingException` 避免误报未登录；`AuthenticatedStreamExtractor` 仅在 `webAuth == null` 时优先抛出 `LiveManifestMissingException`（否则优先暴露 `WEB` 候选的真实报错）<br>3. 当 `NewPipeExtractor`（`visionOS`）播放失败（机器人验证、YouTube Kids、年龄限制等，排除未开播直播/地区封锁等不可恢复错误）时，`YouTubeRepository` 通过 `AuthenticatedStreamExtractor` 回退：`preferAuthenticated` 且已 TV 登录时，**并发竞速 `ANDROID_VR` 与已登录 `TVHTML5`**（通过 `WebViewJsChallengeSolver` 在断网沙盒 WebView V8 中运行 `assets/ejs/yt.solver.{lib,core}.min.js` 批量解开 `tv-player-ias.js` 的 `sig`/`n` 挑战，**同时解开 `hlsManifestUrl`/`dashManifestUrl` 的 `/n/` 与加密 `/s/` 挑战，绝不触碰已签名的 `/sig/` 或 `/signature/`**，再经细粒度轮询 `0/350/450/550/650/750/850 ms` 确认 HTTP 200/206，且清单 URL 探测不带 `Range: bytes=0-0`）；其余情况按 `ANDROID_VR` → `VISIONOS` → `IOS` → `ANDROID` → `TV`/`WEB` 依次回退（`VISIONOS`/`ANDROID_VR`/`ANDROID` 均附加 6 小时缓存的 `visitorData`）<br>4. `/next` 元数据请求**必须始终走 `InnerTube.Client.WEB`**（绝不能用 `TV /next`，避免缺失 `videoPrimaryInfoRenderer`/`videoOwnerRenderer`/`twoColumnWatchNextResults` 导致标题退化为 `videoId` 与推荐列表空白），且与 HTTP 206 预热探测**完全并行**；解析时从 `twoColumnWatchNextResults/secondaryResults` 提取推荐列表并补全 `description`/`viewCount`/`channelUrl` 兜底<br>5. `WebViewJsChallengeSolver` 仅在真实异常或 `TimeoutCancellationException` 时于 `NonCancellable` 上下文中销毁 `WebView`（避免竞速取消误杀健康实例）；`app/proguard-rules.pro` **必须保留** `@android.webkit.JavascriptInterface` 方法与 `WebViewJsChallengeSolver$EjsBridge` 防止 Release 包 R8 裁剪失效<br>6. `CallsToAction.pickTrack` 仅匹配英文字幕，`WatchViewModel` 跳过直播/离线/超 2 小时视频；`EndScreen.fetch` 对 `hl`/`gl` 做 URL 编码 | 若上游大改了 `YouTubeRepository`、`proguard-rules.pro` 或 `EndScreen` 解析逻辑，保留上游新解析代码，再套回有界缓存、`videoLoads` 并发去重、`botCheckFastPath`、`AuthenticatedStreamExtractor` + `WebViewJsChallengeSolver`（含 `VISIONOS`/`visitorData`、清单 EJS 解码且仅改 `/s/` 不碰 `/sig/`、无 `Range` 探测、`WEB /next`、并行预热/竞速、`EjsBridge` ProGuard 规则）与 `finally` 清理；上游升级 `third_party/ejs/` 时同步拷贝到 `Android/StreamTube-Android/app/src/main/assets/ejs/`。 |

---

### Tier 3：通用 Bug 修复（合并时检查上游是否已修复；若上游已有更优方案可直接采纳上游）

| 文件 | 本 Fork 已修复的问题 | 决策规则 |
| :--- | :--- | :--- |
| `res/xml/file_paths.xml`、`download/DownloadWorker.kt`、`download/DownloadRepository.kt`、`ui/components/Sheets.kt` | 1. Android 8/9 公共目录下载权限申请 + `DownloadWorker.publish` 写入公共 `Download/Stream Tube`<br>2. `file_paths.xml` 补充 `<external-path name="public_downloads" path="Download/Stream Tube/" />` 防 `FileProvider` 崩溃<br>3. `DownloadRepository.uriFor` 检查文件存在并 `runCatching` 兜底<br>4. `DownloadWorker.mux` 放入 `Dispatchers.IO`、支持 `ensureActive()` 取消中断、改用 2 MiB `allocateDirect` | 若上游未改动下载器，全量保留；若上游重构下载器，务必核对 Android 9 公共目录与 `file_paths.xml` 配套。 |
| `ui/screens/watch/PlayerControls.kt` | 1. 长按 2x 加速前保存 `val prevSpeed = latestState.speed`，并在 `try..finally` 中恢复（防止原非 1x 倍速被重置为 1.0x）<br>2. 退出全屏/销毁时恢复 `BRIGHTNESS_OVERRIDE_NONE` 防止锁死亮度<br>3. `maxVol.coerceAtLeast(1f)` 防除零<br>4. 进度预览横坐标 `maxX = (maxWidth - previewW - 8.dp).coerceAtLeast(8.dp)` 防窄屏 `coerceIn` 空范围崩溃 | 检查上游是否已修这 4 个问题；未修则保留。 |
| `ui/screens/watch/PlayerSheet.kt`、`PlayerOverlays.kt`、`ChannelScreen.kt` | 1. `computeExpandedVideoHeight()` 在非全屏非宽屏分支将 `minH` 上限钳制到 `maxH = fullH * 0.6f`，修复 Android 17 关闭画中画过渡帧（及分屏/小横屏车机）中 `coerceIn` 空范围崩溃（`maximum < minimum`）<br>2. 悬浮小窗拖拽缩放复用 `floatMaxW = (fullW - floatMargin * 2).coerceAtLeast(150.dp)`，详情区域/侧边栏/频道 Pager 尺寸均 `.coerceAtLeast(0.dp)`，`EndScreenOverlay` 拦截 `<= 0.dp` 防除零 `NaN` | 检查上游是否已修复小窗口过渡帧崩溃；未修则保留。 |
| `ui/screens/comments/CommentsController.kt` | `reloadSorted()` 去重 `.distinctBy { x -> x.id }` 防 `LazyColumn` 重复 Key 崩溃；`load()` 与 `reloadSorted()` 同步取消 `timedJob` | 检查上游是否已修；未修则保留。 |
| `data/innertube/InnerTube.kt`、`YouTubeWeb.kt`、`AppContainer.kt`、`data/account/WatchReporter.kt`、`data/account/AccountRepository.kt`、`ui/screens/account/WebSignIn.kt`、`ui/screens/account/AccountScreen.kt` | 1. `InnerTube.resolveRegion()` 过滤 YouTube 不支持的 `gl` 地区码（如中文设备默认的 `CN` 会导致所有 InnerTube 请求返回 HTTP 400 `INVALID_ARGUMENT`，进而导致频道 `Home` 页报错），自动回落至 `US`，并在只读接口遇到 HTTP 400 且 `gl != "US"` 时自动以 `US` 重试一次；`resolveLanguage()` 保留 `zh-CN` / `zh-TW`<br>2. `YouTubeWeb.channelHome()` 规范化 `channelId` 并兜底无 `selected` 标记的 `expandableTabRenderer`<br>3. `WatchReporter.kt` 对齐桌面端 `src/api/history.rs` + `web/reporting.rs`：同时支持 Google 浏览器登录（`account.web`，优先）与 TV 授权码登录（`account.tv`，回退），动态获取 `INNERTUBE_CLIENT_VERSION` 与 `signatureTimestamp`（`sts`），并使用禁止重定向的独立客户端上报 `/api/stats/playback` & `watchtime`，解决仅用 Google 登录时 Android 观看历史不同步到 YouTube 账号的问题<br>4. `WebSignIn.kt` / `AccountScreen.kt` / `AccountRepository.kt` / `InnerTube.sapisidHash()`：`SIGN_IN_URL` 使用 `https://m.youtube.com/signin`、剥离 WebView UA 中的 `; wv` 与 `Version/4.0`、`isSignInHost` 放行 `*.google.com`/`gstatic.com` 并拦截 `intent://`、等待 `removeAllCookies` 回调后再 `loadUrl`、落地 `/oops` 时先自动尝试一次 `channel_switcher` 恢复并在失败后给出分流/代理诊断条及 **Retry** / **Import cookies.txt** 入口、仅在真正落地 `youtube.com`/`www.youtube.com`/`m.youtube.com`（排除 `accounts.youtube.com`、`/signin` 与 `/oops`）且含 `LOGIN_INFO` 时自动捕获、开启登录期第三方 Cookie（退出即销毁）、`flush()` 后合并多子域 Cookie 并支持 `__Secure-1P*`、右上角 **✓** 手动完成、`connectWeb` 兼容 `googleAccountHeaderRenderer` 且 `pageId` 被拒时自动无 `pageId` 重试，并新增与桌面端对齐的 `AccountRepository.importCookiesTxt()`（支持 Netscape `cookies.txt` 与原始 `Cookie:` 头）及 `AccountScreen` / `WebSignIn` 文件导入入口 | 检查上游是否已修复中文设备 `gl=CN` 报错、`WatchReporter` 仅支持 TV 登录及 `WebSignIn` 丢 Cookie/跳转中断与 `cookies.txt` 导入；未修则保留。 |
| `player/PlaybackService.kt` & `AndroidManifest.xml` | 1. `PlaybackService` 声明 `android:stopWithTask="false"`，`sessionActivity` 补充 `FLAG_ACTIVITY_NEW_TASK \| FLAG_ACTIVITY_CLEAR_TOP \| FLAG_ACTIVITY_SINGLE_TOP`<br>2. `onTaskRemoved()` 通过 `shouldStopOnTaskRemoved()` 区分画中画关闭（保留服务与通知栏播放控制条）与多任务划掉（未播放或关闭 `backgroundPlay` 时释放会话绑定并调用 `pauseAllPlayersAndStopSelf()`）<br>3. `MediaSession.Builder` 接入 `SafeMediaBitmapLoader`：封面预缩放到严格小于系统 `config_mediaMetadataBitmapMaxSize` 且不对外共享缓存主位图（每次返回独立副本），彻底规避 Android 15 部分第三方 ROM（如 2025 年中前后的 Evolution X 10.7 / crDroid）在 `MediaMetadata$Builder.scaleBitmap` 回收共享位图导致的 `cannot use a recycled source in createBitmap` 闪退，并让通知栏封面同步走 `Http.client`（支持代理与 IPv4） | 检查上游是否已完整修复画中画关闭连带杀通知栏与第三方 ROM `MediaMetadata` 位图崩溃问题；未修则保留。 |

#### 画中画（PiP）跨版本专项合并注意点（Android 8–17 联动约束）

画中画关闭后保留后台播放与通知栏控制条依赖以下 **5 条联动约束**，合并上游时**缺一不可**（上游若重构了播放器页面、Activity 生命周期或 `PlaybackService`，必须逐项复核）：

1. **会话生命周期解耦**：`AndroidManifest.xml` 保持 `PlaybackService` 的 `android:stopWithTask="false"`；`MediaController` 归 `AppContainer.ensureMediaSession()`/`releaseMediaSession()` 持有，`MainActivity.onDestroy()` **不得**解绑或释放 `PlaybackService`；通知栏点击 `PendingIntent` 保持 `NEW_TASK | CLEAR_TOP | SINGLE_TOP`。
2. **PiP 退出竞态与意图防丢**：`MainActivity` 在 `onPictureInPictureModeChanged(false)`（仍处于 `STARTED` 时）必须先调用 `player.onPipExiting()`，展开回前台在 `onResume()` 调用 `player.onPipExpanded()`，真正关闭在 `onStop()`/`onDestroy()` 调用 `player.onPipDismissed()`（按 `pipDismissAction` 默认暂停播放或继续后台播放，同时保留通知栏控制条），确保 `onTaskRemoved()` 抢跑早于 `onStop()` 时仍能命中宽限期并同步遵循暂停策略；`openPlayer`/`openDownloads` 保持 `Channel(Channel.BUFFERED)` 防 Activity 重建丢通知栏点击意图。
3. **Android 17 退出过渡帧布局防崩（高危！）**：Android 17 关闭 PiP 时会先回调 `onPictureInPictureModeChanged(false)` 再恢复全屏尺寸，导致 Compose 在 PiP 小横窗尺寸（如 Pixel 8 Pro 的 `562×316 px` ≈ `250dp × 140dp`）下渲染 `PlayerSheet`。合并上游 `PlayerSheet.kt` / `PlayerControls.kt` / `PlayerOverlays.kt` / `ChannelScreen.kt` 时，**严禁**出现未钳制上界的 `coerceIn(videoW * 9/16, fullH * 0.6f)`、`coerceIn(8.dp, maxWidth - previewW - 8.dp)`、`coerceIn(150.dp, fullW - floatMargin * 2)` 或可能为负的 `Dp` 宽高减法；务必保留 `computeExpandedVideoHeight()`、`.coerceAtLeast(0.dp)` 与 `<= 0.dp` 守卫。
4. **PiP 横竖屏与恢复解码联动**：`StreamTubeRoot` 自动横屏全屏必须保留 `!hooks.isInPictureInPicture` 守卫（防进入 16:9 画中画窗口时误切换全屏）；`MainActivity.onStart()` 必须保留 `container.player.onForeground()`，确保关闭画中画后从通知栏或桌面切回前台立即恢复视频渲染。
5. **回归单测锁定**：保持 `PlaybackLifecycleTest`（含 `expandedVideoHeightDoesNotCrashOnAndroid17PipExitFrame` 与 `shouldStopOnTaskRemoved` 全分支用例）在本地验证与 `.github/workflows/build-release.yml` 中持续运行且全绿。

---

### Tier 4：Windows 桌面端稳定性、安全与性能优化（合并时检查上游是否已修复；未修则融合保留）

| 文件 | 本 Fork 已修复 / 优化的内容 | 决策规则 |
| :--- | :--- | :--- |
| `vendor/gpui-pre/src/assets.rs`、`vendor/gpui-pre/PATCHES.md`、`vendor/gpui-pre-windows/src/directx_atlas.rs` | 1. `RenderImage::into_raw_bytes()` 回收已释放的视频帧缓冲区<br>2. DirectX 图集 `CreateShaderResourceView` 失败时避免 `free_list` 槽位泄漏 | 若上游升级了 `vendor/gpui-pre*`，核对上述两点后保留或按新版本适配。 |
| `src/player/mpv.rs`、`src/player/controller.rs`、`src/player/preview.rs` | 1. 3 槽视频帧缓冲池（`recycle_frame`）消除 60 Hz 大块 `VirtualAlloc`/`VirtualFree` 抖动，4 字节像素写入循环优化<br>2. `Mpv::new` 部分初始化失败清理句柄与线程防泄漏/UAF；`release_tab_engine` 后台线程异步 Drop `Mpv` 防卡顿 UI<br>3. `mpv_quoted_option("demuxer-lavf-o", ...)` 解决直播请求头含逗号解析错乱；`CARGO_MANIFEST_DIR` DLL 查找仅限 `debug_assertions`；macOS 优先从 `.app/Contents/Frameworks/libmpv.2.dylib` 与 Homebrew 路径加载 `libmpv.2.dylib`<br>4. Windows 后台暂停视频解码支持 `bg_video_suspend_secs` 三档（`60` = 1 分钟后、`-1` = 从不、`0` = 立即）<br>5. 截图防覆盖与错误提示；`sweep_playback_cache()` 启动清理残留播放缓存；`preview.rs` 移除 UI 线程同步 mpv IPC 并走本地 HLS 代理 | 检查上游是否已修；`bg_video_suspend_secs`、macOS `Frameworks` 查找与帧缓冲池如上游未实现则融合保留。 |
| `src/player/proxy.rs`、`src/api/http.rs`、`src/api/jsc.rs`、`src/api/streams.rs`、`src/api/services.rs`、`src/api/innertube.rs` | 1. 代理配置校验 `validate_proxy` + 非法代理改为失败关闭（loopback sink）防直连泄漏；`proxy.rs` 配置代理时不再 `302` 绕过代理、修复 `total - 1` 下溢、限制 64 并发与 10s/64KiB 请求头读上限，并采用上游流式开播预取（`OpeningGuard` + `Slot::Playlist`/`Slot::Segment` + `relay_pass`，离开视频即释放）<br>2. `jsc.rs` 内嵌 `include_str!` EJS 脚本兜底 + GitHub Release SHA-256 校验、融合上游 `STRUCTURED_CLONE` + `solver_program()` 与本 Fork `lib.lib` 解包 / 已有 `require` 委派（兼容 `yt-dlp/ejs` 0.9.0+ esbuild 格式与 `jsc.default`）、`todo_n/sig` 排序后再 `dedup`、有界缓存（4096）+ 并发串行 + QuickJS 执行超时中断<br>3. `streams.rs` 悬停预取改单一防抖线程、`yt-dlp` 调用加 45s 超时、补全音频语言码与不区分大小写匹配、`bot_check()` 补充匹配 `login_required`（非英文界面也能触发 IPv4/IPv6 自动切换），`resolve_once()`、`tv()`（命中 `isPostLiveDvr: true` 且无 HLS 清单时）、`with_sign_in_fallback()` 与 `ytdlp_fallback()` 均会在风控/直播/刚结束 `post_live` 缺 HLS 时优先尝试原生 `web_live()`（带浏览器 Cookie 调 `WEB /player`，**仅解开 `/n/` 或 `?n=` 参数且绝不触碰已签名的 `/sig/`** 以防 `seg.ts` 返回 HTTP 403，再经 `hls_variants()` 解析清晰度与音轨），再回退 `ytdlp_signed_in()`；`ytdlp_fallback()` 在带 Cookie 失败且匿名也失败时保留 `\nyt-dlp (signed in): ` 标签以便 `view.rs` 显示真实账号侧报错；`ytdlp_empty_reason()` 透出真实 YouTube 错误（并对仅含 `http_dash_segments` 的 `post_live` 给出明确提示）；`services.rs` 使用 `rand::rng()` 生成 SB ID 且 DeArrow 尊重 `sponsorblock_server`<br>4. `innertube.rs`：`playlist()` 对动态合辑 Mix（`RD...`，不含 `RDCLAK`）改走 `next` 接口加载并兼容 `browse` 空结果回退，修复搜索页点进合辑显示“0 个视频”的问题；`call()` 在只读接口（`next`/`browse`/`search`）匿名命中 Google `HTTP 403 <title>Sorry...</title>` 时自动携带已连浏览器 Cookie（`web_call`）重试一次，解决受限节点下视频详情与推荐列表空白问题 | 检查上游是否已修对应安全/稳定性及合辑播放列表问题；未修则保留。 |
| `src/store.rs`、`src/api/web.rs`、`src/api/auth.rs` | 1. Windows DPAPI 加密本地存储的 `web_session` Cookie、`auth` 及多账号 `auth_accounts` OAuth Token（兼容明文自动迁移）<br>2. `settings.json` 写入增加 Windows 文件锁重试；SQLite 启用 `busy_timeout=5000` 并消除读查询 `.unwrap()` panic<br>3. 新增 `bg_video_suspend_secs` 字段；`auth.rs` 串行化 OAuth 刷新并限制头像并发 ≤ 6；`web.rs` 启动清理旧版/孤儿 `signin-browser*` 目录、处理 Edge Startup Boost 锁文件冲突，将 `SIGN_IN_URL` 改为 `https://www.youtube.com/signin`（由 YouTube 先下发前置 Cookie 再跳转 Google 登录，避免空档案触发 `youtube.com/oops`），并让 `if_disconnected()` 与 `HistorySession::{current, if_current}()` 同步检查 `EXPIRED` 状态（浏览器 Cookie 过期后自动回退 TV 授权码登录读写观看历史，设置页仍保留重连提示） | 检查上游是否已修；DPAPI 加密与 `bg_video_suspend_secs` 建议长期保留。 |
| `src/downloads.rs`、`src/main.rs`、`src/links.rs`、`src/lan_cast.rs`、`src/api/web.rs` | 1. `downloads.rs` 原子并发上限（≤ 3）、采用上游 `std::io::pipe()`（规避 Win11 25H2 `#635` 崩溃）+ `mpsc` 取消轮询与 `kill_tree` 杀进程树 + `remove_leftovers` 及 `.part` 原子重命名、保留 Windows 保留设备名与尾部点号转义并叠加 200 字节 UTF-8 截断、修复 `fetch_ffmpeg` 使用 `System32\tar.exe` 与原子暂存/清理、清理失败残文件，并支持 macOS 静态 `.gz` FFmpeg 解压与 `yt-dlp_macos`<br>2. `main.rs` 追加而非覆盖 `no_proxy`、退出时刷盘全部标签页进度、启动清理 `signin-browser*` 与 `playback-cache`、正常退出清理 `instance` 文件、macOS 设置 `traffic_light_position`<br>3. `links.rs` 协议头 ASCII 不区分大小写且修复移动便携版后的失效注册表路径，macOS 通过 POSIX `kill(pid, 0)` 准确检测单实例存活；`web.rs` 扫描 macOS `/Applications` 与 `~/Applications` 下的 Chromium 浏览器 `.app`；`lan_cast.rs` 并发有界（≤ 8）工作线程防阻塞 | 检查上游是否已修；未修则保留。 |
| `src/tray.rs`、`src/ui/app_icon.rs`、`src/media_controls.rs`、`src/updater.rs`、`installer/streamtube.iss` | 1. `tray.rs` 最小化窗口用 `SW_RESTORE`、`TASKBAR_CREATED` 排除 `WM_NULL`、托盘图标跟随主题色；`app_icon.rs` 加 `LR_SHARED` 防 `HICON` 泄漏、移除 `-ExecutionPolicy Bypass` 且仅变更时调用 `SHChangeNotify`<br>2. `media_controls.rs` 已随上游 v1.2.0 重构为统一 `media_session::follow`（支持封面缩略图、播放速率、拖动进度与 `Command::Stop` 映射暂停）<br>3. `updater.rs` 优先选择含当前平台资产的最新非草稿 Release（防 Android-only Release 误判）、节流下载进度刷新，并吸收上游安装器残留统计与清理（`installers_size`/`delete_installers`/`INSTALLER_IN_USE`）<br>4. `installer/streamtube.iss` 移除高危全目录递归卸载 `[UninstallDelete]`，改为精确清理与 `dirifempty` | 若上游修改了 `updater.rs` 或安装脚本，注意保留平台资产过滤与安全卸载规则。 |
| `src/ui/mod.rs`、`src/player/view.rs`、`src/ui/image_cache.rs`、`src/ui/cards.rs`、`src/assets.rs`、`src/ui/pages/{home,subscriptions,channel,settings}.rs`、`src/i18n/locales/*.json` | 1. `ui::blocking` 改有界（≤ 64）复用线程池 + `catch_unwind` 防后台 panic 拖垮 UI 线程；`friendly_error()` 先拦截 `verification_requested` 并将宽泛 `"connect"` 收紧为真实网络错误短语，`view.rs` 的 `playback_error_message()` 补充匹配 `verification_requested` 并区分已 TV 登录态，防止非英文 `LOGIN_REQUIRED` 误报“无法访问 YouTube”<br>2. `image_cache.rs` 采纳上游 `#592` 滚动期离屏图片回收（`trim_off_screen` + 500ms 防抖 + O(1) `total`），同时保留失败图片 30s 冷却重试（`FAILED_RETRY_AFTER`）与翻页清理过期失败项<br>3. 新增桌面端视频列表视图：`Settings.feed_layout`（`"grid"` / `"list"`）、`assets.rs` 补齐 `layout-grid`/`list` 图标、`cards.rs` 提供 `video_row_with`/`list_item`/`list_thumb_width`/`list_row_gap`，首页/订阅页/频道页均支持网格与左侧缩略图列表切换（含顶部快捷切换按钮与设置页选项）<br>4. `settings.rs` 保存代理前校验格式并在 Windows 端提供“后台暂停视频解码”三档切换；全部 15 个语言包 `src/i18n/locales/*.json`（含 `pl.json`、`pt.json`）同步补齐新增 key（确保 `every_language_has_the_same_messages_and_arguments` 单测通过） | 若上游改动设置页、错误提示、页面列表或语言包，保留上游新增项并同步维护代理校验、验证错误防误报、三档后台暂停、列表视图及全部语言包的 key 一致性。 |

---

## 4. 合并后 13 条红线自检清单

每次同步完上游、提交之前，AI **必须逐条验证**：

1. [ ] `app/build.gradle.kts` 中 `minSdk <= 28` 且未限制 64-bit-only ABI。
2. [ ] `gradle/wrapper/gradle-wrapper.properties` 与当前 AGP 版本兼容（AGP 8.13.x 对应 Gradle 8.14.x，未误升 Gradle 9.6+）。
3. [ ] `AppUpdater.kt` 与 `src/updater.rs` 的 `REPO` 均指向 `sjnhnp/Stream-Tube-Desktop`，且分别支持 `android-v*`/`win-v*`、Windows `x64`/`arm64` 架构隔离与两段式版本号。
4. [ ] `.github/workflows/` 仅保留统一工作流 `build-release.yml`，不含 `upload-artifact`，不含 `ScreensTest`，保留 Windows `x64`+`arm64` 双架构与 Android 独立版本自动递进及中文更新日志。
5. [ ] `file_paths.xml` 包含 `<external-path name="public_downloads" path="Download/Stream Tube/" />`。
6. [ ] `StreamTubeApp.kt` 使用 `crossfade(false)`（不是 `crossfade(0)`）且保留 `onTrimMemory`。
7. [ ] `Seekbar.kt` 的 `sheetCache` 依然有容量上限，未恢复成无界全局 Map。
8. [ ] `StreamTubeActivity.kt`（原 `MainActivity.kt`）的 `setFullscreen` 尊重 `fullscreenRotate` 且 `onDestroy()` 移除 `playerListener`。
9. [ ] `Settings.kt` 新增的上游配置字段均已正确接入 `toSettings(lowRam, fixedOrientation)`，且未破坏低内存/固定屏默认策略。
10. [ ] 本地 `compileReleaseKotlin`、`compileDebugKotlin` 及离线单元测试全部 `BUILD SUCCESSFUL`。
11. [ ] 桌面端关键红线完好：`installer/streamtube.iss` 无全目录递归 `[UninstallDelete]`、`src/api/http.rs` 与 `src/player/proxy.rs` 代理失败关闭不直连泄漏、`src/store.rs` 保留 DPAPI 与 `bg_video_suspend_secs`、`Cargo.toml`/`Cargo.lock` 与 CI `--locked` 一致。
12. [ ] Android 画中画跨版本（8–17）闭环完好：`AndroidManifest.xml` 保留 `stopWithTask="false"`，`AppContainer` 持有应用级 `MediaController`，`PlaybackService.shouldStopOnTaskRemoved()` + `MainActivity`/`PlayerManager`（`onPipExiting`/`onPipExpanded`/`onPipDismissed`）完整联动，`PlayerSheet.computeExpandedVideoHeight()` 及相关小窗口布局无 `coerceIn` 空范围 / 负尺寸风险，且 `PlaybackLifecycleTest` 全绿。
13. [ ] Android EJS 认证回退与 Release 混淆闭环完好：`app/proguard-rules.pro` 保留 `@android.webkit.JavascriptInterface` 与 `WebViewJsChallengeSolver$EjsBridge`、`assets/ejs/yt.solver.{lib,core}.min.js` 完好、`AuthenticatedStreamExtractor` 的 `/next` 始终走 `InnerTube.Client.WEB` 且与 HTTP 206 预热探测并行、`preferAuthenticated` 下并发竞速 `ANDROID_VR` 与已登录 `TVHTML5`、`YouTubeRepository` 保留自愈 `botCheckFastPath`、`PlayerManager` 保留 `mergeDetails()`、`AppContainer` 保留懒加载 `init` / `releaseWebView()` / 后台预热 `tv-player-ias.js`，且 `WatchReporterTest` 全绿。

---

## 5. 下次直接发给 AI 的快捷指令

下次你想同步上游时，直接对 AI 发送以下提示词即可：

> 请严格按照根目录的 `FORK_UPSTREAM_SYNC.md` 同步合并上游 `upstream/main` 的最新代码，吸收上游的修复和新功能，同时完整保留本 Fork 的 2GB 竖屏车机优化和手动直发 Release 配置。完成红线自检和本地编译验证后，用中文写 commit 信息提交并推送。
