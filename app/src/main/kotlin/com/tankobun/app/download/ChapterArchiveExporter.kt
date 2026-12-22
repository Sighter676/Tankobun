package com.tankobun.app.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.DocumentsContract
import android.text.Html
import com.tankobun.app.DownloadExportFormat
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

/** Exports completed internal downloads to a user-selected Android document tree. */
internal class ChapterArchiveExporter(
    private val context: Context,
    private val downloadPageDao: DownloadPageDao,
    private val mediaDao: MediaDao,
) {
    suspend fun export(
        job: DownloadJob,
        folderUriString: String,
        format: DownloadExportFormat,
    ): Uri = withContext(Dispatchers.IO) {
        require(folderUriString.isNotBlank()) { "Choose a download folder first" }
        val pages = downloadPageDao.pagesForJob(job.id).sortedBy { it.pageIndex }
        require(pages.isNotEmpty()) { "No saved pages were found for this chapter" }
        val pageFiles = pages.map { page ->
            File(page.filePath).takeIf { it.isFile && it.length() > 0L }
                ?: error("A downloaded page is missing. Retry the chapter download before exporting.")
        }
        val series = mediaDao.cachedMedia(job.mediaId)?.titleUserPreferred
            ?.takeIf { it.isNotBlank() } ?: "Manga " + job.mediaId
        val chapter = job.chapterName.ifBlank { "Chapter" }
        val suffix = job.id.filter { it.isLetterOrDigit() }.take(8).ifBlank { "chapter" }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
        val extension = if (format == DownloadExportFormat.CBZ) "cbz" else "pdf"
        val mimeType = if (format == DownloadExportFormat.CBZ) "application/vnd.comicbook+zip" else "application/pdf"
        val displayName = safeName(series) + " - " + safeName(chapter) + " - " + suffix + "-" + stamp + "." + extension
        val folderUri = Uri.parse(folderUriString)
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(folderUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(folderUri, treeId)
        val targetUri = requireNotNull(
            DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName),
        ) { "Android could not create the archive in the selected folder" }

        try {
            val output = requireNotNull(resolver.openOutputStream(targetUri, "w")) {
                "Android could not open the new archive for writing"
            }
            output.use {
                when (format) {
                    DownloadExportFormat.CBZ -> writeCbz(it, series, chapter, pages.zip(pageFiles))
                    DownloadExportFormat.PDF -> writePdf(it, chapter, pages.zip(pageFiles))
                }
            }
            targetUri
        } catch (error: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, targetUri) }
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
                val entryName = if (textPage) {
                    (index + 1).toString().padStart(4, '0') + ".txt"
                } else {
                    val extension = file.extension.lowercase(Locale.ROOT).takeIf { it in IMAGE_EXTENSIONS } ?: "jpg"
                    (index + 1).toString().padStart(4, '0') + "." + extension
                }
                zip.putNextEntry(ZipEntry(entryName))
                if (textPage) {
                    val block = NovelDocument.decodeBlock(file.readBytes())
                    zip.write(block.text.toByteArray(Charsets.UTF_8))
                } else {
                    file.inputStream().buffered().use { it.copyTo(zip) }
                }
                zip.closeEntry()
            }
        }
    }

    private fun writePdf(
        output: OutputStream,
        chapter: String,
        pages: List<Pair<com.tankobun.core.database.DownloadPageEntity, File>>,
    ) {
        val document = PdfDocument()
        try {
            val writer = PdfChapterWriter(document, chapter)
            pages.forEach { pair ->
                val page = pair.first
                val file = pair.second
                if (page.imageUrl.startsWith("novel-text:") || file.extension.equals("tknovel", true)) {
                    val block = NovelDocument.decodeBlock(file.readBytes())
                    if (!block.endOfChapter && block.text.isNotBlank()) {
                        writer.addParagraph(block.text, block.headingLevel)
                    }
                } else {
                    val bitmap = decodeSizedBitmap(file) ?: error("Could not decode a downloaded page image")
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

    private fun decodeSizedBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 2400) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }

    private fun safeName(value: String): String {
        val cleaned = value.trim()
            .replace("/", " ").replace("\\", " ").replace(":", " ")
            .replace("*", " ").replace("?", " ").replace('"', ' ')
            .replace("<", " ").replace(">", " ").replace("|", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
        return cleaned.ifBlank { "Chapter" }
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
    private val chapterTitle: String,
) {
    private var pageNumber = 0
    private var currentPage: PdfDocument.Page? = null
    private var y = 56f
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.DKGRAY
        textSize = 10f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 11.5f
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
    }
    private val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GRAY
        textSize = 9f
        textAlign = Paint.Align.RIGHT
    }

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
        if (headingLevel > 0) y += 8f
        val lineHeight = paint.fontSpacing.coerceAtLeast(14f)
        val maxWidth = PAGE_WIDTH - (PAGE_MARGIN * 2)
        var line = StringBuilder()
        plain.split(Regex("\\s+")).forEach { word ->
            val candidate = if (line.isEmpty()) word else line.toString() + " " + word
            if (paint.measureText(candidate) > maxWidth && line.isNotEmpty()) {
                drawTextLine(line.toString(), paint, lineHeight)
                line = StringBuilder(word)
            } else {
                if (line.isNotEmpty()) line.append(' ')
                line.append(word)
            }
        }
        if (line.isNotEmpty()) drawTextLine(line.toString(), paint, lineHeight)
        y += if (headingLevel > 0) 12f else 10f
    }

    fun addImage(bitmap: Bitmap) {
        finishCurrentPage()
        startPage()
        val canvas = requireNotNull(currentPage).canvas
        val usableWidth = PAGE_WIDTH - PAGE_MARGIN * 2
        val usableHeight = PAGE_HEIGHT - 92f
        val scale = minOf(usableWidth / bitmap.width.toFloat(), usableHeight / bitmap.height.toFloat())
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val left = (PAGE_WIDTH - width) / 2f
        val top = 46f + (usableHeight - height) / 2f
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), Paint(Paint.FILTER_BITMAP_FLAG))
        finishCurrentPage()
    }

    fun finish() = finishCurrentPage()

    private fun drawTextLine(line: String, paint: Paint, lineHeight: Float) {
        if (currentPage == null) startPage()
        if (y + lineHeight > PAGE_HEIGHT - 48f) {
            finishCurrentPage()
            startPage()
        }
        requireNotNull(currentPage).canvas.drawText(line, PAGE_MARGIN, y, paint)
        y += lineHeight
    }

    private fun startPage() {
        pageNumber += 1
        val info = PdfDocument.PageInfo.Builder(PAGE_WIDTH.toInt(), PAGE_HEIGHT.toInt(), pageNumber).create()
        currentPage = document.startPage(info)
        requireNotNull(currentPage).canvas.drawText(chapterTitle, PAGE_MARGIN, 30f, titlePaint)
        y = 58f
    }

    private fun finishCurrentPage() {
        val page = currentPage ?: return
        page.canvas.drawText(pageNumber.toString(), PAGE_WIDTH - PAGE_MARGIN, PAGE_HEIGHT - 24f, footerPaint)
        document.finishPage(page)
        currentPage = null
    }

    private companion object {
        const val PAGE_WIDTH = 595f
        const val PAGE_HEIGHT = 842f
        const val PAGE_MARGIN = 40f
    }
}
