package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import aniyomi.util.DataSaver
import aniyomi.util.DataSaver.Companion.getImage
import com.hippo.unifile.UniFile
import eu.kanade.domain.entries.manga.model.getComicInfo
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.saveTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import nl.adaptivity.xmlutil.serialization.XML
import okhttp3.Response
import okio.Throttler
import okio.buffer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.download.service.allocateDownloadSlots
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download. In order to download them, the downloader
 * subscription must be running and the list of chapters must be sent to them by [downloadsRelay].
 *
 * The queue manipulation must be done in one thread (currently the main thread) to avoid unexpected
 * behavior, but it's safe to read it from multiple threads.
 */
class MangaDownloader(
    private val context: Context,
    private val provider: MangaDownloadProvider,
    private val cache: MangaDownloadCache,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val chapterCache: ChapterCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val xml: XML = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getMangaTracks: GetMangaTracks = Injekt.get(),
    // SY -->
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    // SY <--
) {

    /**
     * Store for persisting downloads across restarts.
     */
    private val store = MangaDownloadStore(context)

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<MangaDownload>>(emptyList())
    val queueState = _queueState.asStateFlow()

    /**
     * Notifier for the downloader state and progress.
     */
    private val notifier by lazy { MangaDownloadNotifier(context) }

    /**
     * The throttler used to control the download speed.
     */
    private val throttler = Throttler()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloaderJob: Job? = null

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        get() = downloaderJob?.isActive ?: false

    /**
     * Whether the downloader is paused
     */
    @Volatile
    var isPaused: Boolean = false

    /**
     * Whether the user stopped the queue on purpose, so only they should start it again.
     */
    @Volatile
    private var isHeld = false

    /**
     * Why the whole queue is on hold, e.g. because there's no connection. Null when it isn't.
     */
    private val _holdReason = MutableStateFlow<String?>(null)
    val holdReason = _holdReason.asStateFlow()

    /**
     * Held for as long as a run is writing files.
     */
    private val runMutex = Mutex()

    /**
     * Cancelled downloads whose temporary files are still there.
     */
    private val cancelledDownloads = ConcurrentLinkedQueue<MangaDownload>()

    /**
     * Completes once the queue saved by the previous process is back in [queueState].
     */
    private val queueRestored = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                // The store forgets every entry whose source isn't registered, so restoring before the
                // extensions are in would lose those downloads for good.
                sourceManager.isInitialized.first { it }
                addAllToQueue(store.restore())
            } finally {
                queueRestored.complete(Unit)
            }
        }
    }

    suspend fun awaitQueueRestored() = queueRestored.await()

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return true if the downloader is started, false otherwise.
     */
    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { it.status != MangaDownload.State.DOWNLOADED }
        pending.forEach { if (it.status != MangaDownload.State.QUEUE) it.status = MangaDownload.State.QUEUE }

        isPaused = false
        isHeld = false
        _holdReason.value = null

        launchDownloaderJob()

        return pending.isNotEmpty()
    }

    /**
     * Stops the downloader.
     */
    fun stop(reason: String? = null) {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == MangaDownload.State.DOWNLOADING }
            .forEach { it.fail(reason) }

        _holdReason.value = reason
        if (reason != null) {
            notifier.onWarning(reason)
            return
        }

        isHeld = isPaused && queueState.value.isNotEmpty()
        if (isHeld) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }

        isPaused = false

        MangaDownloadJob.stop(context)
    }

    /**
     * Pauses the downloader
     */
    fun pause() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == MangaDownload.State.DOWNLOADING }
            .forEach { it.status = MangaDownload.State.QUEUE }
        isPaused = true
    }

    /**
     * Removes everything from the queue.
     */
    fun clearQueue() {
        cancelDownloaderJob()

        val downloads = queueState.value
        internalClearQueue()
        deleteTemporaryFiles(downloads)
        notifier.dismissProgress()
    }

    /**
     * Prepares the subscriptions to start downloading.
     */
    private fun launchDownloaderJob() {
        if (isRunning) return

        downloaderJob = scope.launch {
            // Re-evaluate the active set whenever the queue OR the configured slot count changes,
            // so a slot-count change takes effect live without restarting the queue. changes()
            // emits the current value on start; distinctUntilChanged guards against thrash.
            val activeDownloadsFlow = combine(
                queueState,
                downloadPreferences.numberOfDownloads().changes(),
            ) { queue, slots -> queue to slots }
                .transformLatest { (queue, slots) ->
                    while (true) {
                        // Group not-yet-finished downloads by source and pair each group with
                        // its politeness cap: unmetered sources (a self-hosted server) are
                        // uncapped, metered ones prefer to stay at PER_SOURCE_LIMIT so we do not
                        // hammer a single IP. The cap is a preference, not a ceiling -- see
                        // allocateDownloadSlots.
                        val queuesBySource = queue.asSequence()
                            .filter {
                                it.status.value <= MangaDownload.State.DOWNLOADING.value
                            } // Ignore completed downloads, leave them in the queue
                            .groupBy { it.source }
                            .map { (source, downloads) ->
                                val cap = if (source is UnmeteredSource) downloads.size else PER_SOURCE_LIMIT
                                downloads to cap
                            }
                        val activeDownloads = allocateDownloadSlots(queuesBySource, slots)
                        emit(activeDownloads)

                        if (activeDownloads.isEmpty()) break
                        // Suspend until a download enters the ERROR state
                        val activeDownloadsErroredFlow =
                            combine(activeDownloads.map(MangaDownload::statusFlow)) { states ->
                                states.contains(MangaDownload.State.ERROR)
                            }.filter { it }
                        activeDownloadsErroredFlow.first()
                    }
                }.distinctUntilChanged()

            // A cancelled run only ends once its blocking work returns, which would otherwise go on
            // writing to the same files as this one.
            runMutex.withLock {
                deleteCancelledFiles()

                // Use supervisorScope to cancel child jobs when the downloader job is cancelled
                supervisorScope {
                    val downloadJobs = mutableMapOf<MangaDownload, Job>()

                    activeDownloadsFlow.collectLatest { activeDownloads ->
                        val downloadJobsToStop = downloadJobs.filter { it.key !in activeDownloads }
                        downloadJobsToStop.forEach { (download, job) ->
                            job.cancel()
                            downloadJobs.remove(download)
                        }

                        val downloadsToStart = activeDownloads.filter { it !in downloadJobs }
                        downloadsToStart.forEach { download ->
                            downloadJobs[download] = launchDownloadJob(download)
                        }
                    }
                }
            }
        }
    }

    private fun CoroutineScope.launchDownloadJob(download: MangaDownload) = launchIO {
        try {
            downloadChapter(download)
        } catch (e: Throwable) {
            // Unlike a plain CancellationException, a timeout inside of the source is a failure
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, e)

            val reason = with(context) { e.formattedMessage }
            download.fail(reason)
            notifier.onError(reason, download.chapter.name, download.manga.title, download.manga.id)
        }

        // Remove successful download from queue
        if (download.status == MangaDownload.State.DOWNLOADED) {
            removeFromQueue(download)
        }
        if (areAllDownloadsFinished()) {
            stop()
            // Chapters queued just before it stopped have seen it running, so nothing started it for them
            if (!areAllDownloadsFinished()) MangaDownloadJob.start(context)
        }
    }

    /**
     * Destroys the downloader subscriptions.
     */
    private fun cancelDownloaderJob() {
        downloaderJob?.cancel()
        downloaderJob = null
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun queueChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean, sourceKey: String? = null) {
        if (chapters.isEmpty()) return

        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val wasEmpty = queueState.value.isEmpty()
        val chaptersToQueue = chapters.asSequence()
            // Filter out those already downloaded.
            .filter { provider.findChapterDir(it.name, it.scanlator, manga.title, source) == null }
            // Add chapters to queue from the start.
            .sortedByDescending { it.sourceOrder }
            // Filter out those already enqueued.
            .filter { chapter -> queueState.value.none { it.chapter.id == chapter.id } }
            // Create a download for each one, pinned to the source effective at enqueue time.
            .map { MangaDownload(source, manga, it).apply { this.sourceKey = sourceKey } }
            .toList()

        if (chaptersToQueue.isNotEmpty()) {
            addAllToQueue(chaptersToQueue)

            // Start downloader if needed
            if (autoStart && shouldStart(wasEmpty, isRunning, isHeld)) {
                val queuedDownloads = queueState.value.count { it: MangaDownload -> it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(AYMR.strings.download_queue_size_warning),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, MangaLibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
                MangaDownloadJob.start(context)
            }
        }
    }

    /**
     * Eagerly resolves and caches the page list (absolute image URLs) of every queued,
     * not-yet-fetched chapter of [mangaId], pinning their content to the source that is
     * effective right now.
     *
     * Call this BEFORE switching a [eu.kanade.tachiyomi.source.MultiSourceCatalogSource]'s active
     * source: those entries serve pages from whichever upstream is currently effective, so an
     * in-flight switch would otherwise redirect pending downloads to the new source's pages. Once
     * the page list is frozen here, the download holds absolute image URLs and is immune to the
     * switch.
     */
    suspend fun freezeQueuedPageLists(mangaId: Long) {
        val pending = queueState.value.filter {
            it.manga.id == mangaId &&
                it.pages == null &&
                // Strictly below DOWNLOADING: an active download resolves its own page list right
                // now (against the still-effective old source), and writing pages here would race
                // that fetch.
                it.status.value < MangaDownload.State.DOWNLOADING.value
        }
        if (pending.isEmpty()) return
        // Freeze concurrently so this never noticeably delays a source switch, even with a long
        // queue, but bound the fan-out so we don't burst the source being switched away from.
        // supervisorScope isolates per-download failures and still awaits them all.
        val freezeDispatcher = Dispatchers.IO.limitedParallelism(3)
        supervisorScope {
            pending.forEach { download ->
                launch(freezeDispatcher) {
                    try {
                        val pages = download.source.getPageList(download.chapter.toSChapter())
                        if (pages.isNotEmpty()) {
                            // Don't trust index from source (mirrors downloadChapter).
                            val frozenPages = pages.mapIndexed { index, page ->
                                Page(index, page.url, page.imageUrl).also { it.uri = page.uri }
                            }
                            // The download may have started and be using its own list by now.
                            if (download.pages == null) download.pages = frozenPages
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        // Leave pages null so the chapter falls back to a lazy fetch during download.
                        logcat(LogPriority.ERROR, e) { "Failed to freeze page list for ${download.chapter.name}" }
                    }
                }
            }
        }
    }

    /**
     * Downloads a chapter. Throws if it couldn't be downloaded.
     *
     * @param download the chapter to be downloaded.
     */
    private suspend fun downloadChapter(download: MangaDownload) {
        val mangaDir = provider.getMangaDir(download.manga.title, download.source)

        val availSpace = DiskUtil.getAvailableStorageSpace(mangaDir)
        if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
            throw Exception(context.stringResource(AYMR.strings.download_insufficient_space))
        }

        val chapterDirname = provider.getChapterDirName(download.chapter.name, download.chapter.scanlator)
        val tmpDir = mangaDir.createDirectory(chapterDirname + TMP_DIR_SUFFIX) ?: throwSaveError()

        // If the page list already exists, start from the file
        val pageList = download.pages ?: run {
            // Otherwise, pull page list from network and add them to download object
            val pages = download.source.getPageList(download.chapter.toSChapter())

            if (pages.isEmpty()) {
                throw Exception(context.stringResource(MR.strings.page_list_empty_error))
            }
            // Don't trust index from source
            val reIndexedPages = pages.mapIndexed { index, page ->
                Page(
                    index,
                    page.url,
                    page.imageUrl,
                ).also { it.uri = page.uri }
            }
            download.pages = reIndexedPages
            reIndexedPages
        }

        val dataSaver = if (sourcePreferences.dataSaverDownloader().get()) {
            DataSaver(download.source, sourcePreferences)
        } else {
            DataSaver.NoOp
        }

        // Consider we can have downloaded images already, but not the unfinished ones
        val files = tmpDir.listFiles().orEmpty().associateBy { it.name.orEmpty() }
        val pageFiles = MangaPageFiles(files.keys, pageList.size)
        pageFiles.stale.forEach { files[it]?.delete() }
        pageList.filterNot { it.number in pageFiles.saved }.forEach {
            // An earlier attempt may have had it
            it.progress = 0
            it.status = Page.State.QUEUE
        }

        download.status = MangaDownload.State.DOWNLOADING

        // Start downloading images
        // Concurrently do 2 pages at a time. This page-level concurrency is independent of the
        // configurable download-slot count (which governs concurrent chapters/sources).
        var pageError: Throwable? = null
        pageList.asFlow()
            .flatMapMerge(concurrency = 2) { page ->
                flow {
                    val savedFile = pageFiles.saved[page.number]?.let(files::get)
                    emit(getOrDownloadImage(page, download, tmpDir, savedFile, dataSaver))
                }.flowOn(Dispatchers.IO)
            }
            .collect { error ->
                pageError = pageError ?: error
                // Do when page is downloaded.
                notifier.onProgressChange(download)
            }

        // Do after download completes
        checkAllPagesDownloaded(pageList, tmpDir, pageError)

        createComicInfoFile(
            tmpDir,
            download.manga,
            download.chapter,
            download.source,
        )

        // Only rename the directory if it's downloaded
        if (downloadPreferences.saveChaptersAsCBZ().get()) {
            archiveChapter(mangaDir, chapterDirname, tmpDir)
        } else if (!tmpDir.renameTo(chapterDirname)) {
            throwSaveError()
        }
        cache.addChapter(chapterDirname, mangaDir, download.manga)

        DiskUtil.createNoMediaFile(tmpDir, context)

        download.status = MangaDownload.State.DOWNLOADED
    }

    /**
     * Gets the image from the filesystem if it exists or downloads it otherwise.
     *
     * @param page the page to download.
     * @param download the download of the page.
     * @param tmpDir the temporary directory of the download.
     * @param savedFile the file of the page, or its first part, if it's in [tmpDir] already.
     * @return what went wrong, or null if the page is ready.
     */
    private suspend fun getOrDownloadImage(
        page: Page,
        download: MangaDownload,
        tmpDir: UniFile,
        savedFile: UniFile?,
        dataSaver: DataSaver,
    ): Throwable? {
        val filename = MangaPageFiles.pageName(page.number, download.pages!!.size)

        try {
            // If the image is already downloaded, do nothing. Otherwise download from network
            val file = savedFile ?: run {
                // Fetch image URL if necessary
                if (page.imageUrl.isNullOrEmpty()) {
                    page.status = Page.State.LOAD_PAGE
                    page.imageUrl = download.source.getImageUrl(page)
                }
                val imageUrl = page.imageUrl
                if (imageUrl.isNullOrEmpty()) {
                    throw IOException(context.stringResource(AYMR.strings.download_error_no_image_link))
                }

                val cachedFile = if (chapterCache.isImageInCache(imageUrl)) {
                    copyImageFromCache(chapterCache.getImageFile(imageUrl), tmpDir, filename)
                } else {
                    null
                }
                cachedFile ?: downloadImage(page, download.source, tmpDir, filename, dataSaver)
            }

            // When the page is ready, set page path, progress (just in case) and status
            splitTallImageIfNeeded(file, tmpDir, filename)
            page.uri = file.uri
            page.progress = 100
            page.status = Page.State.READY
            return null
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, e) { "Failed to download page ${page.number} of ${download.chapter.name}" }
            // Mark this page as error and allow to download the remaining
            page.progress = 0
            page.status = Page.State.ERROR
            return e
        }
    }

    /**
     * Downloads the image from network to a file in tmpDir.
     *
     * @param page the page to download.
     * @param source the source of the page.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun downloadImage(
        page: Page,
        source: HttpSource,
        tmpDir: UniFile,
        filename: String,
        dataSaver: DataSaver,
    ): UniFile {
        page.status = Page.State.DOWNLOAD_IMAGE
        page.progress = 0
        return flow {
            emit(source.getImage(page, dataSaver).use { saveImage(it, tmpDir, filename) })
        }
            // Retry 3 times, waiting 2, 4 and 8 seconds between attempts.
            .retryWhen { _, attempt ->
                if (attempt < 3) {
                    delay((2L shl attempt.toInt()) * 1000)
                    true
                } else {
                    false
                }
            }
            .flowOn(Dispatchers.IO)
            .first()
    }

    /**
     * Saves the image of a response to a file in tmpDir.
     *
     * @param response the network response of the image.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun saveImage(response: Response, tmpDir: UniFile, filename: String): UniFile {
        val file = tmpDir.createFile("$filename.${MangaPageFiles.TMP_EXTENSION}") ?: throwSaveError()
        try {
            throttler.apply {
                bytesPerSecond(downloadPreferences.downloadSpeedLimit().get().toLong() * 1024)
            }
            // Interrupted when the download is cancelled, so that it doesn't go on until the last byte
            runInterruptible {
                val imageSource = throttler.source(response.body.source()).buffer()
                if (imageSource.exhausted()) {
                    throw IOException(context.stringResource(AYMR.strings.download_error_empty_image))
                }
                imageSource.saveTo(file.openOutputStream())
            }
            if (!file.renameTo("$filename.${getImageExtension(response, file)}")) throwSaveError()
            return file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    /**
     * Copies the image from cache to file in tmpDir.
     *
     * @param cacheFile the file from cache.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     * @return the copy, or null if the cached file isn't a known image.
     */
    private fun copyImageFromCache(cacheFile: File, tmpDir: UniFile, filename: String): UniFile? {
        val extension = ImageUtil.findImageType { cacheFile.inputStream() }?.extension ?: return null
        val tmpFile = tmpDir.createFile("$filename.${MangaPageFiles.TMP_EXTENSION}") ?: throwSaveError()
        cacheFile.inputStream().use { input ->
            tmpFile.openOutputStream().use { output ->
                input.copyTo(output)
            }
        }
        if (!tmpFile.renameTo("$filename.$extension")) throwSaveError()
        cacheFile.delete()
        return tmpFile
    }

    /**
     * Returns the extension of the downloaded image from the network response, or if it's null,
     * analyze the file. If everything fails, assume it's a jpg.
     *
     * @param response the network response of the image.
     * @param file the file where the image is already downloaded.
     */
    private fun getImageExtension(response: Response, file: UniFile): String {
        val mime = response.body.contentType()?.run { if (type == "image") "image/$subtype" else null }
        return ImageUtil.getExtensionFromMimeType(mime) { file.openInputStream() }
    }

    private fun splitTallImageIfNeeded(imageFile: UniFile, tmpDir: UniFile, filename: String) {
        if (!downloadPreferences.splitTallImages().get()) return

        // The parts are put straight in the archive, a file for each of them takes longer than the split itself
        if (downloadPreferences.saveChaptersAsCBZ().get()) return

        // If the original page was previously split, then skip
        if (MangaPageFiles.isSplit(imageFile.name.orEmpty())) return

        try {
            ImageUtil.splitTallImage(tmpDir, imageFile, filename)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to split downloaded image" }
        }
    }

    /**
     * Throws if the download wasn't successful.
     *
     * @param pages the pages of the chapter.
     * @param tmpDir the directory where the download is currently stored.
     * @param pageError what went wrong with the first page that failed, if any.
     */
    private fun checkAllPagesDownloaded(pages: List<Page>, tmpDir: UniFile, pageError: Throwable?) {
        // Ensure that all pages have been downloaded
        val failedCount = pages.count { it.status != Page.State.READY }
        if (failedCount > 0) {
            val reason = pageError?.let { with(context) { it.formattedMessage } }
                ?: context.stringResource(MR.strings.download_notifier_unknown_error)
            throw Exception(
                context.stringResource(AYMR.strings.download_error_pages, failedCount, pages.size, reason),
            )
        }
        // Ensure that the chapter folder has all the pages
        val names = tmpDir.listFiles().orEmpty().map { it.name.orEmpty() }
        val missingCount = MangaPageFiles(names, pages.size).missing.size
        if (missingCount > 0) {
            throw Exception(
                context.stringResource(AYMR.strings.download_error_missing_pages, missingCount, pages.size),
            )
        }
    }

    private fun throwSaveError(): Nothing {
        throw IOException(context.stringResource(AYMR.strings.download_error_save))
    }

    /**
     * Archive the chapter pages as a CBZ.
     */
    private suspend fun archiveChapter(
        mangaDir: UniFile,
        dirname: String,
        tmpDir: UniFile,
    ) {
        val files = tmpDir.listFiles() ?: throwSaveError()
        val zip = mangaDir.createFile("$dirname.cbz$TMP_DIR_SUFFIX") ?: throwSaveError()
        try {
            ZipWriter(context, zip).use { writer ->
                files.asFlow()
                    .flatMapMerge(concurrency = 2) { file ->
                        flow { emit(file to splitForArchive(file)) }.flowOn(Dispatchers.IO)
                    }
                    // Don't pile up the parts of more pages in memory than those
                    .buffer(Channel.RENDEZVOUS)
                    .collect { (file, parts) ->
                        parts?.forEach { (name, data) -> writer.write(name, data) } ?: writer.write(file)
                    }
            }
            if (!zip.renameTo("$dirname.cbz")) throwSaveError()
        } catch (e: Throwable) {
            // The pages are still in the temporary folder, the next attempt only has to archive them
            zip.delete()
            throw e
        }
        tmpDir.delete()
    }

    /**
     * Returns the parts of a tall page by their file name, or null if the file should be archived as it is.
     */
    private fun splitForArchive(file: UniFile): Map<String, ByteArray>? {
        if (!downloadPreferences.splitTallImages().get()) return null

        val name = file.name.orEmpty()
        if (!MangaPageFiles.isPage(name) || MangaPageFiles.isSplit(name)) return null

        return try {
            ImageUtil.splitTallImage(file, name.substringBeforeLast('.'))
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to split downloaded image" }
            null
        }
    }

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: HttpSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getMangaTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(source.getChapterUrl(chapter.toSChapter()).trim())
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        val file = dir.createFile(COMIC_INFO_FILE) ?: throwSaveError()
        file.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    /**
     * Returns true if all the queued downloads are in DOWNLOADED or ERROR state.
     */
    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none { it.status.value <= MangaDownload.State.DOWNLOADING.value }
    }

    private fun addAllToQueue(downloads: List<MangaDownload>) {
        _queueState.update { queue ->
            val queuedIds = queue.map { it.chapter.id }.toSet()
            val newDownloads = downloads.filterNot { it.chapter.id in queuedIds }
            newDownloads.forEach { download ->
                // Failed ones are only queued again by [start], until then they should tell why
                if (download.status != MangaDownload.State.ERROR) {
                    download.status = MangaDownload.State.QUEUE
                }
            }
            store.addAll(newDownloads)
            queue + newDownloads
        }
    }

    private fun removeFromQueue(download: MangaDownload) {
        _queueState.update {
            store.remove(download)
            if (download.status == MangaDownload.State.DOWNLOADING || download.status == MangaDownload.State.QUEUE) {
                download.status = MangaDownload.State.NOT_DOWNLOADED
            }
            it - download
        }
    }

    private inline fun removeFromQueueIf(predicate: (MangaDownload) -> Boolean) {
        _queueState.update { queue ->
            val downloads = queue.filter { predicate(it) }
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            queue - downloads
        }
    }

    fun removeFromQueue(downloads: List<MangaDownload>) {
        val chapterIds = downloads.map { it.chapter.id }.toSet()
        removeFromQueueIf { it.chapter.id in chapterIds }
        deleteTemporaryFiles(downloads)
    }

    /**
     * Deletes what cancelled downloads left behind, once the run they were cancelled from has stopped
     * writing to it. A new run does it before anything else, if it gets there first.
     */
    private fun deleteTemporaryFiles(downloads: List<MangaDownload>) {
        cancelledDownloads.addAll(downloads)
        scope.launch {
            runMutex.withLock { deleteCancelledFiles() }
        }
    }

    private fun deleteCancelledFiles() {
        val cancelled = generateSequence { cancelledDownloads.poll() }.toList()
        cancelled.groupBy { it.source to it.manga.title }.forEach { (key, downloads) ->
            val (source, mangaTitle) = key
            try {
                // It may be back in the queue by now, or share its folder with another chapter that is
                val queued = queueState.value
                    .filter { it.source.id == source.id && it.manga.title == mangaTitle }
                    .flatMap { temporaryNames(it.chapter) }
                val names = downloads.flatMap { temporaryNames(it.chapter) }.toSet() - queued.toSet()
                if (names.isEmpty()) return@forEach
                provider.findMangaDir(mangaTitle, source)
                    ?.listFiles()
                    ?.filter { it.name in names }
                    ?.forEach { it.delete() }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to delete the temporary files of $mangaTitle" }
            }
        }
    }

    private fun temporaryNames(chapter: Chapter): List<String> {
        return provider.getValidChapterDirNames(chapter.name, chapter.scanlator).map { it + TMP_DIR_SUFFIX }
    }

    private fun internalClearQueue() {
        _queueState.update {
            it.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            store.clear()
            emptyList()
        }
    }

    fun updateQueue(downloads: List<MangaDownload>) {
        val wasRunning = isRunning

        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        pause()
        internalClearQueue()
        addAllToQueue(downloads)

        if (wasRunning) {
            start()
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30

        // Max concurrent downloads from a single metered source (politeness / IP-ban mitigation).
        // Unmetered sources are exempt from this cap.
        private const val PER_SOURCE_LIMIT = 2

        /**
         * Whether chapters that were just queued should also start the downloader. That's not only when
         * the queue was empty: what's already in there may be left from the previous process or have
         * failed, and nothing else would ever start those or the new ones.
         *
         * @param wasEmpty whether the queue was empty before.
         * @param isRunning whether the downloader is running already.
         * @param isHeld whether the user paused the queue.
         */
        internal fun shouldStart(wasEmpty: Boolean, isRunning: Boolean, isHeld: Boolean): Boolean {
            return wasEmpty || (!isRunning && !isHeld)
        }
    }
}

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024
