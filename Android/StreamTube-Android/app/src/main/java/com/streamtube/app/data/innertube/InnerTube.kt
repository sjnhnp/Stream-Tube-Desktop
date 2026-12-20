package com.streamtube.app.data.innertube

import com.streamtube.app.data.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest

/** How a request is signed in, if at all. */
sealed interface InnerTubeAuth {
    /** The TV sign-in's OAuth access token. */
    data class Bearer(val token: String) : InnerTubeAuth

    /** youtube.com's own session cookies, from the in-app browser sign-in. */
    data class Cookies(val cookies: Map<String, String>, val pageId: String?) : InnerTubeAuth
}

/** YouTube's internal API, as youtube.com and the TV app call it (port of the desktop app's innertube.rs). */
object InnerTube {
    const val WEB_VERSION = "2.20251120.01.00"
    const val TV_VERSION = "7.20251120.13.00"
    const val TV_UA = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"
    private const val ORIGIN = "https://www.youtube.com"

    enum class Client(val clientName: String, val id: String, val version: String, val userAgent: String) {
        WEB("WEB", "1", WEB_VERSION, Http.BROWSER_UA),
        TV("TVHTML5", "7", TV_VERSION, TV_UA),
    }

    @Volatile var language: String = "en"
    @Volatile var region: String = "US"

    /**
     * ISO 3166-1 alpha-2 country codes accepted by YouTube's InnerTube `gl` parameter.
     * Countries where YouTube has no regional storefront (notably CN, KP, IR, SY, CU, etc.)
     * cause InnerTube to reject every request with HTTP 400 INVALID_ARGUMENT.
     */
    private val SUPPORTED_REGIONS: Set<String> = setOf(
        "AE", "AL", "AM", "AR", "AT", "AU", "AZ", "BA", "BD", "BE", "BG", "BH", "BO", "BR", "BY",
        "CA", "CH", "CL", "CO", "CR", "CY", "CZ", "DE", "DK", "DO", "DZ", "EC", "EE", "EG", "ES",
        "FI", "FR", "GB", "GE", "GH", "GR", "GT", "HK", "HN", "HR", "HU", "ID", "IE", "IL", "IN",
        "IQ", "IS", "IT", "JM", "JO", "JP", "KE", "KH", "KR", "KW", "KZ", "LA", "LB", "LI", "LK",
        "LT", "LU", "LV", "LY", "MA", "MD", "ME", "MK", "MT", "MX", "MY", "NG", "NI", "NL", "NO",
        "NP", "NZ", "OM", "PA", "PE", "PG", "PH", "PK", "PL", "PR", "PT", "PY", "QA", "RO", "RS",
        "RU", "SA", "SE", "SG", "SI", "SK", "SN", "SV", "TH", "TN", "TR", "TW", "TZ", "UA", "UG",
        "US", "UY", "VE", "VN", "YE", "ZA", "ZW",
    )

    private val READ_ONLY_ENDPOINTS: Set<String> = setOf(
        "browse", "search", "next", "player",
        "reel/reel_item_watch", "reel/reel_watch_sequence", "navigation/resolve_url",
    )

    /** Resolves a YouTube-supported `gl` region code, falling back to `US` when unsupported (e.g. `CN`). */
    fun resolveRegion(configured: String, deviceCountry: String = java.util.Locale.getDefault().country): String {
        val chosen = configured.trim().uppercase(java.util.Locale.ROOT)
        if (chosen in SUPPORTED_REGIONS) return chosen
        val fallback = deviceCountry.trim().uppercase(java.util.Locale.ROOT)
        if (fallback in SUPPORTED_REGIONS) return fallback
        return "US"
    }

    /** Resolves a YouTube `hl` language tag, preserving `zh-CN` / `zh-TW` on Chinese devices. */
    fun resolveLanguage(configured: String, locale: java.util.Locale = java.util.Locale.getDefault()): String {
        val chosen = configured.trim()
        if (chosen.isNotEmpty()) return chosen
        val lang = locale.language.lowercase(java.util.Locale.ROOT)
        if (lang.isEmpty()) return "en"
        if (lang == "zh") {
            val country = locale.country.uppercase(java.util.Locale.ROOT)
            return if (locale.script.equals("Hant", ignoreCase = true) || country in setOf("TW", "HK", "MO")) "zh-TW" else "zh-CN"
        }
        return lang
    }

    val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val JSON_TYPE = "application/json".toMediaType()

    class ApiException(val status: Int, message: String) : IOException(message)

    /** Posts to youtubei/v1/[endpoint] with the client context added to [body]. */
    suspend fun call(
        endpoint: String,
        client: Client = Client.WEB,
        auth: InnerTubeAuth? = null,
        body: JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        val gl = resolveRegion(region, "")
        return try {
            post(endpoint, client, auth, gl, body)
        } catch (e: ApiException) {
            if (e.status == 400 && gl != "US" && endpoint in READ_ONLY_ENDPOINTS) {
                post(endpoint, client, auth, "US", body)
            } else {
                throw e
            }
        }
    }

    private suspend fun post(
        endpoint: String,
        client: Client,
        auth: InnerTubeAuth?,
        gl: String,
        body: JsonObjectBuilder.() -> Unit,
    ): JsonObject = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", client.clientName)
                    put("clientVersion", client.version)
                    put("hl", language)
                    put("gl", gl)
                }
            }
            body()
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
            .post(payload.toString().toRequestBody(JSON_TYPE))
            .header("User-Agent", client.userAgent)
            .header("X-YouTube-Client-Name", client.id)
            .header("X-YouTube-Client-Version", client.version)
            .header("Origin", ORIGIN)
            .apply {
                when (auth) {
                    is InnerTubeAuth.Bearer -> header("Authorization", "Bearer ${auth.token}")
                    is InnerTubeAuth.Cookies -> {
                        header("Cookie", auth.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                        sapisidHash(auth.cookies)?.let { header("Authorization", it) }
                        header("X-Origin", ORIGIN)
                        header("Referer", "$ORIGIN/")
                        header("X-Goog-AuthUser", "0")
                        header("X-Youtube-Bootstrap-Logged-In", "true")
                        auth.pageId?.takeIf { id -> id.isNotEmpty() && id.length <= 32 && id.all(Char::isDigit) }
                            ?.let { header("X-Goog-PageId", it) }
                    }
                    null -> Unit
                }
            }
            .build()
        Http.client.newCall(req).execute().use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) {
                val msg = runCatching { J.s(json.parseToJsonElement(text), "/error/message") }.getOrNull()
                throw ApiException(r.code, msg ?: "YouTube answered HTTP ${r.code}")
            }
            json.parseToJsonElement(text) as? JsonObject ?: throw IOException("Unexpected YouTube response")
        }
    }

    /** The Authorization header youtube.com sends with signed-in API calls. */
    fun sapisidHash(cookies: Map<String, String>, nowSec: Long = System.currentTimeMillis() / 1000): String? {
        val parts = listOf("SAPISIDHASH" to "SAPISID", "SAPISID1PHASH" to "__Secure-1PAPISID", "SAPISID3PHASH" to "__Secure-3PAPISID")
            .mapNotNull { (scheme, name) ->
                val v = cookies[name]
                    ?: (if (name == "SAPISID") cookies["__Secure-3PAPISID"] ?: cookies["__Secure-1PAPISID"] else null)
                    ?: return@mapNotNull null
                "$scheme ${nowSec}_${sha1("$nowSec $v $ORIGIN")}"
            }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun parse(text: String): JsonElement = json.parseToJsonElement(text)
}
