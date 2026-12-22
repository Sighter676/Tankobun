package com.tankobun.app.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.DocumentsContract
import android.text.Html
import com.tankobun.app.DownloadExportFormat
import com.tankobun.app.DownloadCompressionLevel
import com.tankobun.core.database.DownloadPageDao
import com.tankobun.core.database.MediaDao
import com.tankobun.core.model.DownloadJob
import com.tankobun.core.extensions.novel.NovelDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exports completed downloads into compact, portable chapter files. */
internal class ChapterArchiveExporter(
    private val context: Context,
    private val downloadPageDao: DownloadPageDao,
    private val mediaDao: MediaDao,
    private val compressionLevelProvider: () -> DownloadCompressionLevel,
) {
    /**
     * Creates one complete file for a chapter. PDFs follow the reader's vertical
     * webtoon flow: source images are stacked full-width without artificial gaps.
     */
    suspend fun export(
        job: DownloadJob,
        folderUriString: String,
        format: DownloadExportFormat,
    ): List<Uri> = withContext(Dispatchers.IO) {
        require(folderUriString.isNotBlank()) { "Choose a download folder first" }
        val pages = downloadPageDao.pagesForJob(job.id).sortedBy { it.pageIndex }
        require(pages.isNotEmpty()) { "No saved pages were found for this chapter" }
        val pageFiles = pages.map { page ->
            File(page.filePath).takeIf { it.isFile && it.length() > 0L }
                ?: error("A downloaded page is missing. Retry the chapter download before exporting.")
        }
        val series = mediaDao.cachedMedia(job.mediaId)?.titleUserPreferred
            ?.takeIf { it.isNotBlank() } ?: "Manga " + job.mediaId
        val chapter = normalizeChapterLabel(job.chapterName.ifBlank { "Chapitre" })
        val suffix = job.id.filter { it.isLetterOrDigit() }.take(8).ifBlank { "chapter" }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
        val folderUri = Uri.parse(folderUriString)
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(folderUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(folderUri, treeId)
        val extension = if (format == DownloadExportFormat.CBZ) "cbz" else "pdf"
        val mimeType = if (format == DownloadExportFormat.CBZ) {
            "application/vnd.comicbook+zip"
        } else {
            "application/pdf"
        }
        val displayName = if (format == DownloadExportFormat.PDF) {
            safeName(chapter) + ".pdf"
        } else {
            safeName(series) + " - " + safeName(chapter) + " - " + suffix + "-" + stamp + ".cbz"
        }
        val createdUris = mutableListOf<Uri>()

        try {
            val targetUri = requireNotNull(
                DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName),
            ) { "Android could not create the archive in the selected folder" }
            createdUris += targetUri
            val output = requireNotNull(resolver.openOutputStream(targetUri, "w")) {
                "Android could not open the new archive for writing"
            }
            output.use {
                val selectedPages = pages.indices.map { index -> pages[index] to pageFiles[index] }
                when (format) {
                    DownloadExportFormat.CBZ -> writeCbz(it, series, chapter, selectedPages)
                    DownloadExportFormat.PDF -> writePdf(it, selectedPages)
                }
            }
            createdUris.toList()
        } catch (error: Throwable) {
            createdUris.forEach { uri ->
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            }
            throw error
        }
    }

    private fun writeCbz(
        output: OutputStream,
        series: String,
        chapter: String,
        pages: List<Pair<com.tankobun.core.database.DownloadPageEntity, File>>,
    ) {
        ZipOutputStream(output.buffered()).use { zip ->
            val comicInfo = """<?xml version="1.0" encoding="utf-8"?>
<ComicInfo>
  <Series>${xmlEscape(series)}</Series>
  <Title>${xmlEscape(chapter)}</Title>
  <PageCount>${pages.size}</PageCount>
</ComicInfo>"""
            zip.putNextEntry(ZipEntry("ComicInfo.xml"))
            zip.write(comicInfo.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            pages.forEachIndexed { index, pair ->
                val page = pair.first
                val file = pair.second
                val textPage = page.imageUrl.startsWith("novel-text:") || file.extension.equals("tknovel", true)
                if (textPage) {
                    zip.putNextEntry(ZipEntry((index + 1).toString().padStart(4, '0') + ".txt"))
                    val block = NovelDocument.decodeBlock(file.readBytes())
                    zip.write(block.text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                } else {
                    val optimized = DownloadedImageOptimizer.optimize(file.readBytes(), file.extension, compressionLevelProvider())
                    val extension = optimized.extension.takeIf { it in IMAGE_EXTENSIONS } ?: "jpg"
                    zip.putNextEntry(ZipEntry((index + 1).toString().padStart(4, '0') + "." + extension))
                    zip.write(optimized.bytes)
                    zip.closeEntry()
                }
            }
        }
    }

    private fun writePdf(
        output: OutputStream,
        pages: List<Pair<com.tankobun.core.database.DownloadPageEntity, File>>,
    ) {
        val document = PdfDocument()
        try {
            val writer = PdfChapterWriter(document)
            pages.forEach { pair ->
                val page = pair.first
                val file = pair.second
                if (page.imageUrl.startsWith("novel-text:") || file.extension.equals("tknovel", true)) {
                    val block = NovelDocument.decodeBlock(file.readBytes())
                    if (!block.endOfChapter && block.text.isNotBlank()) {
                        writer.addParagraph(block.text, block.headingLevel)
                    }
                } else {
                    val compressionLevel = compressionLevelProvider()
                    val optimized = DownloadedImageOptimizer.optimize(
                        file.readBytes(),
                        file.extension,
                        compressionLevel,
                    )
                    val bitmap = decodeSizedBitmap(optimized.bytes, compressionLevel.maxDimensionPx)
                        ?: error("Could not decode a downloaded page image")
                    try {
                        writer.addImage(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            writer.finish()
            document.writeTo(output)
        } finally {
            document.close()
        }
    }

    private fun decodeSizedBitmap(bytes: ByteArray, maxDimensionPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        // Do not shrink long webtoon strips: PdfChapterWriter slices them vertically.
        val tallStrip = bounds.outHeight.toFloat() / bounds.outWidth.toFloat() > 2.4f
        if (!tallStrip && maxDimensionPx > 0) {
            val edge = maxOf(bounds.outWidth, bounds.outHeight)
            while (edge / (sample * 2) >= maxDimensionPx) sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            },
        )
    }

    private fun normalizeChapterLabel(value: String): String =
        value.trim().replace(Regex("(?i)^chapter\\s+"), "Chapitre ")

    private fun safeName(value: String): String {
        val cleaned = value.trim()
            .replace("/", " ").replace("\\", " ").replace(":", " ")
            .replace("*", " ").replace("?", " ").replace('"', ' ')
            .replace("<", " ").replace(">", " ").replace("|", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
        return cleaned.ifBlank { "Chapitre" }
    }

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"'.toString(), "&quot;")
        .replace("'", "&apos;")

    private companion object {
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif")
    }
}

private class PdfChapterWriter(
    private val document: PdfDocument,
) {
    private var currentPage: PdfDocument.Page? = null
    private var pageNumber = 0
    private var y = 0f

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 11.5f
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
    }
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun addParagraph(text: String, headingLevel: Int) {
        val plain = Html.fromHtml(text, Html.FROM_HTML_MODE_COMPACT).toString()
            .ifBlank { text }
            .replace(Regex("\\s+"), " ")
            .trim()
        if (plain.isBlank()) return
        val paint = Paint(bodyPaint).apply {
            if (headingLevel > 0) {
                textSize = when (headingLevel) { 1 -> 19f; 2 -> 16f; 3 -> 14f; else -> 12.5f }
                typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            }
        }
        if (currentPage == null) startPage()
        if (y == 0f) y = TEXT_TOP_MARGIN
        if (headingLevel > 0) y += 8f
        val lineHeight = paint.fontSpacing.coerceAtLeast(14f)
        val maxWidth = PAGE_WIDTH - (TEXT_MARGIN * 2)
        var line = StringBuilder()

        fun flushLine() {
            if (line.isNotEmpty()) {
                drawTextLine(line.toString(), paint, lineHeight)
                line = StringBuilder()
            }
        }

        plain.split(Regex("\\s+")).forEach { word ->
            if (paint.measureText(word) > maxWidth) {
                flushLine()
                var fragment = StringBuilder()
                word.forEach { char ->
                    val candidate = fragment.toString() + char
                    if (paint.measureText(candidate) > maxWidth && fragment.isNotEmpty()) {
                        drawTextLine(fragment.toString(), paint, lineHeight)
                        fragment = StringBuilder(char.toString())
                    } else {
                        fragment.append(char)
                    }
                }
                if (fragment.isNotEmpty()) line.append(fragment)
            } else {
                val candidate = if (line.isEmpty()) word else line.toString() + " " + word
                if (paint.measureText(candidate) > maxWidth) flushLine()
                if (line.isNotEmpty()) line.append(' ')
                line.append(word)
            }
        }
        flushLine()
        y += if (headingLevel > 0) 12f else 10f
    }

    /**
     * Same vertical layout as the reader: each source image fills the page width
     * and follows the previous image directly. A long image continues at the top
     * of the next PDF page from the exact next source row (no overlap or omission).
     */
    fun addImage(bitmap: Bitmap) {
        val scale = PAGE_WIDTH / bitmap.width.toFloat()
        var sourceTop = 0
        while (sourceTop < bitmap.height) {
            if (currentPage == null) startPage()

            val availablePageHeight = PAGE_HEIGHT - y
            val availableSourceRows = (availablePageHeight / scale).toInt()
            if (availableSourceRows <= 0) {
                finishCurrentPage()
                continue
            }

            val sourceBottom = minOf(bitmap.height, sourceTop + availableSourceRows)
            val sourceRect = Rect(0, sourceTop, bitmap.width, sourceBottom)
            val destinationHeight = (sourceBottom - sourceTop) * scale
            val destinationRect = RectF(0f, y, PAGE_WIDTH, y + destinationHeight)
            requireNotNull(currentPage).canvas.drawBitmap(
                bitmap,
                sourceRect,
                destinationRect,
                imagePaint,
            )

            y += destinationHeight
            sourceTop = sourceBottom
            if (sourceTop < bitmap.height) finishCurrentPage()
        }
    }

    fun finish() = finishCurrentPage()

    private fun drawTextLine(line: String, paint: Paint, lineHeight: Float) {
        if (currentPage == null) startPage()
        if (y + lineHeight > PAGE_HEIGHT - TEXT_BOTTOM_MARGIN) {
            finishCurrentPage()
            startPage()
            y = TEXT_TOP_MARGIN
        }
        requireNotNull(currentPage).canvas.drawText(line, TEXT_MARGIN, y, paint)
        y += lineHeight
    }

    private fun startPage() {
        pageNumber += 1
        val info = PdfDocument.PageInfo.Builder(
            PAGE_WIDTH.toInt(),
            PAGE_HEIGHT.toInt(),
            pageNumber,
        ).create()
        currentPage = document.startPage(info)
        requireNotNull(currentPage).canvas.drawColor(Color.WHITE)
        y = 0f
    }

    private fun finishCurrentPage() {
        val page = currentPage ?: return
        document.finishPage(page)
        currentPage = null
        y = 0f
    }

    private companion object {
        const val PAGE_WIDTH = 595f
        const val PAGE_HEIGHT = 842f
        const val TEXT_MARGIN = 42f
        const val TEXT_TOP_MARGIN = 52f
        const val TEXT_BOTTOM_MARGIN = 48f
    }
}
