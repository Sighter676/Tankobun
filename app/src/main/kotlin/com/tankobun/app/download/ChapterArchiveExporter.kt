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

/** Exports completed downloads into compact, portable chapter files. */
internal class ChapterArchiveExporter(
    private val context: Context,
    private val downloadPageDao: DownloadPageDao,
    private val mediaDao: MediaDao,
) {
    /**
     * A CBZ stays one file. Large PDFs are split into smaller numbered files,
     * and each part carries the original chapter name in its header.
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

        val pdfParts = if (format == DownloadExportFormat.PDF) {
            pages.indices.toList().chunked(PDF_SOURCE_PAGES_PER_PART)
        } else {
            listOf(pages.indices.toList())
        }
        val totalParts = pdfParts.size
        val createdUris = mutableListOf<Uri>()

        try {
            pdfParts.forEachIndexed { partZeroIndex, indexes ->
                val partNumber = partZeroIndex + 1
                val partSuffix = if (format == DownloadExportFormat.PDF && totalParts > 1) {
                    " - Partie " + partNumber.toString().padStart(2, '0')
                } else {
                    ""
                }
                val extension = if (format == DownloadExportFormat.CBZ) "cbz" else "pdf"
                val mimeType = if (format == DownloadExportFormat.CBZ) {
                    "application/vnd.comicbook+zip"
                } else {
                    "application/pdf"
                }
                val displayName = safeName(series) + " - " + safeName(chapter) +
                    partSuffix + " - " + suffix + "-" + stamp + "." + extension
                val targetUri = requireNotNull(
                    DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName),
                ) { "Android could not create the archive in the selected folder" }
                createdUris += targetUri

                val output = requireNotNull(resolver.openOutputStream(targetUri, "w")) {
                    "Android could not open the new archive for writing"
                }
                output.use {
                    val selectedPages = indexes.map { index -> pages[index] to pageFiles[index] }
                    when (format) {
                        DownloadExportFormat.CBZ -> writeCbz(it, series, chapter, selectedPages)
                        DownloadExportFormat.PDF -> {
                            val partTitle = if (totalParts > 1) {
                                "$chapter — Partie $partNumber/$totalParts"
                            } else {
                                chapter
                            }
                            writePdf(it, partTitle, selectedPages)
                        }
                    }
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
                    val optimized = DownloadedImageOptimizer.optimize(file.readBytes(), file.extension)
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
        chapterTitle: String,
        pages: List<Pair<com.tankobun.core.database.DownloadPageEntity, File>>,
    ) {
        val document = PdfDocument()
        try {
            val writer = PdfChapterWriter(document, chapterTitle)
            pages.forEach { pair ->
                val page = pair.first
                val file = pair.second
                if (page.imageUrl.startsWith("novel-text:") || file.extension.equals("tknovel", true)) {
                    val block = NovelDocument.decodeBlock(file.readBytes())
                    if (!block.endOfChapter && block.text.isNotBlank()) {
                        writer.addParagraph(block.text, block.headingLevel)
                    }
                } else {
                    val optimized = DownloadedImageOptimizer.optimize(file.readBytes(), file.extension)
                    val bitmap = decodeSizedBitmap(optimized.bytes)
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

    private fun decodeSizedBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        // Do not shrink long webtoon strips: PdfChapterWriter slices them vertically.
        val tallStrip = bounds.outHeight.toFloat() / bounds.outWidth.toFloat() > 2.4f
        if (!tallStrip) {
            val edge = maxOf(bounds.outWidth, bounds.outHeight)
            while (edge / (sample * 2) >= PDF_IMAGE_MAX_EDGE) sample *= 2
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
        const val PDF_SOURCE_PAGES_PER_PART = 24
        const val PDF_IMAGE_MAX_EDGE = 2400
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif")
    }
}

private class PdfChapterWriter(
    private val document: PdfDocument,
    private val chapterTitle: String,
) {
    private var pageNumber = 0
    private var currentPage: PdfDocument.Page? = null
    private var y = 68f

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
        if (headingLevel > 0) y += 8f
        val lineHeight = paint.fontSpacing.coerceAtLeast(14f)
        val maxWidth = PAGE_WIDTH - (PAGE_MARGIN * 2)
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

    fun addImage(bitmap: Bitmap) {
        val tallStrip = bitmap.height.toFloat() / bitmap.width.toFloat() > 2.4f
        if (!tallStrip) {
            drawImagePage(bitmap)
            return
        }

        // Split very long webtoon images into sequential slices. A small overlap avoids
        // losing a line of artwork or dialogue at the transition between two PDF pages.
        val sliceHeight = (bitmap.width * CONTENT_HEIGHT / CONTENT_WIDTH).toInt().coerceAtLeast(1)
        val overlap = maxOf(12, bitmap.width / 100)
        var top = 0
        while (top < bitmap.height) {
            val cropTop = if (top == 0) 0 else (top - overlap).coerceAtLeast(0)
            val cropBottom = minOf(bitmap.height, top + sliceHeight)
            val slice = Bitmap.createBitmap(bitmap, 0, cropTop, bitmap.width, cropBottom - cropTop)
            try {
                drawImagePage(slice)
            } finally {
                slice.recycle()
            }
            top = cropBottom
        }
    }

    fun finish() = finishCurrentPage()

    private fun drawImagePage(bitmap: Bitmap) {
        finishCurrentPage()
        startPage()
        val canvas = requireNotNull(currentPage).canvas
        canvas.drawColor(Color.WHITE)
        val scale = minOf(
            CONTENT_WIDTH / bitmap.width.toFloat(),
            CONTENT_HEIGHT / bitmap.height.toFloat(),
        )
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val left = (PAGE_WIDTH - width) / 2f
        val top = CONTENT_TOP + (CONTENT_HEIGHT - height) / 2f
        val destination = RectF(left, top, left + width, top + height)

        // Explicitly clip to the safe content rectangle, after fitting the whole image.
        // This prevents a page edge from being accidentally cut by the PDF canvas.
        canvas.save()
        canvas.clipRect(CONTENT_RECT)
        canvas.drawBitmap(bitmap, null, destination, imagePaint)
        canvas.restore()
        finishCurrentPage()
    }

    private fun drawTextLine(line: String, paint: Paint, lineHeight: Float) {
        if (currentPage == null) startPage()
        if (y + lineHeight > PAGE_HEIGHT - FOOTER_BOTTOM) {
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
        val canvas = requireNotNull(currentPage).canvas
        canvas.drawColor(Color.WHITE)
        val maxTitleWidth = PAGE_WIDTH - PAGE_MARGIN * 2
        val measuredWidth = titlePaint.measureText(chapterTitle)
        val textScale = if (measuredWidth > maxTitleWidth) maxTitleWidth / measuredWidth else 1f
        canvas.save()
        canvas.scale(textScale, 1f, PAGE_MARGIN, 0f)
        canvas.drawText(chapterTitle, PAGE_MARGIN, 30f, titlePaint)
        canvas.restore()
        y = 66f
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
        const val PAGE_MARGIN = 32f
        const val CONTENT_TOP = 48f
        const val FOOTER_BOTTOM = 42f
        const val CONTENT_WIDTH = PAGE_WIDTH - PAGE_MARGIN * 2
        const val CONTENT_HEIGHT = PAGE_HEIGHT - CONTENT_TOP - FOOTER_BOTTOM
        val CONTENT_RECT = RectF(PAGE_MARGIN, CONTENT_TOP, PAGE_WIDTH - PAGE_MARGIN, PAGE_HEIGHT - FOOTER_BOTTOM)
    }
}
