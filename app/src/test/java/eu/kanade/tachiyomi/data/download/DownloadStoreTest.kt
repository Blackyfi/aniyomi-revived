package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadStore
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadStore
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager

class DownloadStoreTest {

    private val files = mutableMapOf<String, FakePreferences>()

    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } answers { files.getOrPut(firstArg()) { FakePreferences() } }
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** The file that versions before the split used for both queues. */
    private val sharedFile = context.getSharedPreferences("active_downloads", 0) as FakePreferences

    private fun mangaStore() = MangaDownloadStore(
        context = context,
        sourceManager = mockk<MangaSourceManager> { every { this@mockk.get(any()) } returns mockk<HttpSource>() },
        json = json,
        getManga = mockk<GetManga> {
            coEvery { await(any<Long>()) } answers { Manga.create().copy(id = firstArg()) }
        },
        // Chapters over 100 don't exist anymore
        getChapter = mockk<GetChapter> {
            coEvery { await(any<Long>()) } answers {
                Chapter.create().copy(id = firstArg()).takeIf { it.id <= 100 }
            }
        },
    )

    private fun animeStore() = AnimeDownloadStore(
        context = context,
        sourceManager = mockk<AnimeSourceManager> { every { this@mockk.get(any()) } returns mockk<AnimeHttpSource>() },
        json = json,
        getAnime = mockk<GetAnime> {
            coEvery { await(any<Long>()) } answers { Anime.create().copy(id = firstArg()) }
        },
        getEpisode = mockk<GetEpisode> {
            coEvery { await(any<Long>()) } answers { Episode.create().copy(id = firstArg()) }
        },
    )

    private fun MangaDownloadStore.restoredIds() = restore().map { it.chapter.id }

    private fun AnimeDownloadStore.restoredIds() = restore().map { it.episode.id }

    private fun saveOldQueues() {
        sharedFile.entries += mapOf(
            "1" to """{"mangaId":9,"chapterId":1,"order":1}""",
            "2" to """{"mangaId":9,"chapterId":2,"order":0,"sourceKey":"key"}""",
            "3" to """{"animeId":8,"episodeId":3,"order":1}""",
            "4" to """{"animeId":8,"episodeId":4,"order":0}""",
        )
    }

    @Test
    fun `queues saved in the shared file are both restored`() {
        saveOldQueues()

        val mangas = mangaStore().restore()
        mangas.map { it.chapter.id } shouldContainExactly listOf(2L, 1L)
        mangas.first().sourceKey shouldBe "key"
        animeStore().restoredIds() shouldContainExactly listOf(4L, 3L)
    }

    @Test
    fun `the order in which the queues are restored doesn't matter`() {
        saveOldQueues()

        animeStore().restoredIds() shouldContainExactly listOf(4L, 3L)
        mangaStore().restoredIds() shouldContainExactly listOf(2L, 1L)
    }

    @Test
    fun `the manga queue is still saved when the app is closed right after restoring it`() {
        saveOldQueues()

        mangaStore().restore()
        mangaStore().restoredIds() shouldContainExactly listOf(2L, 1L)
    }

    @Test
    fun `chapters that don't exist anymore are forgotten`() {
        sharedFile.entries["101"] = """{"mangaId":9,"chapterId":101,"order":0}"""

        mangaStore().restoredIds() shouldContainExactly emptyList()
        sharedFile.entries.keys shouldBe emptySet()
    }

    @Test
    fun `an anime and a manga download with the same id don't replace each other`() {
        saveOldQueues()
        val mangas = mangaStore().restore()
        val animes = animeStore().restore()
        val anime = animes.first().let { it.copy(episode = it.episode.copy(id = 1)) }

        mangaStore().addAll(mangas)
        animeStore().addAll(listOf(anime))

        mangaStore().restoredIds() shouldContainExactly listOf(2L, 1L)
        animeStore().restoredIds() shouldContainExactly listOf(1L)
    }

    @Test
    fun `clearing a queue leaves the other one alone`() {
        saveOldQueues()

        mangaStore().clear()
        mangaStore().restoredIds() shouldContainExactly emptyList()
        val animes = animeStore().restore()
        animes.map { it.episode.id } shouldContainExactly listOf(4L, 3L)

        saveOldQueues()
        animeStore().clear()
        mangaStore().restoredIds() shouldContainExactly listOf(2L, 1L)
    }

    private class FakePreferences : SharedPreferences, SharedPreferences.Editor {

        val entries = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = entries.toMap()
        override fun contains(key: String) = key in entries
        override fun edit() = this

        override fun putString(key: String, value: String?) = apply { entries[key] = value }
        override fun remove(key: String) = apply { entries.remove(key) }
        override fun clear() = apply { entries.clear() }
        override fun commit() = true
        override fun apply() = Unit

        override fun getString(key: String, defValue: String?) = throw UnsupportedOperationException()
        override fun getStringSet(key: String, defValues: Set<String>?) = throw UnsupportedOperationException()
        override fun getInt(key: String, defValue: Int) = throw UnsupportedOperationException()
        override fun getLong(key: String, defValue: Long) = throw UnsupportedOperationException()
        override fun getFloat(key: String, defValue: Float) = throw UnsupportedOperationException()
        override fun getBoolean(key: String, defValue: Boolean) = throw UnsupportedOperationException()
        override fun putStringSet(key: String, values: Set<String>?) = throw UnsupportedOperationException()
        override fun putInt(key: String, value: Int) = throw UnsupportedOperationException()
        override fun putLong(key: String, value: Long) = throw UnsupportedOperationException()
        override fun putFloat(key: String, value: Float) = throw UnsupportedOperationException()
        override fun putBoolean(key: String, value: Boolean) = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = throw UnsupportedOperationException()
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = throw UnsupportedOperationException()
    }
}
