package eu.kanade.tachiyomi.data.download.manga

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaDownloaderTest {

    @Test
    fun `new chapters start an empty queue`() {
        MangaDownloader.shouldStart(wasEmpty = true, isRunning = false, isHeld = false) shouldBe true
    }

    @Test
    fun `new chapters start a queue that only has failed or waiting ones`() {
        MangaDownloader.shouldStart(wasEmpty = false, isRunning = false, isHeld = false) shouldBe true
    }

    @Test
    fun `new chapters join a queue that is running`() {
        MangaDownloader.shouldStart(wasEmpty = false, isRunning = true, isHeld = false) shouldBe false
    }

    @Test
    fun `new chapters don't resume a queue the user paused`() {
        MangaDownloader.shouldStart(wasEmpty = false, isRunning = false, isHeld = true) shouldBe false
    }
}
