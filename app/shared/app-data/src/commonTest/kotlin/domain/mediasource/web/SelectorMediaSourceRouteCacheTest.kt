/*
 * Copyright (C) 2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.mediasource.web

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.him188.ani.app.data.persistent.database.dao.WebSearchSessionCacheEntity
import me.him188.ani.app.domain.mediasource.jsonapi.JsonApiChannelFormatDeclared
import me.him188.ani.app.domain.mediasource.jsonapi.JsonApiDeclaredChannel
import me.him188.ani.app.domain.mediasource.jsonapi.SampleSite
import me.him188.ani.app.domain.mediasource.jsonapi.createTestJsonApiMediaSource
import me.him188.ani.app.domain.mediasource.jsonapi.respondJson
import me.him188.ani.app.domain.mediasource.web.format.SelectorChannelFormatIndexGrouped
import me.him188.ani.app.domain.mediasource.web.format.SelectorSubjectFormatA
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.source.MediaFetchRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class SelectorMediaSourceRouteCacheTest {
    private val selectorConfig = SelectorSearchConfig(
        searchUrl = "https://example.com/search?wd={keyword}",
        rawBaseUrl = "https://example.com",
        requestInterval = Duration.ZERO,
        searchCacheTtl = 1.hours,
        subjectFormatId = SelectorSubjectFormatA.id,
        selectorSubjectFormatA = SelectorSubjectFormatA.Config(selectLists = ".result a"),
        channelFormatId = SelectorChannelFormatIndexGrouped.id,
        selectorChannelFormatFlattened = SelectorChannelFormatIndexGrouped.Config(
            selectChannelNames = ".tabs a",
            matchChannelName = "^(?<ch>.+?)(?:\\s*\\d+)?$",
            selectEpisodeLists = ".lists .group",
            selectEpisodesFromList = "a",
            matchEpisodeSortFromName = "第(?<ep>\\d+)集",
        ),
    )

    private fun request(episode: Int = 1) = MediaFetchRequest(
        subjectId = "515759",
        episodeId = episode.toString(),
        subjectNames = listOf(SampleSite.SUBJECT_NAME),
        episodeSort = EpisodeSort(episode),
        episodeName = "",
    )

    private fun selectorEngine(htmlSubject: String, onRequest: () -> Unit = {}) = MockEngine { req ->
        onRequest()
        when (req.url.encodedPath) {
            "/search" -> respond(
                """<div class="result"><a href="/subject/1.html">${SampleSite.SUBJECT_NAME}</a></div>""",
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
            )

            "/subject/1.html" -> respond(
                htmlSubject,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
            )

            else -> respondError(HttpStatusCode.NotFound)
        }
    }

    @Test
    fun `selector cache preserves webRoute for unique channels and drops it for overwritten ambiguous channels`() = runTest {
        val dao = InMemoryWebSearchSessionCacheDao()
        var requests = 0
        val html = """
            <div class="tabs"><a>主线1</a><a>主线2</a><a>备用</a></div>
            <div class="lists">
              <div class="group"><a href="/play/dup-a/1">第1集</a></div>
              <div class="group"><a href="/play/dup-b/1">第1集</a></div>
              <div class="group"><a href="/play/ok/1">第1集</a></div>
            </div>
        """.trimIndent()
        val source = createTestSelectorMediaSource(
            selectorConfig,
            selectorEngine(html) { requests++ },
            cacheDao = dao,
            cacheTtl = 1.hours,
        )

        val online = source.fetch(request()).results.toList().map { it.media }
        val onlineRequests = requests
        assertTrue(onlineRequests > 0)
        val onlineDup = online.filter { it.properties.alliance == "主线" }
        assertEquals(2, onlineDup.size)
        onlineDup.forEach { assertNull(it.properties.webRoute) }
        assertNotNull(online.single { it.properties.alliance == "备用" }.properties.webRoute)

        // SQLite UNIQUE REPLACE collapses both "主线" episode 1 rows into one row, preserving hasReliableChannelIdentity = false.
        assertEquals(2, dao.rows.size)
        val cachedDupRow = dao.rows.single { it.channel == "主线" }
        assertEquals(false, cachedDupRow.hasReliableChannelIdentity)
        assertEquals(true, dao.rows.single { it.channel == "备用" }.hasReliableChannelIdentity)

        val cached = source.fetch(request()).results.toList().map { it.media }
        assertEquals(onlineRequests, requests)
        assertNull(cached.single { it.properties.alliance == "主线" }.properties.webRoute)
        assertNotNull(cached.single { it.properties.alliance == "备用" }.properties.webRoute)
    }

    @Test
    fun `selector legacy cache row without reliability flag degrades to null webRoute until researched`() = runTest {
        val dao = InMemoryWebSearchSessionCacheDao()
        val now = 1_000_000_000_000L
        dao.rows += WebSearchSessionCacheEntity(
            id = 1L,
            requesterSubjectId = 515759,
            mediaSourceId = "test-source",
            subjectName = SampleSite.SUBJECT_NAME,
            subjectPageName = SampleSite.SUBJECT_NAME,
            subjectInternalId = "1",
            subjectUrl = "https://example.com/subject/1.html",
            subjectPartialUrl = "/subject/1.html",
            channel = "备用",
            episodeName = "第1集",
            episodeSortOrEp = EpisodeSort(1),
            playUrl = "https://example.com/play/ok/1",
            cachedAt = now - 1_000,
            expiresAt = now + 3_600_000_000_000L,
            hasReliableChannelIdentity = false,
        )
        var requests = 0
        val html = """
            <div class="tabs"><a>备用</a></div>
            <div class="lists"><div class="group"><a href="/play/ok/1">第1集</a></div></div>
        """.trimIndent()
        val source = createTestSelectorMediaSource(
            selectorConfig,
            selectorEngine(html) { requests++ },
            cacheDao = dao,
            cacheTtl = 1.hours,
        )

        val cached = source.fetch(request()).results.toList().map { it.media }
        assertEquals(0, requests)
        assertEquals(1, cached.size)
        assertNull(cached.single().properties.webRoute)

        dao.deleteByRequestedSubject(515759)
        val refreshed = source.fetch(request()).results.toList().map { it.media }
        assertTrue(requests > 0)
        assertNotNull(refreshed.single().properties.webRoute)
    }

    @Test
    fun `json api cache preserves webRoute for unique channels and drops it for colliding or legacy rows`() = runTest {
        val dao = InMemoryWebSearchSessionCacheDao()
        var requests = 0
        val collidingConfig = SampleSite.config.copy(
            requestInterval = Duration.ZERO,
            searchCacheTtl = 1.hours,
            subject = SampleSite.config.subject.copy(
                channelFormatDeclared = JsonApiChannelFormatDeclared.Config(
                    listOf(
                        JsonApiDeclaredChannel("线路A", "A"),
                        JsonApiDeclaredChannel(" 线路 A ", "A2"),
                        JsonApiDeclaredChannel("备用", "C"),
                    ),
                ),
            ),
        )
        val engine = MockEngine { req ->
            requests++
            when {
                req.url.encodedPath.endsWith("/search") -> respondJson(SampleSite.SEARCH_RESPONSE)
                req.url.encodedPath.endsWith("/episodes") -> respondJson(SampleSite.EPISODES_RESPONSE)
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val source = createTestJsonApiMediaSource(
            collidingConfig,
            engine,
            cacheDao = dao,
            cacheTtl = 1.hours,
            getTimeMillis = { testScheduler.currentTime },
        )

        val online = source.fetch(request()).results.toList().map { it.media }
        val onlineRequests = requests
        assertTrue(onlineRequests > 0)
        assertNull(online.single { it.properties.alliance == "线路A" }.properties.webRoute)
        assertNull(online.single { it.properties.alliance == " 线路 A " }.properties.webRoute)
        assertNotNull(online.single { it.properties.alliance == "备用" }.properties.webRoute)

        val cached = source.fetch(request()).results.toList().map { it.media }
        assertEquals(onlineRequests, requests)
        assertNull(cached.single { it.properties.alliance == "线路A" }.properties.webRoute)
        assertNull(cached.single { it.properties.alliance == " 线路 A " }.properties.webRoute)
        assertNotNull(cached.single { it.properties.alliance == "备用" }.properties.webRoute)

        // Flip reliability to false to simulate a pre-v34 row for 备用.
        dao.rows.replaceAll { it.copy(hasReliableChannelIdentity = false) }
        val legacyCached = source.fetch(request()).results.toList().map { it.media }
        assertEquals(onlineRequests, requests)
        assertNull(legacyCached.single { it.properties.alliance == "备用" }.properties.webRoute)
    }
}
