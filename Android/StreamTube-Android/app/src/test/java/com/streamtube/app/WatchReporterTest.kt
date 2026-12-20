package com.streamtube.app

import com.streamtube.app.data.account.Tracking
import com.streamtube.app.data.innertube.AuthenticatedStreamExtractor
import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.innertube.WebViewJsChallengeSolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watch history pings: URLs only to YouTube, fields replaced not repeated, stretches after a seek. */
class WatchReporterTest {
    @Test fun statsUrls() {
        assertEquals(
            "https://www.youtube.com/api/stats/watchtime?docid=a&cmt=1.5&ver=2",
            Tracking.statsUrl("https://www.youtube.com/api/stats/watchtime?docid=a&cmt=0", listOf("cmt" to "1.5", "ver" to "2")),
        )
        assertEquals("https://www.youtube.com/api/stats/playback?x=1", Tracking.www("https://s.youtube.com/api/stats/playback?x=1"))
        assertTrue(Tracking.isYouTube("https://www.youtube.com/api/stats/x") && Tracking.isYouTube("https://youtube.com/x"))
        assertFalse(Tracking.isYouTube("https://evil.com/?youtube.com"))
        assertFalse(Tracking.isYouTube("http://www.youtube.com/"))
        assertFalse(Tracking.isYouTube("https://youtube.com.evil.com/"))
    }

    @Test fun nonce() {
        val a = Tracking.cpn()
        assertTrue(a, a.length == 16 && a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertNotEquals(a, Tracking.cpn())
    }

    @Test fun watchtimeStretches() {
        val f = Tracking.watchtimeFields(Tracking.Report(cmt = 30.0, st = 20.0, playing = true, rt = 12.4)).toMap()
        assertEquals("20.000", f["st"]); assertEquals("30.000", f["et"]); assertEquals("playing", f["state"]); assertEquals("12", f["rtn"])
        assertFalse(f.containsKey("final"))
        // A jump back, or far ahead, starts a new stretch where playback is now.
        assertEquals("5.000", Tracking.watchtimeFields(Tracking.Report(cmt = 5.0, st = 20.0, playing = false, rt = 0.2)).toMap()["st"])
        assertEquals("500.000", Tracking.watchtimeFields(Tracking.Report(cmt = 500.0, st = 20.0, playing = true, rt = 30.0)).toMap()["st"])
        val last = Tracking.watchtimeFields(Tracking.Report(cmt = 40.0, st = 30.0, playing = false, rt = 50.0, last = true)).toMap()
        assertEquals("1", last["final"]); assertEquals("paused", last["state"])
    }

    @Test fun extractsWebClientVersionAndSts() {
        val html = """{"INNERTUBE_CONTEXT_CLIENT_NAME":1,"INNERTUBE_CLIENT_VERSION":"2.20261201.05.00","hl":"en"}"""
        assertEquals("2.20261201.05.00", Tracking.extractWebClientVersion(html))
        assertEquals(null, Tracking.extractWebClientVersion("""{"INNERTUBE_CLIENT_VERSION":"bad/ver"}"""))

        assertEquals(20425L, Tracking.extractSts("""var a={signatureTimestamp:20425,foo:1};"""))
        assertEquals(19876L, Tracking.extractSts("""sts:19876,"""))
        assertEquals(null, Tracking.extractSts("""no timestamp here"""))
    }

    @Test fun webAndTvClientParamsMatchDesktop() {
        val web = Tracking.clientParams(Tracking.Mode.WEB, "2.20261201.05.00").toMap()
        assertEquals("WEB", web["c"])
        assertEquals("2.20261201.05.00", web["cver"])
        assertEquals("DESKTOP", web["cplatform"])
        assertEquals("Chrome", web["cbr"])

        val tv = Tracking.clientParams(Tracking.Mode.TV, Tracking.TV5_VERSION).toMap()
        assertEquals("TVHTML5", tv["c"])
        assertEquals(Tracking.TV5_VERSION, tv["cver"])
        assertEquals("TV", tv["cplatform"])
        assertEquals("Tizen", tv["cos"])
    }

    @Test fun authenticatedStreamFallbackDetectsBotAndAgeErrors() {
        assertTrue(AuthenticatedStreamExtractor.isBotCheckError(Exception("Sign in to confirm you're not a bot")))
        assertTrue(AuthenticatedStreamExtractor.isBotCheckError(Exception("LOGIN_REQUIRED: please sign in")))
        assertTrue(AuthenticatedStreamExtractor.shouldFallback(Exception("Sign in to verify your age")))
        assertFalse(AuthenticatedStreamExtractor.shouldFallback(Exception("Got error LIVE_STREAM_OFFLINE: This live event will begin in 47 minutes.")))
        assertFalse(AuthenticatedStreamExtractor.shouldFallback(Exception("The uploader has not made this video available in your country")))
        assertFalse(AuthenticatedStreamExtractor.isBotCheckError(Exception("Video unavailable")))
        assertFalse(AuthenticatedStreamExtractor.shouldFallback(Exception("Socket timeout")))
        assertTrue(AuthenticatedStreamExtractor.hasNParam("https://rr1.googlevideo.com/videoplayback?expire=1&n=abc"))
        assertFalse(AuthenticatedStreamExtractor.hasNParam("https://rr1.googlevideo.com/videoplayback?expire=1&mn=abc"))
    }

    @Test fun authenticatedStreamParsesFormatsCipherAndStoryboards() {
        val q = AuthenticatedStreamExtractor.parseQueryParams("s=abc%3D123&sp=sig&url=https%3A%2F%2Fexample.com%2Fv%3Fa%3D1")
        assertEquals("abc=123", q["s"])
        assertEquals("sig", q["sp"])
        assertEquals("https://example.com/v?a=1", q["url"])

        val (mime, codec) = AuthenticatedStreamExtractor.parseMimeAndCodec("""video/mp4; codecs="avc1.640028"""")
        assertEquals("video/mp4", mime)
        assertEquals("avc1.640028", codec)

        val playerJson = InnerTube.parse(
            """
            {
              "videoDetails": {
                "videoId": "dQw4w9WgXcQ",
                "title": "Test Video",
                "author": "Test Channel",
                "channelId": "UC1234567890",
                "lengthSeconds": "212",
                "viewCount": "1000",
                "shortDescription": "Desc"
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 137,
                    "url": "https://rr1.googlevideo.com/videoplayback?v=1",
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "bitrate": 2500000,
                    "width": 1920,
                    "height": 1080,
                    "fps": 30,
                    "qualityLabel": "1080p",
                    "initRange": {"start": "0", "end": "740"},
                    "indexRange": {"start": "741", "end": "1200"}
                  },
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?a=1",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 130000,
                    "audioSampleRate": "48000",
                    "audioChannels": 2,
                    "audioTrack": {"id": "en.4", "displayName": "English original", "audioIsDefault": true},
                    "initRange": {"start": "0", "end": "300"},
                    "indexRange": {"start": "301", "end": "900"}
                  }
                ]
              },
              "storyboards": {
                "playerStoryboardSpecRenderer": {
                  "spec": "https://i.ytimg.com/sb/dQw4w9WgXcQ/storyboard3_L${'$'}L/${'$'}N.jpg?sqp=abc|160#90#20#5#5#2000#M${'$'}M#rs123"
                }
              }
            }
            """.trimIndent()
        )
        val details = AuthenticatedStreamExtractor.buildVideoDetails("dQw4w9WgXcQ", playerJson, null) { f ->
            (f as? kotlinx.serialization.json.JsonObject)?.get("url")?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
        }
        assertEquals("Test Video", details.title)
        assertEquals(1, details.videoStreams.size)
        assertEquals(1080, details.videoStreams[0].height)
        assertTrue(details.videoStreams[0].hasIndex)
        assertEquals(1, details.audioStreams.size)
        assertEquals("en", details.audioStreams[0].language)
        assertTrue(details.audioStreams[0].isOriginalAudio)
        assertEquals(1, details.storyboards.size)
        assertEquals(
            "https://i.ytimg.com/sb/dQw4w9WgXcQ/storyboard3_L0/M0.jpg?sqp=abc&sigh=rs123",
            details.storyboards[0].urls[0],
        )
    }

    @Test fun ejsSolverHelpersParsePlayerRequestsResponsesAndRewriteUrls() {
        assertEquals(
            "32ecd6ef",
            WebViewJsChallengeSolver.extractPlayerId("""var scriptUrl = 'https:\/\/www.youtube.com\/s\/player\/32ecd6ef\/www-widgetapi.js';"""),
        )
        assertEquals(null, WebViewJsChallengeSolver.extractPlayerId("no player here"))
        assertEquals(20802L, WebViewJsChallengeSolver.extractSignatureTimestamp("foo={signatureTimestamp:20802,bar:1}"))
        assertEquals(20803L, WebViewJsChallengeSolver.extractSignatureTimestamp("signatureTimestamp=20803&x=1"))

        val reqJson = WebViewJsChallengeSolver.buildRequestsJson(listOf("n_raw"), listOf("sig_raw"))
        assertTrue(reqJson.contains(""""type":"n""""))
        assertTrue(reqJson.contains(""""type":"sig""""))

        val respJson = """
            {
              "type": "result",
              "responses": [
                {"type": "result", "data": {"n_raw": "n_solved"}},
                {"type": "result", "data": {"sig_raw": "sig_solved"}}
              ]
            }
        """.trimIndent()
        val solved = WebViewJsChallengeSolver.parseSolverResponse(respJson, listOf("n_raw"), listOf("sig_raw"))
        assertEquals("n_solved", solved.n["n_raw"])
        assertEquals("sig_solved", solved.sig["sig_raw"])

        val formatJson = InnerTube.parse(
            """{"itag":137,"signatureCipher":"s=sig_raw&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fexpire%3D1%26n%3Dn_raw"}"""
        )
        val challenge = AuthenticatedStreamExtractor.extractFormatChallenge(formatJson)!!
        assertEquals("n_raw", challenge.nChallenge)
        assertEquals("sig_raw", challenge.sigChallenge)
        assertEquals("sig", challenge.sigParam)

        val unlocked = AuthenticatedStreamExtractor.applySolvedChallenges(listOf(challenge), solved)[formatJson]!!
        assertEquals("n_solved", WebViewJsChallengeSolver.extractQueryParam(unlocked, "n"))
        assertEquals("sig_solved", WebViewJsChallengeSolver.extractQueryParam(unlocked, "sig"))
        assertEquals("1", WebViewJsChallengeSolver.extractQueryParam(unlocked, "expire"))
    }

    @Test fun tvPlayerOmittedMetadataIsFilledFromWebNextIncludingRelatedLockups() {
        val tvPlayer = InnerTube.parse(
            """
            {
              "videoDetails": {
                "videoId": "NcAsvehAMg8",
                "lengthSeconds": "1530",
                "channelId": "UC_tvbs_123"
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 137,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=137",
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "bitrate": 2400000, "width": 1920, "height": 1080, "fps": 30,
                    "initRange": {"start": "0", "end": "700"},
                    "indexRange": {"start": "701", "end": "2000"}
                  },
                  {
                    "itag": 251,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 128000,
                    "initRange": {"start": "0", "end": "300"},
                    "indexRange": {"start": "301", "end": "900"}
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val webNext = InnerTube.parse(
            """
            {
              "contents": {
                "twoColumnWatchNextResults": {
                  "results": {
                    "results": {
                      "contents": [
                        {
                          "videoPrimaryInfoRenderer": {
                            "title": { "runs": [{ "text": "【完整版中集】TVBS 戰情室" }] },
                            "viewCount": { "videoViewCountRenderer": { "viewCount": { "simpleText": "4,322 views" } } }
                          }
                        },
                        {
                          "videoSecondaryInfoRenderer": {
                            "owner": {
                              "videoOwnerRenderer": {
                                "title": { "runs": [{ "text": "TVBS Situation Room" }] },
                                "thumbnail": { "thumbnails": [{ "url": "https://yt3.ggpht.com/avatar=s176", "width": 176, "height": 176 }] },
                                "subscriberCountText": { "simpleText": "1.2M subscribers" }
                              }
                            },
                            "attributedDescription": { "content": "TVBS full description line" }
                          }
                        }
                      ]
                    }
                  },
                  "secondaryResults": {
                    "secondaryResults": {
                      "results": [
                        {
                          "lockupViewModel": {
                            "contentId": "MxQI0KE4oNo",
                            "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                            "metadata": {
                              "lockupMetadataViewModel": {
                                "title": { "content": "【完整版下集】推薦影片" },
                                "metadata": {
                                  "contentMetadataViewModel": {
                                    "metadataRows": [
                                      { "metadataParts": [{ "text": { "content": "TVBS Situation Room" } }] }
                                    ]
                                  }
                                }
                              }
                            }
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()
        ) as kotlinx.serialization.json.JsonObject

        val details = AuthenticatedStreamExtractor.buildVideoDetails("NcAsvehAMg8", tvPlayer, webNext) { f ->
            (f as? kotlinx.serialization.json.JsonObject)?.get("url")?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
        }
        assertEquals("【完整版中集】TVBS 戰情室", details.title)
        assertEquals("TVBS Situation Room", details.channelName)
        assertEquals("https://yt3.ggpht.com/avatar=s176", details.channelAvatar)
        assertEquals("TVBS full description line", details.description)
        assertEquals(4322L, details.viewCount)
        assertEquals(1, details.related.size)
        assertEquals("MxQI0KE4oNo", (details.related[0] as com.streamtube.app.data.model.VideoItem).id)
    }

    @Test fun liveManifestChallengeRewritingAndDetectionWork() {
        val url = "https://manifest.googlevideo.com/api/manifest/dash/expire/1/n/raw_n/s/raw_sig/playlist/index.mpd"
        assertTrue(AuthenticatedStreamExtractor.isManifestUrl(url))
        assertFalse(AuthenticatedStreamExtractor.isManifestUrl("https://rr1.googlevideo.com/videoplayback?itag=137"))

        val mc = AuthenticatedStreamExtractor.extractManifestChallenge(url)
        assertEquals("raw_n", mc.pathN)
        assertEquals("s", mc.pathSigKey)
        assertEquals("raw_sig", mc.pathSig)

        val solved = WebViewJsChallengeSolver.SolvedChallenges(
            n = mapOf("raw_n" to "solved_n"),
            sig = mapOf("raw_sig" to "solved_sig"),
        )
        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/dash/expire/1/n/solved_n/signature/solved_sig/playlist/index.mpd",
            AuthenticatedStreamExtractor.applyManifestChallenge(mc, solved),
        )

        val hlsQuery = "https://manifest.googlevideo.com/api/manifest/hls_variant?n=qn_raw&itag=96"
        val hlsSolved = AuthenticatedStreamExtractor.applyManifestChallenge(
            AuthenticatedStreamExtractor.extractManifestChallenge(hlsQuery),
            WebViewJsChallengeSolver.SolvedChallenges(n = mapOf("qn_raw" to "qn_ok")),
        )
        assertEquals("qn_ok", WebViewJsChallengeSolver.extractQueryParam(hlsSolved!!, "n"))

        // Already-signed `/sig/` and `/signature/` segments must NEVER be fed into EJS sig decryption.
        val signedLive = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/n/raw_n/sig/VALID_SIG_108/playlist/index.m3u8"
        val signedMc = AuthenticatedStreamExtractor.extractManifestChallenge(signedLive)
        assertEquals("raw_n", signedMc.pathN)
        assertEquals(null, signedMc.pathSigKey)
        assertEquals(null, signedMc.pathSig)
        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/n/solved_n/sig/VALID_SIG_108/playlist/index.m3u8",
            AuthenticatedStreamExtractor.applyManifestChallenge(signedMc, solved),
        )
        val alreadySignature = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/signature/VALID_SIG/playlist/index.m3u8"
        assertEquals(null, AuthenticatedStreamExtractor.extractManifestChallenge(alreadySignature).pathSig)
    }

    @Test fun webSignInMergesSubdomainCookiesAndAccepts1PCookies() {
        val merged = com.streamtube.app.ui.screens.account.mergeCookieHeaders(
            "SID=root_sid; __Secure-1PAPISID=p1",
            "__Secure-1PSID=m_sid",
            "SID=www_sid; PREF=1",
        )
        assertEquals("www_sid", merged["SID"])
        assertEquals("p1", merged["__Secure-1PAPISID"])
        assertEquals("m_sid", merged["__Secure-1PSID"])
        assertTrue(com.streamtube.app.data.account.AccountRepository.hasLogin(merged))
        assertFalse(com.streamtube.app.data.account.AccountRepository.hasLogin(mapOf("PREF" to "1")))
    }

    @Test fun webSignInHostAndLandingGuardsRejectMidRedirectUrls() {
        // Pure string/URI checks without android.net.Uri dependency in plain JVM tests:
        // verify cookie merge + hasLogin; Uri-based checks are exercised on Android/Robolectric.
        val withLoginInfo = com.streamtube.app.ui.screens.account.mergeCookieHeaders(
            "LOGIN_INFO=abc; SAPISID=s1; SID=sid1"
        )
        assertTrue(withLoginInfo.containsKey("LOGIN_INFO"))
        assertTrue(com.streamtube.app.data.account.AccountRepository.hasLogin(withLoginInfo))

        assertTrue(com.streamtube.app.ui.screens.account.isYouTubeOopsUrl("https://m.youtube.com/oops"))
        assertTrue(com.streamtube.app.ui.screens.account.isYouTubeOopsUrl("https://www.youtube.com/oops?err=1"))
        assertFalse(com.streamtube.app.ui.screens.account.isYouTubeOopsUrl("https://m.youtube.com/"))
        assertFalse(com.streamtube.app.ui.screens.account.isYouTubeOopsUrl("https://evil.com/oops"))

        val cleanedUa = com.streamtube.app.ui.screens.account.cleanWebViewUserAgent(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/135.0.0.0 Mobile Safari/537.36"
        )
        assertFalse(cleanedUa.contains("; wv"))
        assertFalse(cleanedUa.contains("Version/4.0"))
        assertTrue(cleanedUa.contains("Chrome/135.0.0.0 Mobile Safari/537.36"))
    }

    @Test fun parseCookiesTxtSupportsNetscapeHttpOnlyAndHeaderFallback() {
        val netscape = """
            # Netscape HTTP Cookie File
            .google.com	TRUE	/	TRUE	2147483647	SID	google_sid
            .youtube.com	TRUE	/	TRUE	2147483647	SAPISID	yt_sapisid
            #HttpOnly_.youtube.com	TRUE	/	TRUE	2147483647	__Secure-3PSID	yt_3psid
            www.youtube.com	FALSE	/	TRUE	2147483647	LOGIN_INFO	yt_login
        """.trimIndent()
        val parsed = com.streamtube.app.data.account.AccountRepository.parseCookiesTxt(netscape)
        assertEquals("yt_sapisid", parsed["SAPISID"])
        assertEquals("yt_3psid", parsed["__Secure-3PSID"])
        assertEquals("yt_login", parsed["LOGIN_INFO"])
        assertFalse(parsed.containsKey("SID"))
        assertTrue(com.streamtube.app.data.account.AccountRepository.hasLogin(parsed))

        val headerOnly = "Cookie: SAPISID=h_sapi; SID=h_sid; LOGIN_INFO=h_info"
        val parsedHeader = com.streamtube.app.data.account.AccountRepository.parseCookiesTxt(headerOnly)
        assertEquals("h_sapi", parsedHeader["SAPISID"])
        assertEquals("h_sid", parsedHeader["SID"])
        assertTrue(com.streamtube.app.data.account.AccountRepository.hasLogin(parsedHeader))

        assertTrue(com.streamtube.app.data.account.AccountRepository.parseCookiesTxt("# empty\nnot valid").isEmpty())
    }
}
