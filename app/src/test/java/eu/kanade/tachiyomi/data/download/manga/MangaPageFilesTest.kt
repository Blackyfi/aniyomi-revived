package eu.kanade.tachiyomi.data.download.manga

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaPageFilesTest {

    @Test
    fun `whole and split pages are saved`() {
        val files = MangaPageFiles(listOf("001.jpg", "002__001.jpg", "002__002.jpg", "003.webp"), pageCount = 3)

        files.saved shouldContainExactly mapOf(1 to "001.jpg", 2 to "002__001.jpg", 3 to "003.webp")
        files.missing.shouldBeEmpty()
        files.stale.shouldBeEmpty()
    }

    @Test
    fun `an interrupted split starts over from the original`() {
        // What's left when the app is closed while it splits page 2
        val files = MangaPageFiles(
            listOf("001__001.jpg", "001__002.jpg", "002.jpg", "002__001.jpg", "002__002.jpg"),
            pageCount = 2,
        )

        files.saved shouldContainExactly mapOf(1 to "001__001.jpg", 2 to "002.jpg")
        files.stale shouldContainExactlyInAnyOrder listOf("002__001.jpg", "002__002.jpg")
        files.missing.shouldBeEmpty()
    }

    @Test
    fun `unfinished files are not pages`() {
        val files = MangaPageFiles(listOf("001.tmp", "002.jpg", "003__002.jpg"), pageCount = 3)

        files.saved shouldContainExactly mapOf(2 to "002.jpg")
        files.stale shouldContainExactlyInAnyOrder listOf("001.tmp", "003__002.jpg")
        files.missing shouldBe listOf(1, 3)
    }

    @Test
    fun `duplicates and pages out of range are stale`() {
        val files = MangaPageFiles(
            listOf("001.jpg", "001.png", "001 (1).jpg", "001__001 (1).jpg", "002.jpg", "0001.jpg"),
            pageCount = 1,
        )

        files.saved shouldContainExactly mapOf(1 to "001.jpg")
        files.stale shouldContainExactlyInAnyOrder
            listOf("001.png", "001 (1).jpg", "001__001 (1).jpg", "002.jpg", "0001.jpg")
        files.missing.shouldBeEmpty()
    }

    @Test
    fun `other files of a chapter are kept`() {
        val files = MangaPageFiles(listOf("001.jpg", "ComicInfo.xml", ".nomedia"), pageCount = 1)

        files.stale.shouldBeEmpty()
    }

    @Test
    fun `whole pages, parts and other files are told apart`() {
        val names =
            listOf("001.jpg", "0012.webp", "001__001.jpg", "001.tmp", "001 (1).jpg", "ComicInfo.xml", ".nomedia")

        names.filter(MangaPageFiles::isPage) shouldBe listOf("001.jpg", "0012.webp", "001__001.jpg")
        names.filter(MangaPageFiles::isSplit) shouldBe listOf("001__001.jpg")
    }

    @Test
    fun `page names have three digits or more`() {
        MangaPageFiles.pageName(pageNumber = 7, pageCount = 20) shouldBe "007"
        MangaPageFiles.pageName(pageNumber = 7, pageCount = 1000) shouldBe "0007"

        MangaPageFiles(listOf("0007.jpg"), pageCount = 1000).saved shouldContainExactly mapOf(7 to "0007.jpg")
    }
}
