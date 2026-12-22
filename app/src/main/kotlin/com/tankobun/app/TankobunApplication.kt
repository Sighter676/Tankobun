package com.tankobun.app

import com.tankobun.core.extensions.readingContentKind
import android.app.Application
import android.net.Uri
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.tankobun.app.cache.AdjustableDiskCache
import com.tankobun.app.download.DownloadedImageOptimizer
import com.tankobun.app.download.DownloadConcurrencyLimiter
import coil3.network.cachecontrol.CacheControlCacheStrategy
import okio.Path.Companion.toOkioPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.tankobun.core.anilist.AnilistGraphQlClient
import com.tankobun.core.anilist.AnilistRepository
import com.tankobun.core.database.DatabaseFactory
import com.tankobun.core.database.toDownloadPageEntity
import com.tankobun.core.database.toModel
import com.tankobun.core.downloads.DownloadCoordinator
import com.tankobun.core.downloads.DownloadPageFetcher
import com.tankobun.core.downloads.DownloadPageStorage
import com.tankobun.core.downloads.DownloadTaskRunner
import com.tankobun.core.downloads.DownloadWorkerDelegateRegistry
import com.tankobun.core.downloads.RoomDownloadStateStore
import com.tankobun.core.extensions.ExtensionIndexRepository
import com.tankobun.core.extensions.InstalledExtensionScanner
import com.tankobun.core.extensions.SourceMatcher
import com.tankobun.core.extensions.TachiyomiSourceHost
import com.tankobun.core.model.DownloadJob
import com.tankobun.core.model.DownloadState
import com.tankobun.core.model.ReaderPage
import com.tankobun.core.model.SourceChapter
import com.tankobun.core.model.SourceDescriptor
import com.tankobun.core.network.RespectfulRateLimiter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.OkHttpClient
import uy.kohesive.injekt.TankobunInjektRegistry
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class TankobunApplication : Application() {
    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val container: AppContainer by lazy { AppContainer(this) }

    @OptIn(ExperimentalCoilApi::class)
    override fun onCreate() {
        super.onCreate()
        TankobunInjektRegistry.registerApplication(this)
        val appContainer = container
        SingletonImageLoader.setSafe {
            ImageLoader.Builder(it)
                .diskCache { appContainer.imageDiskCache }
                .components {
                    add(ReaderPageFetcher.Factory(appContainer))
                    add(ReaderPageImageModelKeyer())
                    add(SourceThumbnailFetcher.Factory(appContainer))
                    add(SourceThumbnailImageModelKeyer())
                    add(
                        OkHttpNetworkFetcherFactory(
                            callFactory = { appContainer.imageOkHttpClient },
                            cacheStrategy = { CacheControlCacheStrategy() },
                            concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                        ),
                    )
                }
                .build()
        }
        maintenanceScope.launch {
            runCatching {
                container.imageDiskCache.resize(container.settingsStore.cachePreferences().imageLimitBytes)
                ReaderPageCache.prune(this@TankobunApplication)
                val cutoff = System.currentTimeMillis() - container.settingsStore.cachePreferences().navigationRetentionDays * 86_400_000L
                container.database.navigationCacheDao().prune(cutoff)
            }
                .onFailure { android.util.Log.w("TankobunCache", "Cache maintenance failed", it) }
        }
        runCatching {
            ScheduledBackupWork.sync(this, container.settingsStore.backupSchedule())
        }.onFailure { android.util.Log.e("ReadYStartup", "Could not schedule automatic backups", it) }
        runCatching {
            NewChapterCheckWork.sync(this, container.settingsStore.newChapterChecksEnabled())
        }.onFailure { android.util.Log.e("ReadYStartup", "Could not schedule chapter checks", it) }
    }
}

class AppContainer(application: Application) {
    val application: Application = application
    val database = DatabaseFactory.create(application)

    private val cacheDir = File(application.cacheDir, "http").also { it.mkdirs() }
    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .cache(Cache(cacheDir, 128L * 1024L * 1024L))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    val imageOkHttpClient: OkHttpClient by lazy {
        // Coil owns its disk cache. Share OkHttp's dispatcher and connection pool,
        // but avoid storing every image a second time in the API response cache.
        okHttpClient.newBuilder()
            .cache(null)
            .build()
    }

    val tokenStore = SecureTokenStore(application)
    val settingsStore = SettingsStore(application)
    internal val imageDiskCache by lazy {
        AdjustableDiskCache(File(application.cacheDir, "image_cache").toOkioPath(), settingsStore.cachePreferences().imageLimitBytes)
    }

    internal val sourceCoverCache by lazy { com.tankobun.app.cache.SourceCoverCache(imageDiskCache) }

    fun string(@StringRes id: Int, vararg args: Any): String =
        application.getAppString(settingsStore.appLanguage(), id, *args)

    fun quantityString(@PluralsRes id: Int, quantity: Int, vararg args: Any): String =
        application.getAppQuantityString(settingsStore.appLanguage(), id, quantity, *args)

    val catalogIdentity = com.tankobun.core.database.DatabaseCatalogIdentity(database)
    val mangaBakaRepository = com.tankobun.core.mangabaka.MangaBakaRepository(
        okHttpClient, catalogIdentity, enabled = { settingsStore.betaMangaBakaEnabled() },
    )

    val anilistRepository = AnilistRepository(
        AnilistGraphQlClient(
            okHttpClient = okHttpClient,
            rateLimiter = RespectfulRateLimiter(
                minSpacingMillis = 2_200L,
                serverRateLimitWindowMillis = 60_000L,
                targetUtilization = 0.9,
            ),
            userAgent = tankobunAniListUserAgent(),
        ),
        identity = catalogIdentity,
    )

    internal val mangaBakaTracking = com.tankobun.app.catalog.MangaBakaTracking(this)
    internal val catalog = com.tankobun.app.catalog.CatalogDataSource(this)

    val extensionRepository = ExtensionIndexRepository(
        okHttpClient = okHttpClient,
        rateLimiter = RespectfulRateLimiter(minSpacingMillis = 1_500L),
    )

    val extensionScanner = InstalledExtensionScanner(application)
    internal val extensionRecoveryStore = com.tankobun.app.extensions.ExtensionRecoveryStore(application)
    val extensionTrustStore = com.tankobun.core.extensions.ExtensionTrustStore(application)
    val sourceHost = TachiyomiSourceHost(application, extensionTrustStore)
    val sourceMatcher = SourceMatcher()

    internal val chapterArchiveExporter by lazy {
        com.tankobun.app.download.ChapterArchiveExporter(
            context = application,
            downloadPageDao = database.downloadPageDao(),
            mediaDao = database.mediaDao(),
            compressionLevelProvider = { settingsStore.downloadCompressionLevel() },
        )
    }

    val downloadCoordinator = DownloadCoordinator(
        context = application,
        downloadDao = database.downloadDao(),
        downloadPageDao = database.downloadPageDao(),
        deleteFilesForJobs = { jobIds -> deleteDownloadedFilesForJobs(jobIds) },
        deleteFilesForMedia = { mediaId -> deleteDownloadedFilesForMedia(mediaId) },
        deleteFilesForMediaSource = { mediaId, sourceId -> deleteDownloadedFilesForMediaSource(mediaId, sourceId) },
        deleteAllFiles = { deleteAllDownloadedFiles() },
    )
    private val downloadConcurrencyLimiters = ConcurrentHashMap<Long, DownloadConcurrencyLimiter>()

    internal suspend fun updateDownloadConcurrencyLimit(limit: Int) {
        val normalized = limit.coerceIn(1, 4)
        downloadConcurrencyLimiters.values.forEach { it.updateLimit(normalized) }
    }

    init {
        DownloadWorkerDelegateRegistry.delegate = { jobId -> runDownloadJob(jobId) }
    }

    private suspend fun runDownloadJob(jobId: String): Boolean {
        val jobRow = database.downloadDao().getDownload(jobId) ?: return true
        if (jobRow.state != DownloadState.QUEUED && jobRow.state != DownloadState.RUNNING) {
            return true
        }
        val job = jobRow.toModel()
        val source = resolveInstalledSource(job.sourceId)
        if (source == null) {
            RoomDownloadStateStore(database.downloadDao()).markFailed(job.id, "Source is not installed")
            return true
        }
        val chapter = database.chapterDao().cachedChapterByUrl(job.sourceId, job.chapterUrl)?.toModel()
            ?: SourceChapter(
                sourceId = job.sourceId,
                mangaUrl = job.mangaUrl,
                url = job.chapterUrl,
                name = job.chapterName,
                chapterNumber = 0f,
                scanlator = null,
                uploadedAtEpochMillis = null,
            )
        val maxConcurrent = settingsStore.maxConcurrentChapterDownloads()
        val limiter = downloadConcurrencyLimiters.getOrPut(job.sourceId) {
            DownloadConcurrencyLimiter(maxConcurrent)
        }
        limiter.updateLimit(maxConcurrent)
        limiter.withPermit {
            DownloadTaskRunner(
                pageFetcher = sourcePageFetcher(source, chapter, job),
                pageStorage = filePageStorage(),
                stateStore = RoomDownloadStateStore(database.downloadDao()),
                pageConcurrency = settingsStore.cachePreferences().downloadPageConcurrency,
            ).run(job)
        }
        return true
    }

    private fun sourcePageFetcher(
        source: SourceDescriptor,
        chapter: SourceChapter,
        downloadJob: DownloadJob,
    ): DownloadPageFetcher =
        object : DownloadPageFetcher {
            override suspend fun pages(job: DownloadJob): List<ReaderPage> =
                com.tankobun.app.reader.ReaderDataSource(this@AppContainer).pagesForSource(downloadJob.mediaId, chapter, source)

            override suspend fun bytes(page: ReaderPage): ByteArray =
                downloadPageBytes(source, downloadJob, chapter, page)
        }

    private fun filePageStorage(): DownloadPageStorage =
        object : DownloadPageStorage {
            override suspend fun storedPageIndexes(job: DownloadJob, pages: List<ReaderPage>): Set<Int> {
                val saved = database.downloadPageDao().pagesForJob(job.id)
                    .filter { File(it.filePath).let { file -> file.isFile && file.length() > 0L } }
                    .map { com.tankobun.core.downloads.SavedPageIndex(it.pageIndex, it.imageUrl, it.indexIsPosition) }
                return com.tankobun.core.downloads.reusablePageIndexes(pages, saved)
            }

            override suspend fun finish(job: DownloadJob, pages: List<ReaderPage>) {
                val indexes = pages.map { it.index }
                val obsolete = database.downloadPageDao().pagesForJob(job.id).filter { it.pageIndex !in indexes }
                database.downloadPageDao().deletePagesOutsideIndexes(job.id, indexes)
                deleteDownloadedFiles(obsolete.map { it.filePath })
                val folderUri = settingsStore.downloadFolderUri()
                if (settingsStore.autoExportDownloads() && !folderUri.isNullOrBlank()) {
                    runCatching {
                        chapterArchiveExporter.export(
                            job = job,
                            folderUriString = folderUri,
                            format = settingsStore.downloadExportFormat(),
                        )
                    }.onFailure { error ->
                        android.util.Log.w("ReadYDownloads", "Automatic chapter export failed for " + job.chapterName, error)
                    }
                }
            }

            override suspend fun writePage(job: DownloadJob, page: ReaderPage, bytes: ByteArray): String =
                writeDownloadedPage(job, page, bytes)
        }

    private suspend fun downloadPageBytes(
        source: SourceDescriptor,
        job: DownloadJob,
        chapter: SourceChapter,
        page: ReaderPage,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            ReaderPageCache.cachedOrFetch(
                context = application,
                mediaId = job.mediaId,
                chapter = chapter,
                page = page,
            ) {
                // DownloadTaskRunner owns retry/backoff here. Avoid multiplying its
                // attempts by the reader-oriented retries inside the source host.
                page.novelBlock?.let(com.tankobun.core.extensions.novel.NovelDocument::encodeBlock)
                    ?: sourceHost.imageBytes(source, page, maxAttempts = 1)
            }.bytes
        }

    private suspend fun writeDownloadedPage(job: DownloadJob, page: ReaderPage, bytes: ByteArray): String =
        withContext(Dispatchers.IO) {
            val chapterDir = File(
                downloadsRoot(),
                "${job.mediaId}/${job.sourceId}/${stableFileKey(job.chapterUrl)}",
            ).also { it.mkdirs() }
            val isNovelPage = page.novelBlock != null || page.imageUrl.startsWith("novel-text:")
            val optimized = if (isNovelPage) {
                DownloadedImageOptimizer.Result(bytes = bytes, extension = "tknovel")
            } else {
                DownloadedImageOptimizer.optimize(bytes, pageFileExtension(page.imageUrl), settingsStore.downloadCompressionLevel())
            }
            val file = File(chapterDir, "${page.index.toString().padStart(4, '0')}.${optimized.extension}")
            val partial = File(chapterDir, "${file.name}.part")
            partial.writeBytes(optimized.bytes)
            if (file.exists()) file.delete()
            check(partial.renameTo(file)) { "Could not store page ${page.index + 1}" }
            val filePath = file.absolutePath
            database.downloadPageDao().upsertPage(
                page.toDownloadPageEntity(
                    job = job,
                    filePath = filePath,
                    updatedAtEpochMillis = System.currentTimeMillis(),
                ),
            )
            filePath
        }

    /**
     * Applies the current image compression profile to completed offline chapters already
     * stored on this device. Page records are updated when a JPEG replacement is written.
     */
    internal suspend fun recompressExistingDownloads(): DownloadRecompressionResult =
        withContext(Dispatchers.IO) {
            val level = settingsStore.downloadCompressionLevel()
            val completeJobIds = database.downloadDao().allDownloads()
                .map { it.toModel() }
                .filter { it.state == DownloadState.COMPLETE }
                .mapTo(mutableSetOf()) { it.id }
            val pages = database.downloadPageDao().allPages()
                .filter { it.jobId in completeJobIds }

            var processedPages = 0
            var changedPages = 0
            var bytesBefore = 0L
            var bytesAfter = 0L

            pages.forEach { page ->
                val sourceFile = File(page.filePath)
                if (!sourceFile.isFile || sourceFile.length() <= 0L) return@forEach
                if (page.imageUrl.startsWith("novel-text:") || sourceFile.extension.equals("tknovel", true)) {
                    return@forEach
                }

                val originalBytes = runCatching { sourceFile.readBytes() }.getOrNull() ?: return@forEach
                val originalSize = originalBytes.size.toLong()
                bytesBefore += originalSize
                processedPages += 1

                val optimized = DownloadedImageOptimizer.optimize(
                    originalBytes,
                    sourceFile.extension,
                    level,
                )
                if (
                    optimized.bytes.size.toLong() >= originalSize &&
                    optimized.extension.equals(sourceFile.extension, ignoreCase = true)
                ) {
                    bytesAfter += originalSize
                    return@forEach
                }

                val directory = sourceFile.parentFile ?: run {
                    bytesAfter += originalSize
                    return@forEach
                }
                val targetName = page.pageIndex.toString().padStart(4, '0') + "." + optimized.extension
                val targetFile = File(directory, targetName)
                val temporaryFile = File(directory, targetName + ".recompress.part")
                val backupFile = File(directory, sourceFile.name + ".recompress.bak")

                val rewritten = runCatching {
                    temporaryFile.delete()
                    temporaryFile.writeBytes(optimized.bytes)

                    if (targetFile.absolutePath == sourceFile.absolutePath) {
                        backupFile.delete()
                        check(sourceFile.renameTo(backupFile)) { "Could not stage the original download page" }
                        if (!temporaryFile.renameTo(sourceFile)) {
                            backupFile.renameTo(sourceFile)
                            error("Could not replace the compressed download page")
                        }
                        runCatching {
                            database.downloadPageDao().upsertPage(
                                page.copy(
                                    filePath = sourceFile.absolutePath,
                                    updatedAtEpochMillis = System.currentTimeMillis(),
                                ),
                            )
                        }.onFailure {
                            sourceFile.delete()
                            backupFile.renameTo(sourceFile)
                            throw it
                        }
                        backupFile.delete()
                        sourceFile.length()
                    } else {
                        if (targetFile.exists()) check(targetFile.delete()) { "Could not replace an older compressed page" }
                        check(temporaryFile.renameTo(targetFile)) { "Could not finalize the compressed download page" }
                        try {
                            database.downloadPageDao().upsertPage(
                                page.copy(
                                    filePath = targetFile.absolutePath,
                                    updatedAtEpochMillis = System.currentTimeMillis(),
                                ),
                            )
                        } catch (error: Throwable) {
                            targetFile.delete()
                            throw error
                        }
                        sourceFile.delete()
                        targetFile.length()
                    }
                }.getOrNull()

                temporaryFile.delete()
                if (rewritten == null) {
                    bytesAfter += originalSize
                } else {
                    changedPages += 1
                    bytesAfter += rewritten
                }
            }

            DownloadRecompressionResult(
                processedPages = processedPages,
                changedPages = changedPages,
                bytesSaved = (bytesBefore - bytesAfter).coerceAtLeast(0L),
            )
        }

    private suspend fun deleteDownloadedFilesForJobs(jobIds: List<String>) =
        withContext(Dispatchers.IO) {
            val paths = jobIds.flatMap { jobId ->
                database.downloadPageDao().pagesForJob(jobId).map { it.filePath }
            }
            deleteDownloadedFiles(paths)
        }

    private suspend fun deleteDownloadedFilesForMedia(mediaId: Int) =
        withContext(Dispatchers.IO) {
            deleteDownloadedFiles(database.downloadPageDao().pagesForMedia(mediaId).map { it.filePath })
        }

    private suspend fun deleteDownloadedFilesForMediaSource(mediaId: Int, sourceId: Long) =
        withContext(Dispatchers.IO) {
            deleteDownloadedFiles(database.downloadPageDao().pagesForMediaSource(mediaId, sourceId).map { it.filePath })
        }

    private suspend fun deleteAllDownloadedFiles() =
        withContext(Dispatchers.IO) {
            downloadsRoot().deleteRecursively()
            downloadsRoot().mkdirs()
        }

    private fun deleteDownloadedFiles(paths: List<String>) {
        val root = downloadsRoot().canonicalFile
        val rootPath = root.path + File.separator
        paths.forEach { path ->
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return@forEach
            if (!file.path.startsWith(rootPath) || !file.exists()) return@forEach
            file.delete()
            deleteEmptyDownloadParents(file.parentFile, root)
        }
    }

    private fun deleteEmptyDownloadParents(start: File?, root: File) {
        var parent = start
        while (parent != null && parent != root) {
            val canonical = runCatching { parent.canonicalFile }.getOrNull() ?: return
            if (!canonical.path.startsWith(root.path + File.separator)) return
            if (canonical.list()?.isNotEmpty() == true) return
            if (!canonical.delete()) return
            parent = canonical.parentFile
        }
    }

    private fun downloadsRoot(): File =
        File(application.filesDir, "downloads").also { it.mkdirs() }

    private fun resolveInstalledSource(sourceId: Long): SourceDescriptor? {
        extensionScanner.installedExtensions().forEach { extension ->
            val source = runCatching {
                sourceHost.loadSources(extension.packageName).firstOrNull { it.id == sourceId }
            }.getOrNull() ?: return@forEach
            return extension.copy(
                id = source.id,
                name = source.name,
                lang = source.lang,
                contentKind = source.readingContentKind(),
            )
        }
        return null
    }

    private fun stableFileKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString(separator = "") { "%02x".format(it) }.take(24)
    }

    private fun pageFileExtension(url: String): String {
        if (url.startsWith("novel-text:")) return "tknovel"
        val extension = Uri.parse(url).lastPathSegment
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase(Locale.ROOT)
        return extension?.takeIf { it in DOWNLOAD_IMAGE_EXTENSIONS } ?: "jpg"
    }

    companion object {
        private val DOWNLOAD_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif")
    }
}

internal data class DownloadRecompressionResult(
    val processedPages: Int,
    val changedPages: Int,
    val bytesSaved: Long,
)

private fun tankobunAniListUserAgent(): String =
    "ReadY/${BuildConfig.VERSION_NAME} (Android; ${BuildConfig.APPLICATION_ID}; $READY_GITHUB_URL)"

private const val READY_GITHUB_URL = "https://github.com/Sighter676/Tankobun"
