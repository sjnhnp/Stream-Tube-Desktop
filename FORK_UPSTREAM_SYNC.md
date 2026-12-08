# 上游同步与自定义保留指引（AI 协作手册）

> 本文档供 AI 编程助手（Antigravity / Claude Code / Codex / Cursor 等）在同步合并上游仓库时直接遵循，目标是：**完整吸收上游新功能与 YouTube 接口修复，同时 100% 保留本 Fork 的 2GB 32 位竖屏车机优化、Bug 修复与免 Artifact 直发 Release 流程。**

---

## 1. 仓库与目标设备画像

- **本 Fork 仓库（`origin`）**：`https://github.com/sjnhnp/Stream-Tube-Desktop.git`
- **上游仓库（`upstream`）**：`https://github.com/Avaneesh-Inamdar/Stream-Tube-Desktop.git`
- **定制覆盖范围**：
  - **桌面端**（`src/`、`Cargo.toml`、`vendor/`、`packaging/` 等）：本 Fork **无任何定制**。合并时凡桌面端冲突，**一律直接采用上游版本（`--theirs`）**。
  - **Android 端与 CI**（`Android/StreamTube-Android/`、`.github/workflows/android*.yml`）：本 Fork 的全部定制均集中在此，必须严格按本文档第 3 节规则合并。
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
git diff --stat HEAD..upstream/main -- Android/ .github/workflows/android*.yml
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
- 若 `src/`、桌面端 workflow、`README.md`、`Android/RELEASE_NOTES.md` 等非定制文件发生冲突：直接 `git checkout --theirs <file>` 采用上游版本。
- 若 Android 或 `.github/workflows/android*.yml` 发生冲突：严格按照 **第 3 节的三档冲突决策矩阵** 逐项处理。

### Step 4：按第 4 节执行“合并后 10 条红线自检”
逐条确认所有红线未被上游代码意外覆盖或破坏。

### Step 5：本地编译与单元测试验证
在 `Android/StreamTube-Android` 目录下执行验证（Windows 下需确认 `JAVA_HOME` 指向兼容当前 Gradle 的 JDK 17 或 JDK 21，且设置了 `ANDROID_HOME`）：
```powershell
# 示例（Windows PowerShell）
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"   # 若本机装了 JDK 21 则优先用 JDK 21（可跑 Robolectric）
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Set-Location Android\StreamTube-Android
.\gradlew.bat compileReleaseKotlin compileDebugKotlin testDebugUnitTest --tests "com.streamtube.app.AppUpdaterTest" --tests "com.streamtube.app.NewFeaturesTest" --tests "com.streamtube.app.LiveChatTest" --tests "com.streamtube.app.EndScreenTest" --tests "com.streamtube.app.LocaleParseTest" --tests "com.streamtube.app.RotationExitTest" --no-daemon --console=plain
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
| `.github/workflows/android.yml` | 1. 仅 `workflow_dispatch` + `workflow_call`（无 `push`/`pull_request` 自动触发）<br>2. **零 Artifact 占用**（禁止引入 `actions/upload-artifact`）<br>3. `version` 参数支持带/不带 `v`，留空自动读取最近非草稿 Release 末位 `+1`<br>4. 动态注入 `APP_VERSION_NAME` 与 `APP_VERSION_CODE = 100 + run_number`<br>5. 无 Keystore Secrets 时用 `keytool` 临时签名兜底<br>6. `fetch-depth: 0` + 自动生成自上次 Release 以来的中文更新日志（含 Compare 链接），不读上游静态 `RELEASE_NOTES.md`<br>7. 移除 `ScreensTest`，保留离线单测 + `timeout-minutes` + `GRADLE_OPTS=-Xmx3g` | **以本 Fork 为准**。仅当上游修改了 `java-version`、Android SDK/build-tools 版本、或新增了**纯离线**单元测试类时，增量同步这些参数。 |
| `.github/workflows/android-release.yml` | 移除 `download-artifact` / 独立 `publish` Job，改为直接调用 `android.yml`；`versionName` 提取使用 `sed -E 's/.*"([^"]+)"[^"]*$/\1/'` | **以本 Fork 为准**。 |
| `Android/.../data/update/AppUpdater.kt` & `AppUpdaterTest.kt` | 1. `REPO = "sjnhnp/Stream-Tube-Desktop"`，`ALLOWED_REPOS = listOf(REPO)`<br>2. `extractApkVersion` 正则支持两段式与三段式：`\d+\.\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?`<br>3. tag 兜底剥离 `android-` 前缀 | **双向融合**：吸收上游更新器逻辑改进，但**绝不能**把 `REPO`/`ALLOWED_REPOS` 改回上游仓库，也不能丢掉两段式版本正则。 |
| `Android/.../app/build.gradle.kts` | 1. `versionCode` / `versionName` 支持 `APP_VERSION_CODE` / `APP_VERSION_NAME` 环境变量覆盖<br>2. `minSdk <= 28`、`splits { abi { isEnable = false } }`（32 位通用包）<br>3. `testOptions.unitTests` 保持 `maxHeapSize = "2g"`、开启 `testLogging`、**不全局设置** `robolectric.graphicsMode=NATIVE` | **双向融合**：上游新增依赖/升级 `compileSdk` 或默认 `versionName` 时完整吸收，同时保留上述 3 项配置。 |

---

### Tier 2：2GB / 32 位 / 固定竖屏车机核心优化（必须保留并与上游新功能融合）

| 文件 | 必须保留的定制内容 | 合并注意点 |
| :--- | :--- | :--- |
| `util/DeviceProfile.kt`（新增） | 提供 `isLowRam`（`isLowRamDevice` 或物理内存 `1..3GiB`）、`isCarDevice`、`hasAccelerometer`、`prefersFixedOrientation` | Fork 独占文件，不会冲突。注意 `totalMem` 必须用 `in 1L..LOW_RAM_BYTES` 避免 Robolectric 返回 `0` 时误判。 |
| `StreamTubeApp.kt` | 1. 启动读取 `lowRam`，传入 `Http.init(cacheDir, lowRam)`<br>2. 低内存 Coil：内存缓存 `0.10`、磁盘缓存 `50MB`、`allowRgb565(lowRam)`、`if (lowRam) crossfade(false) else crossfade(180)`、跳过 GIF 动图解码器<br>3. 重写 `onTrimMemory` / `onLowMemory` 清空 Coil 缓存并调用 `container.clearMemoryCaches()` | **严禁**把 `crossfade(false)` 改成 `crossfade(0)`（Coil 会抛 `IllegalArgumentException`）。 |
| `ui/screens/watch/Seekbar.kt` | 1. `sheetCache` 限制最多 `6` 张（`sheetOrder` 队列淘汰），防 OOM<br>2. 雪碧图启用 `allowRgb565(true)`<br>3. 导出 `clearStoryboardCache()` 供 `onTrimMemory` 清理<br>4. 进度条 Canvas 触控高度 `36.dp` | 若上游重构了 `Seekbar` 视觉，保留有界缓存、`RGB_565`、`clearStoryboardCache()` 和 `>= 36.dp` 触控热区。 |
| `player/PlayerManager.kt` | 1. 低内存 `DefaultLoadControl`：`8s–20s`、`12 MiB` 上限、`setPrioritizeTimeOverSizeThresholds(false)`<br>2. 提供 `releaseDecoders()` 释放硬解器但保留队列/进度<br>3. 播放期间定时 `savePosition()` 间隔 `15_000ms`<br>4. 切新视频重置单曲循环 `loop = if (it.current?.id == video.id) it.loop else s.loop`<br>5. `selectAudio()` 传入组内全部受支持 track indices（不锁死 index `0`）<br>6. 后台暂停视频解码支持 `bgVideoSuspendSec` 三档（`60` = 1 分钟后、`-1` = 从不、`0` = 立即），仅在真正禁用过时才于回前台/PiP/`stop()` 恢复 | 吸收上游播放器新功能（如流解析/倍速/手势/字幕增强），保留上述 6 项行为。 |
| `ui/screens/shorts/ShortsScreen.kt` | 1. `ShortsPlayer` 使用 `DefaultRenderersFactory().setEnableDecoderFallback(true)` + `AudioAttributes(handleAudioFocus=true)` + `setHandleAudioBecomingNoisy(true)`<br>2. 低内存 `DefaultLoadControl`：`4s–10s`、`6 MiB` 上限<br>3. 监听 `LocalLifecycleOwner` 在 `ON_STOP` 暂停 Shorts<br>4. 进入 Shorts 时先判断 `c.isPlayerInitialized()`；低内存调用 `c.player.releaseDecoders()` 防双硬解黑屏<br>5. `beyondViewportPageCount = if (lowRam) 0 else 1` | 若上游重构了 Shorts 播放器，务必检查新实现是否仍满足：音频焦点、后台暂停、低内存不双开硬解。 |
| `data/prefs/Settings.kt` & `ui/screens/settings/SettingsScreen.kt` | 1. 新增 `fullscreenRotate` 设置项（UI：`Settings -> Player -> Rotate on fullscreen`）与 `bgVideoSuspendSec` 设置项（UI：`Settings -> Player -> Pause video in background`，支持 `After 1 minute` / `Never` / `Immediately`）<br>2. `Preferences.toSettings(lowRam, fixedOrientation)`：低内存默认 `qualityWifi=720`、`preferredCodec="h264"`、`seekbarThumbnails=false`、`showEndScreens=false`；固定屏默认 `rotateToFullscreen=false`、`fullscreenRotate=false`<br>3. `restore()` 校验 `sbServer`/`daServer`/`daThumbServer` 必须以 `https://` 开头 | **高频冲突点**：上游经常新增设置项。合并时保留上游所有新字段，同时维护 `toSettings(lowRam, fixedOrientation)` 签名和上述默认策略。 |
| `MainActivity.kt` & `ui/StreamTubeRoot.kt` | 1. `MainActivity` 追踪 `everPortrait`（`onCreate` + `onConfigurationChanged`）<br>2. `setFullscreen` 使用 `allowRotate = container.settings.current.fullscreenRotate && everPortrait`，禁止在固定竖屏/车机上强行旋转 90° 或锁死竖屏，**且上游 `#488` 的 `exitListener` 仅在 `allowRotate` 为 `true` 时启用**（防止固定竖屏车机刚进全屏就被自动踢出）<br>3. `playerListener` 在 `onDestroy()` 中调用 `removeListener` 防止泄漏<br>4. `StreamTubeRoot` 仅在屏幕方向**实际发生变化**（`prevOrientation != orientation`）时触发 `rotateToFullscreen`，同时保留上游 `exitFullscreen` 回调 | 上游改动全屏或横竖屏切换时，必须复核竖屏车机点击全屏与退出全屏均不会 90° 侧翻、锁死或被传感器自动退出。 |
| `data/db/Database.kt`、`data/LibraryRepository.kt`、`HomeScreen.kt`、`SubscriptionsScreen.kt`、`ChannelScreen.kt` | 1. `HistoryDao.watchedIds()` 仅查 `videoId` 列<br>2. `LibraryRepository.watchedIdsForFilter` 仅在 `hideWatched == true` 时订阅历史，且 `progress` / `watchedIds` 均加 `.distinctUntilChanged()`<br>3. 三个页面 ViewModel 统一用 `watchedIdsForFilter` 替代全表 `history`<br>4. `HomeScreen` 仅订阅 `player.state.map { it.current?.id }.distinctUntilChanged()` | 上游若新增了带 `ContentFilter` 的列表页，也应让其使用 `watchedIdsForFilter`，避免播放时每 15 秒全表扫 SQLite。 |
| `data/net/Http.kt` & `AppContainer.kt` | 1. `Http.init(cacheDir, lowRam)`（低内存 10MB 缓存）；`clientLazy`/`mediaClientLazy` + `evictConnections()` 仅清理已初始化实例<br>2. `AppContainer`：`playerLazy` + `isPlayerInitialized()`（仅初始化后才响应轨道设置变更）；网络设置首次同步不触发 `evictConnections()`；`sbUserId` 守卫+原子 `edit`；提供 `clearMemoryCaches()` | 保持冷启动真正懒加载，不要在 `AppContainer.init` 中提前实例化 `ExoPlayer` 或 `OkHttpClient`。 |
| `data/services/Services.kt`、`data/innertube/EndScreen.kt`、`data/YouTubeRepository.kt`、`data/CallToAction.kt`、`ui/screens/watch/WatchViewModel.kt` | 1. `SponsorBlock` / `ReturnYouTubeDislike` / `DeArrow`（400 条）、`EndScreen`（50 条）、`channelAvatarCache`（500 条）均为有界同步 LRU 且支持 `clearCache()`<br>2. `YouTubeRepository.channelAvatar` 使用复用 `avatarScope` + `try..finally { avatarLoads.remove(channelUrl) }` + `avatarMisses` 清理<br>3. `CallsToAction.pickTrack` 仅匹配英文字幕，`WatchViewModel` 跳过直播/离线/超 2 小时视频<br>4. `EndScreen.fetch` 对 `hl`/`gl` 做 URL 编码 | 若上游大改了 `YouTubeRepository` 或 `EndScreen` 解析逻辑，保留上游新解析代码，再套回有界缓存与 `finally` 清理。 |

---

### Tier 3：通用 Bug 修复（合并时检查上游是否已修复；若上游已有更优方案可直接采纳上游）

| 文件 | 本 Fork 已修复的问题 | 决策规则 |
| :--- | :--- | :--- |
| `res/xml/file_paths.xml`、`download/DownloadWorker.kt`、`download/DownloadRepository.kt`、`ui/components/Sheets.kt` | 1. Android 8/9 公共目录下载权限申请 + `DownloadWorker.publish` 写入公共 `Download/Stream Tube`<br>2. `file_paths.xml` 补充 `<external-path name="public_downloads" path="Download/Stream Tube/" />` 防 `FileProvider` 崩溃<br>3. `DownloadRepository.uriFor` 检查文件存在并 `runCatching` 兜底<br>4. `DownloadWorker.mux` 放入 `Dispatchers.IO`、支持 `ensureActive()` 取消中断、改用 2 MiB `allocateDirect` | 若上游未改动下载器，全量保留；若上游重构下载器，务必核对 Android 9 公共目录与 `file_paths.xml` 配套。 |
| `ui/screens/watch/PlayerControls.kt` | 1. 长按 2x 加速前保存 `val prevSpeed = latestState.speed`，并在 `try..finally` 中恢复（防止原非 1x 倍速被重置为 1.0x）<br>2. 退出全屏/销毁时恢复 `BRIGHTNESS_OVERRIDE_NONE` 防止锁死亮度<br>3. `maxVol.coerceAtLeast(1f)` 防除零 | 检查上游是否已修这 3 个问题；未修则保留。 |
| `ui/screens/comments/CommentsController.kt` | `reloadSorted()` 去重 `.distinctBy { x -> x.id }` 防 `LazyColumn` 重复 Key 崩溃；`load()` 与 `reloadSorted()` 同步取消 `timedJob` | 检查上游是否已修；未修则保留。 |
| `player/PlaybackService.kt` | `onTaskRemoved()` 检查 `!container.settings.current.backgroundPlay`，关闭后台播放时暂停并停止服务 | 检查上游是否已修；未修则保留。 |

---

## 4. 合并后 10 条红线自检清单

每次同步完上游、提交之前，AI **必须逐条验证**：

1. [ ] `app/build.gradle.kts` 中 `minSdk <= 28` 且未限制 64-bit-only ABI。
2. [ ] `gradle/wrapper/gradle-wrapper.properties` 与当前 AGP 版本兼容（AGP 8.13.x 对应 Gradle 8.14.x，未误升 Gradle 9.6+）。
3. [ ] `AppUpdater.kt` 的 `REPO` 仍是 `sjnhnp/Stream-Tube-Desktop` 且支持两段式版本号。
4. [ ] `.github/workflows/android.yml` 不含 `upload-artifact`，不含 `ScreensTest`，保留版本自动递进与自动中文更新日志。
5. [ ] `file_paths.xml` 包含 `<external-path name="public_downloads" path="Download/Stream Tube/" />`。
6. [ ] `StreamTubeApp.kt` 使用 `crossfade(false)`（不是 `crossfade(0)`）且保留 `onTrimMemory`。
7. [ ] `Seekbar.kt` 的 `sheetCache` 依然有容量上限，未恢复成无界全局 Map。
8. [ ] `MainActivity.kt` 的 `setFullscreen` 尊重 `fullscreenRotate` 且 `onDestroy()` 移除 `playerListener`。
9. [ ] `Settings.kt` 新增的上游配置字段均已正确接入 `toSettings(lowRam, fixedOrientation)`，且未破坏低内存/固定屏默认策略。
10. [ ] 本地 `compileReleaseKotlin`、`compileDebugKotlin` 及离线单元测试全部 `BUILD SUCCESSFUL`。

---

## 5. 下次直接发给 AI 的快捷指令

下次你想同步上游时，直接对 AI 发送以下提示词即可：

> 请严格按照根目录的 `FORK_UPSTREAM_SYNC.md` 同步合并上游 `upstream/main` 的最新代码，吸收上游的修复和新功能，同时完整保留本 Fork 的 2GB 竖屏车机优化和手动直发 Release 配置。完成红线自检和本地编译验证后，用中文写 commit 信息提交并推送。
