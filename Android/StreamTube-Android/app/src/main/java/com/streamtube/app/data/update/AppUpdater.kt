package com.streamtube.app.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.streamtube.app.BuildConfig
import com.streamtube.app.data.net.Http
import com.streamtube.app.data.prefs.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

data class AppRelease(
    val tag: String,
    val version: String,
    val name: String,
    val notes: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val progress: Float) : UpdateState
    data class ReadyToInstall(val release: AppRelease, val file: File) : UpdateState
    data class Error(val message: String, val release: AppRelease? = null) : UpdateState
}

class AppUpdater(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _showDialog = MutableStateFlow(false)
    val showDialog: StateFlow<Boolean> = _showDialog.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }

    fun dismissDialog() {
        _showDialog.value = false
    }

    fun openDialog() {
        _showDialog.value = true
    }

    fun cleanupDownloadedApks() {
        if (!settings.current.deleteApkAfterInstall) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "updates")
                if (dir.exists()) dir.deleteRecursively()
            }
        }
    }

    fun checkForUpdate(manual: Boolean) {
        if (_state.value is UpdateState.Checking || _state.value is UpdateState.Downloading) return
        // A debug build ("1.2.2-debug", com.streamtube.app.debug) can't update itself: "-debug" reads
        // as older than the release of the same version, and the release APK installs as a second app.
        if (BuildConfig.DEBUG) {
            _state.value = if (manual) UpdateState.Error("Debug builds don't update themselves") else UpdateState.Idle
            return
        }
        _state.value = UpdateState.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) { fetchLatestAndroidRelease() }
            result.fold(
                onSuccess = { release ->
                    if (release != null) {
                        _state.value = UpdateState.Available(release)
                        _showDialog.value = true
                    } else {
                        _state.value = UpdateState.UpToDate
                    }
                },
                onFailure = { e ->
                    _state.value = if (manual) UpdateState.Error(e.message ?: "Could not check for updates") else UpdateState.Idle
                },
            )
        }
    }

    fun downloadAndInstall(release: AppRelease) {
        if (_state.value is UpdateState.Downloading) return
        _state.value = UpdateState.Downloading(release, 0f)
        scope.launch {
            val result = withContext(Dispatchers.IO) { downloadVerifiedApk(release) }
            result.fold(
                onSuccess = { file ->
                    _state.value = UpdateState.ReadyToInstall(release, file)
                    launchInstaller(file)
                },
                onFailure = { e ->
                    _state.value = UpdateState.Error(e.message ?: "Update download failed", release)
                },
            )
        }
    }

    fun launchInstaller(file: File): Boolean {
        if (!file.exists()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.files", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    private fun fetchLatestAndroidRelease(): Result<AppRelease?> = runCatching {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases?per_page=30")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "StreamTube-Android/${BuildConfig.VERSION_NAME}")
            .build()
        val (code, body) = Http.client.newCall(req).execute().use { resp ->
            resp.code to resp.body.string()
        }
        if (code == 403 || code == 429) {
            return@runCatching fetchLatestAndroidReleaseFromWeb()
        }
        if (code !in 200..299) error("GitHub returned HTTP $code")
        val releases = json.parseToJsonElement(body).jsonArray
        var best: AppRelease? = null
        for (item in releases) {
            val obj = item.jsonObject
            if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
            val tag = obj["tag_name"]?.jsonPrimitive?.content ?: continue
            val assets = obj["assets"] as? JsonArray ?: continue
            val parsed = pickApkAsset(tag, obj, assets) ?: continue
            if (!isNewer(parsed.version, BuildConfig.VERSION_NAME)) continue
            // The same APK may also be attached to a desktop release: its own Android release has the right notes.
            val cmp = if (best == null) 1 else compareVersions(parsed.version, best.version)
            if (cmp > 0 || (cmp == 0 && best != null && parsed.tag.startsWith("android-") && !best.tag.startsWith("android-"))) {
                best = parsed
            }
        }
        best
    }

    /**
     * Fallback when unauthenticated `api.github.com` hits the shared-IP 60 req/hr rate limit (HTTP 403/429).
     * Uses `github.com` web endpoints (`releases.atom` + `releases/expanded_assets/<tag>` + `SHA256SUMS.txt`),
     * which are not subject to the REST API rate limit while preserving full SHA-256 verification.
     */
    private fun fetchLatestAndroidReleaseFromWeb(): AppRelease? {
        val ua = "StreamTube-Android/${BuildConfig.VERSION_NAME}"
        val atomText = Http.client.newCall(
            Request.Builder().url("https://github.com/$REPO/releases.atom").header("User-Agent", ua).build()
        ).execute().use { resp ->
            if (resp.isSuccessful) resp.body.string() else ""
        }
        val tags = parseAtomTags(atomText).toMutableList()
        if (tags.isEmpty()) {
            val latestTag = Http.client.newCall(
                Request.Builder().url("https://github.com/$REPO/releases/latest").header("User-Agent", ua).build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) error("GitHub returned HTTP ${resp.code}")
                resp.request.url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() && it != "latest" }
            }
            if (latestTag != null) tags.add(latestTag)
        }

        for (tag in tags.take(5)) {
            val eaHtml = Http.client.newCall(
                Request.Builder().url("https://github.com/$REPO/releases/expanded_assets/$tag").header("User-Agent", ua).build()
            ).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string() else ""
            }
            if (eaHtml.isBlank()) continue
            val assetNames = parseExpandedAssetNames(eaHtml, REPO, tag)
            val apkName = assetNames.firstOrNull { name ->
                name.endsWith(".apk", ignoreCase = true) && !name.contains('/') && !name.contains('\\') && !name.startsWith('.')
            } ?: continue
            val version = extractApkVersion(apkName) ?: tag.trim().removePrefix("android-").trimStart('v', 'V')
            if (!isNewer(version, BuildConfig.VERSION_NAME)) return null
            val baseDownload = "https://github.com/$REPO/releases/download/$tag"
            val sha256 = if ("SHA256SUMS.txt" in assetNames) {
                fetchSha256FromSumsUrl("$baseDownload/SHA256SUMS.txt", apkName)
            } else null
            return AppRelease(
                tag = tag,
                version = version,
                name = "Stream Tube $version",
                notes = "",
                apkName = apkName,
                apkUrl = "$baseDownload/$apkName",
                apkSize = 0L,
                sha256 = sha256,
            )
        }
        return null
    }

    private fun pickApkAsset(tag: String, releaseObj: JsonObject, assets: JsonArray): AppRelease? {
        for (a in assets) {
            val obj = a.jsonObject
            val name = obj["name"]?.jsonPrimitive?.content ?: continue
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (name.contains('/') || name.contains('\\') || name.startsWith('.')) continue
            val url = obj["browser_download_url"]?.jsonPrimitive?.content ?: continue
            if (ALLOWED_REPOS.none { url.startsWith("https://github.com/$it/releases/download/") }) continue

            val version = extractApkVersion(name) ?: tag.trim().removePrefix("android-").trimStart('v', 'V')
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val sha256 = obj["digest"]?.jsonPrimitive?.content
                ?.removePrefix("sha256:")
                ?.lowercase()
                ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                ?: fetchSha256FromSums(assets, name)

            return AppRelease(
                tag = tag,
                version = version,
                name = releaseObj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: tag,
                notes = releaseObj["body"]?.jsonPrimitive?.content.orEmpty(),
                apkName = name,
                apkUrl = url,
                apkSize = size,
                sha256 = sha256,
            )
        }
        return null
    }

    private fun fetchSha256FromSums(assets: JsonArray, targetName: String): String? {
        val sumsUrl = assets.firstNotNullOfOrNull { a ->
            val o = a.jsonObject
            val n = o["name"]?.jsonPrimitive?.content
            val u = o["browser_download_url"]?.jsonPrimitive?.content
            if (n == "SHA256SUMS.txt" && u != null && ALLOWED_REPOS.any { u.startsWith("https://github.com/$it/releases/download/") }) u else null
        } ?: return null
        return fetchSha256FromSumsUrl(sumsUrl, targetName)
    }

    private fun fetchSha256FromSumsUrl(sumsUrl: String, targetName: String): String? = runCatching {
        val req = Request.Builder().url(sumsUrl).header("User-Agent", "StreamTube-Android/${BuildConfig.VERSION_NAME}").build()
        val text = Http.client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body.string() else "" }
        parseSha256FromSums(text, targetName)
    }.getOrNull()

    private fun downloadVerifiedApk(release: AppRelease): Result<File> = runCatching {
        val dir = File(context.filesDir, "updates").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        val dest = File(dir, release.apkName)
        val req = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", Http.BROWSER_UA)
            .build()
        Http.mediaClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
            val body = resp.body
            val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        written += n
                        if (total > 0) {
                            _state.value = UpdateState.Downloading(release, (written.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            if (release.apkSize > 0 && dest.length() != release.apkSize) {
                dest.delete()
                error("Downloaded APK is incomplete")
            }
            val expected = release.sha256 ?: run {
                dest.delete()
                error("Missing SHA-256 checksum for APK")
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                dest.delete()
                error("APK checksum verification failed")
            }
        }
        dest
    }

    companion object {
        private const val REPO = "sjnhnp/Stream-Tube-Desktop"
        private val ALLOWED_REPOS = listOf(REPO)

        /** Release notes as plain text: GitHub's Markdown without its marks, title and download line. */
        internal fun plainNotes(markdown: String): String = markdown.lines()
            .map { it.trim() }
            .filterNot { it.startsWith("## ") || it.startsWith("Download **") || it.startsWith("|") }
            .joinToString("\n") { line ->
                line.replace(Regex("^#+ "), "").replace(Regex("^[-*] "), "• ")
                    .replace("**", "").replace("`", "")
                    .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            }
            .replace(Regex("\n{2,}"), "\n").trim()

        internal fun extractApkVersion(fileName: String): String? {
            val stem = fileName.removeSuffix(".apk").removeSuffix(".APK")
            val m = Regex("""(\d+\.\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?)""").find(stem)
            return m?.groupValues?.getOrNull(1)
        }

        internal fun parseAtomTags(xml: String): List<String> =
            Regex("""releases/tag/([^"<\s]+)""")
                .findAll(xml)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

        internal fun parseExpandedAssetNames(html: String, repo: String, tag: String): List<String> {
            val prefix = "/$repo/releases/download/$tag/"
            return Regex("""href="([^"]+)"""")
                .findAll(html)
                .mapNotNull { match ->
                    val href = match.groupValues[1]
                    if (!href.startsWith(prefix)) return@mapNotNull null
                    val rawName = href.removePrefix(prefix).substringBefore('?').substringBefore('#')
                    val name = runCatching { java.net.URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
                    if (name.isNotBlank() && !name.contains('/') && !name.contains('\\') && !name.startsWith('.')) name else null
                }
                .distinct()
                .toList()
        }

        internal fun parseSha256FromSums(text: String, targetName: String): String? =
            text.lineSequence()
                .map { it.trim() }
                .firstNotNullOfOrNull { line ->
                    val parts = line.split(Regex("\\s+"), limit = 2)
                    if (parts.size == 2 && parts[1].trimStart('*') == targetName) {
                        parts[0].lowercase().takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                    } else null
                }

        /** Strips GitHub download tables and HTML <details>/<summary> tags for the in-app dialog. */
        fun formatNotesForDialog(notes: String): String {
            val out = mutableListOf<String>()
            var skipping = false
            for (raw in notes.replace("\r\n", "\n").lineSequence()) {
                val trimmed = raw.trim()
                when {
                    raw.startsWith("## ") -> {
                        skipping = raw.trimStart('#').trim().equals("download", ignoreCase = true)
                        if (!skipping) out.add(raw.trimStart('#').trim())
                    }
                    trimmed.startsWith("<details", ignoreCase = true) -> skipping = false
                    trimmed.equals("</details>", ignoreCase = true) -> Unit
                    skipping -> Unit
                    trimmed.startsWith("<summary>", ignoreCase = true) && trimmed.endsWith("</summary>", ignoreCase = true) -> {
                        out.add(trimmed.substring(9, trimmed.length - 10).trim())
                    }
                    raw.startsWith("# ") -> Unit
                    else -> out.add(raw.replace("**", "").replace("`", ""))
                }
            }
            return out.joinToString("\n").trim()
        }

        internal fun isNewer(remote: String, current: String): Boolean = compareVersions(remote, current) > 0

        internal fun compareVersions(a: String, b: String): Int {
            val pa = parseVersion(a)
            val pb = parseVersion(b)
            for (i in pa.indices) {
                val c = pa[i].compareTo(pb[i])
                if (c != 0) return c
            }
            return 0
        }

        private fun parseVersion(v: String): LongArray {
            val clean = v.trim().trimStart('v', 'V')
            val parts = clean.split('-', limit = 2)
            val nums = parts[0].split('.').map { it.toLongOrNull() ?: 0L }
            val pre = parts.getOrNull(1)?.lowercase().orEmpty()
            val stage = when {
                pre.isEmpty() -> 9L
                pre.startsWith("rc") -> 3L
                pre.startsWith("beta") -> 2L
                pre.startsWith("alpha") -> 1L
                else -> 0L
            }
            val preNum = pre.filter { it.isDigit() }.toLongOrNull() ?: 0L
            return longArrayOf(
                nums.getOrElse(0) { 0L },
                nums.getOrElse(1) { 0L },
                nums.getOrElse(2) { 0L },
                stage,
                preNum,
            )
        }
    }
}
