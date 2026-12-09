package com.streamtube.app

import androidx.test.core.app.ApplicationProvider
import com.streamtube.app.data.HomeFeedCache
import com.streamtube.app.data.LibraryRepository
import com.streamtube.app.data.PersonalFeed
import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.account.MemorySecureStore
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.db.SearchQuery
import com.streamtube.app.data.model.VideoItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random

/** Account history import and the personal Home feed built from it. */
@RunWith(RobolectricTestRunner::class)
class AccountSyncTest {
    private val context get() = ApplicationProvider.getApplicationContext<StreamTubeApp>()
    private lateinit var db: AppDatabase
    private lateinit var lib: LibraryRepository

    @Before fun setUp() {
        db = AppDatabase.build(context, inMemory = true)
        val settings = context.container.settings
        val end = System.currentTimeMillis() + 10_000
        while (settings.current.sbUserId.isBlank() && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
        lib = LibraryRepository(db, settings)
    }

    @After fun tearDown() = db.close()

    private fun v(id: String) = VideoItem(id = id, title = "Video $id", channelName = "Ch", channelUrl = "https://www.youtube.com/channel/UC$id")

    @Test fun importedHistoryKeepsYouTubeOrderAndLocalProgress() = runBlocking {
        lib.recordWatch(v("local1"))
        db.history().setPosition("local1", 5000)
        val added = lib.importHistory(listOf(v("new1"), v("local1"), v("old1"), v("old2")))
        assertEquals(3, added)
        val order = db.history().recent(10).map { it.videoId }
        assertEquals(listOf("local1", "new1", "old1", "old2"), order)
        assertEquals(5000L, db.history().get("local1")!!.positionMs)
        assertEquals(0, lib.importHistory(listOf(v("new1"))))
    }

    @Test fun importedSearchesSkipDuplicatesAndStayBelowLocalOnes() = runBlocking {
        db.misc().addSearch(SearchQuery("lofi beats"))
        val added = lib.importSearches(listOf("Lofi Beats", "rust tutorial", "  ", "cats"))
        assertEquals(2, added)
        assertEquals(listOf("lofi beats", "rust tutorial", "cats"), db.misc().recentSearches(10).map { it.query })
    }

    @Test fun parsesSuggestQueriesAnswers() {
        val answer = """window.google.ac.h(["",[["minecraft",0,[512]],["lofi",0]],{"k":1}])"""
        assertEquals(listOf("minecraft", "lofi"), AccountRepository.parseSuggestions(answer))
        assertEquals(emptyList<String>(), AccountRepository.parseSuggestions("garbage"))
    }

    @Test fun homeFollowsLatestWatchAndSkipsWatchedVideos() = runBlocking {
        lib.recordWatch(v("older"))
        Thread.sleep(5)
        lib.recordWatch(v("latest"))
        val related = mapOf(
            "latest" to listOf(v("r1"), v("older"), v("r2")),
            "older" to listOf(v("o1"), v("r1")),
            "r1" to listOf(v("deep1")),
            "r2" to listOf(v("deep2")),
            "o1" to listOf(v("deep3")),
        )
        val feed = PersonalFeed(
            db, AccountRepository(MemorySecureStore()),
            related = { related[it].orEmpty() }, search = { emptyList() }, random = Random(1),
        )
        val first = feed.first().map { (it as VideoItem).id }
        assertEquals("r1", first.first())
        assertFalse("watched videos are not recommended", "older" in first || "latest" in first)
        assertEquals(first.size, first.toSet().size)
        assertEquals("latest", feed.builtFrom)
        assertTrue(feed.hasMore)
        val next = feed.next().map { (it as VideoItem).id }
        assertTrue(next.isNotEmpty() && next.none { it in first })
    }

    @Test fun homeFeedCacheRoundTripAndInvalidation() = runBlocking {
        val dir = Files.createTempDirectory("home-feed-cache-test").toFile()
        try {
            val items = (1..45).map { v("id$it") }
            val now = 1_700_000_000_000L
            HomeFeedCache.save(dir, "recommended:local:US:en", items, nowMs = now)

            val loaded = HomeFeedCache.load(dir, "recommended:local:US:en", nowMs = now + 60_000L)
            assertEquals(40, loaded.size)
            assertEquals("id1", loaded.first().id)
            assertEquals("id40", loaded.last().id)

            // Different source (e.g. switched account / region / homeFeed mode) must miss cache.
            assertTrue(HomeFeedCache.load(dir, "recommended:acct:US:en", nowMs = now + 60_000L).isEmpty())

            // Expired cache must miss.
            assertTrue(
                HomeFeedCache.load(dir, "recommended:local:US:en", nowMs = now + HomeFeedCache.MAX_AGE_MS + 1L).isEmpty(),
            )

            // Clear removes cached file.
            HomeFeedCache.clear(dir)
            assertTrue(HomeFeedCache.load(dir, "recommended:local:US:en", nowMs = now + 60_000L).isEmpty())

            // Corrupt JSON fails gracefully to emptyList.
            File(dir, "home_feed_cache_v1.json").writeText("{not valid json")
            assertTrue(HomeFeedCache.load(dir, "recommended:local:US:en", nowMs = now + 60_000L).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun personalFeedDefersSearchOnFirstPageAndSurvivesSlowSourceTimeout() = runBlocking {
        lib.recordWatch(v("fast_seed"))
        Thread.sleep(5)
        lib.recordWatch(v("slow_seed"))
        db.misc().addSearch(SearchQuery("rust"))

        val searched = mutableListOf<String>()
        val feed = PersonalFeed(
            db, AccountRepository(MemorySecureStore()),
            related = { id ->
                if (id == "slow_seed") {
                    delay(10_000L)
                    listOf(v("too_late"))
                } else {
                    listOf(v("fast1"), v("fast2"))
                }
            },
            search = { q ->
                searched += q
                listOf(v("search1"))
            },
            random = Random(1),
            firstPageTimeoutMs = 150L,
            nextPageTimeoutMs = 200L,
        )

        val t0 = System.currentTimeMillis()
        val first = feed.first().map { (it as VideoItem).id }
        val elapsed = System.currentTimeMillis() - t0

        assertTrue("slow source should be cut off by soft timeout, elapsed=${elapsed}ms", elapsed < 2_500L)
        assertEquals(listOf("fast1", "fast2"), first)
        assertTrue("search queries should be deferred off page 1 when watch seeds exist", searched.isEmpty())

        val next = feed.next().map { (it as VideoItem).id }
        assertEquals(listOf("rust"), searched)
        assertTrue("deferred search results should appear on page 2", "search1" in next)
    }
}
