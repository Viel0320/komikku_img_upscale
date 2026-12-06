package eu.kanade.tachiyomi.ui.reader.loader

import android.app.Application
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import exh.source.isEhBasedSource
import exh.util.DataSaver
import exh.util.DataSaver.Companion.getImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.math.min

/**
 * Loader used to load chapters from an online source.
 */
@OptIn(DelicateCoroutinesApi::class)
internal class HttpPageLoader(
    private val chapter: ReaderChapter,
    private val source: HttpSource,
    private val chapterCache: ChapterCache = Injekt.get(),
    // SY -->
    private val readerPreferences: ReaderPreferences = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    // SY <--
) : PageLoader() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * A queue used to manage requests one by one while allowing priorities.
     */
    private val queue = PriorityBlockingQueue<PriorityPage>()

    // VIEL -->
    private val preloadSize: Int
        get() = if (readerPreferences.realCuganEnabled().get()) {
            readerPreferences.realCuganPreloadSize().get()
        } else {
            readerPreferences.preloadSize.get()
        }
    // VIEL <--

    // SY -->
    private val dataSaver = DataSaver(source, sourcePreferences)
    // SY <--

    // KMK -->
    /**
     * The reader threads setting, at least 1: the setting offers 0, which would start no queue worker, so no page
     * would ever load.
     */
    private val readerThreads = readerPreferences.readerThreads.get().coerceAtLeast(1)

    /**
     * One lock per page index, so a page is never loaded twice at once. Two loads of one page would write the same
     * cache entry, and the one that can't get the entry's editor marks the page ready on the old image.
     */
    private val pageLocks = ConcurrentHashMap<Int, Mutex>()

    /**
     * Caps the loads running at once at the reader threads setting, retries loaded outside the queue included.
     */
    private val loadPermits = Semaphore(readerThreads)
    // KMK <--

    init {
        // EXH -->
        repeat(/* KMK --> */ readerThreads /* KMK <-- */) {
            // EXH <--
            scope.launchIO {
                flow {
                    while (true) {
                        emit(runInterruptible { queue.take() })
                    }
                }
                    .filter {
                        it.page.status == Page.State.Queue /* KMK --> */ || it.priority == PriorityPage.RETRY // KMK <--
                    }
                    .collect {
                        // KMK -->
                        loadPageExclusively(
                            page = it.page,
                            force = it.priority == PriorityPage.RETRY,
                            // A retry marks its page as loading, so that every other entry for the page skips it
                            onlyIfQueued = it.priority != PriorityPage.RETRY,
                        )
                        // KMK <--
                    }
            }
            // EXH -->
        }
        // EXH <--
    }

    override var isLocal: Boolean = false

    /**
     * Returns the page list for a chapter. It tries to return the page list from the local cache,
     * otherwise fallbacks to network.
     */
    override suspend fun getPages(): List<ReaderPage> {
        val pages = try {
            chapterCache.getPageListFromCache(chapter.chapter.toDomainChapter()!!)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            source.getPageList(chapter.chapter)
        }
        // SY -->
        val rp = pages.mapIndexed { index, page ->
            // Don't trust sources and use our own indexing
            ReaderPage(index, page.url, page.imageUrl)
        }
        if (readerPreferences.aggressivePageLoading.get()) {
            rp.forEach {
                if (it.status == Page.State.Queue) {
                    queue.offer(PriorityPage(it, 0))
                }
            }
        }
        return rp
        // SY <--
    }

    /**
     * Loads a page through the queue. Handles re-enqueueing pages if they were evicted from the cache.
     */
    override suspend fun loadPage(page: ReaderPage) = withIOContext {
        val imageUrl = page.imageUrl

        // Check if the image has been deleted
        if (page.status == Page.State.Ready && imageUrl != null && !chapterCache.isImageInCache(imageUrl)) {
            page.status = Page.State.Queue
        }

        // Automatically retry failed pages when subscribed to this page
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }

        val queuedPages = mutableListOf<PriorityPage>()
        if (page.status == Page.State.Queue) {
            queuedPages += PriorityPage(page, PriorityPage.DEFAULT).also { queue.offer(it) }
        }
        queuedPages += preloadNextPages(page, preloadSize)

        suspendCancellableCoroutine<Nothing> { continuation ->
            continuation.invokeOnCancellation {
                queuedPages.forEach {
                    if (it.page.status == Page.State.Queue) {
                        queue.remove(it)
                    }
                }
            }
        }
    }

    // VIEL -->
    /**
     * 提升当前可见页的加载优先级，使其高于普通绑定与预加载，但不触发 RETRY 的强制跳过缓存重下。
     */
    override fun onPageSelected(page: ReaderPage) {
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }
        if (page.status == Page.State.Queue) {
            queue.offer(PriorityPage(page, PriorityPage.SELECTED))
        }
    }
    // VIEL <--

    /**
     * Retries a page. This method is only called from user interaction on the viewer.
     */
    override fun retryPage(page: ReaderPage) {
        // KMK -->
        markRetrying(page)
        // KMK <--
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }
        // EXH -->
        // Grab a new image URL on EXH sources
        if (source.isEhBasedSource()) {
            page.imageUrl = null
        }

        if (readerPreferences.readerInstantRetry.get()) {
            // KMK -->
            // Load it in the next free slot, ahead of the queue, and skip the cached image
            scope.launchIO { loadPageExclusively(page, force = true, onlyIfQueued = false) }
            // KMK <--
        } else {
            // EXH <--
            queue.offer(PriorityPage(page, PriorityPage.RETRY))
        }
    }

    override fun recycle() {
        super.recycle()
        scope.cancel()
        queue.clear()

        // Cache current page list progress for online chapters to allow a faster reopen
        chapter.pages?.let { pages ->
            launchIO {
                try {
                    // Convert to pages without reader information
                    val pagesToSave = pages.map { Page(it.index, it.url, it.imageUrl) }
                    chapterCache.putPageListToCache(chapter.chapter.toDomainChapter()!!, pagesToSave)
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Preloads the given [amount] of pages after the [currentPage] with a lower priority.
     *
     * @return a list of [PriorityPage] that were added to the [queue]
     */
    private fun preloadNextPages(currentPage: ReaderPage, amount: Int): List<PriorityPage> {
        val pageIndex = currentPage.index
        val pages = currentPage.chapter.pages ?: return emptyList()
        if (pageIndex == pages.lastIndex) return emptyList()

        return pages
            .subList(pageIndex + 1, min(pageIndex + 1 + amount, pages.size))
            .mapNotNull {
                if (it.status == Page.State.Queue) {
                    PriorityPage(it, PriorityPage.ADJACENT).apply { queue.offer(this) }
                } else {
                    null
                }
            }
    }

    // KMK -->
    /**
     * Shows [page] as loading until its retry runs, straight from whatever it was: Ready for an image that failed to
     * decode, Error for a failed download, or Queue for a page still waiting in the queue. The viewer then drops its
     * Retry button instead of offering another download, and the queue skips every other entry left for the page,
     * which would load it without skipping the cached image or download it twice. Never going through Queue leaves no
     * moment for such an entry to slip in. A page already loading keeps its status.
     */
    private fun markRetrying(page: ReaderPage) {
        if (page.status != Page.State.LoadPage && page.status != Page.State.DownloadImage) {
            page.status = Page.State.LoadPage
        }
    }

    /**
     * Loads the page once no other load of it is running and a load slot is free. The page lock is taken first, so
     * a load holding a slot never waits for anything else.
     *
     * @param onlyIfQueued skip the page unless it is still queued once the lock is taken: a queue entry for a page
     * another load has finished since is stale.
     */
    private suspend fun loadPageExclusively(page: ReaderPage, force: Boolean, onlyIfQueued: Boolean) {
        pageLocks.computeIfAbsent(page.index) { Mutex() }.withLock {
            if (!onlyIfQueued || page.status == Page.State.Queue) {
                loadPermits.withPermit { internalLoadPage(page, force) }
            }
        }
    }
    // KMK <--

    /**
     * Loads the page, retrieving the image URL and downloading the image if necessary.
     * Downloaded images are stored in the chapter cache.
     *
     * @param page the page whose source image has to be downloaded.
     */
    private suspend fun internalLoadPage(page: ReaderPage, force: Boolean) {
        try {
            if (page.imageUrl.isNullOrEmpty()) {
                page.status = Page.State.LoadPage
                page.imageUrl = source.getImageUrl(page)
            }
            val imageUrl = page.imageUrl!!

            if (force || !chapterCache.isImageInCache(imageUrl)) {
                page.status = Page.State.DownloadImage
                val imageResponse = source.getImage(page, dataSaver)
                chapterCache.putImageToCache(imageUrl, imageResponse)
            }

            // VIEL --> Image enhancement (upscale)
            // Start with original stream
            val streamSource = { chapterCache.getImageFile(imageUrl).inputStream() }
            // Keep a raw source available so enhancement can reprocess this page.
            page.enhancementStream = streamSource

            // Download readiness describes the original, not model preparation.
            // Always publish a stable original stream before optional enhancement
            // work can wait on caches, runtime initialization, or the queue.
            // Cached enhanced results are swapped in by the view for the visible page,
            // and ImageEnhancer skips pages that are already cached or skipped.
            page.stream = streamSource

            if (readerPreferences.realCuganEnabled().get()) {
                scope.launch {
                    try {
                        val context = Injekt.get<Application>()
                        ImageEnhancer.enhance(context, page, false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "HttpPageLoader: Unable to queue optional enhancement" }
                    }
                }
            }
            // VIEL <--
            page.status = Page.State.Ready
        } catch (e: Throwable) {
            // VIEL --> A cancelled attempt is not an error: recycling holders and page turns
            // interrupt downloads routinely. Queue the page again so returning to it can
            // load it instead of flashing an error badge (upstream 1.3.17).
            if (e is CancellationException) {
                page.status = Page.State.Queue
                throw e
            }
            // VIEL <--
            page.status = Page.State.Error(e)
        }
    }

    // EXH -->
    fun boostPage(page: ReaderPage) {
        if (page.status == Page.State.Queue) {
            scope.launchIO {
                loadPage(page)
            }
        }
    }
    // EXH <--
}

/**
 * Data class used to keep ordering of pages in order to maintain priority.
 */
@OptIn(ExperimentalAtomicApi::class)
private class PriorityPage(
    val page: ReaderPage,
    val priority: Int,
) : Comparable<PriorityPage> {
    companion object {
        private val idGenerator = AtomicInt(0)

        // VIEL --> 提高 RETRY 优先级并拆分 SELECTED，避免翻页优先加载误触发强制重下
        const val RETRY = 3
        const val SELECTED = 2
        // VIEL <--
        const val DEFAULT = 1
        const val ADJACENT = 0
    }

    private val identifier = idGenerator.incrementAndFetch()

    override fun compareTo(other: PriorityPage): Int {
        val p = other.priority.compareTo(priority)
        return if (p != 0) p else identifier.compareTo(other.identifier)
    }
}
