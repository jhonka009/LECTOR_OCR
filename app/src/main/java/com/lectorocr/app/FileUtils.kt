package com.lectorocr.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

enum class FileKind { IMAGE, PDF, DOCX, XLSX, UNSUPPORTED }

object FileUtils {

    const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    /** Tipos que ofrece el selector de archivos del sistema. */
    val MIME_TYPES = arrayOf("image/*", "application/pdf", DOCX_MIME, XLSX_MIME)

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")

    data class Cached(val file: File, val name: String, val kind: FileKind)

    fun detect(mime: String?, name: String): FileKind {
        val m = mime?.lowercase().orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            m.startsWith("image/") || ext in IMAGE_EXT -> FileKind.IMAGE
            m == "application/pdf" || ext == "pdf" -> FileKind.PDF
            m == DOCX_MIME || ext == "docx" -> FileKind.DOCX
            m == XLSX_MIME || ext == "xlsx" -> FileKind.XLSX
            else -> FileKind.UNSUPPORTED
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String {
        val fromProvider = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return fromProvider ?: uri.lastPathSegment ?: "archivo"
    }

    /**
     * Copia el contenido del Uri a la caché de la app. PdfRenderer necesita un
     * descriptor "seekable", y los Uri de otras apps no siempre lo son.
     */
    fun copyToCache(ctx: Context, uri: Uri): Cached {
        val name = displayName(ctx, uri)
        val kind = detect(ctx.contentResolver.getType(uri), name)
        if (kind == FileKind.UNSUPPORTED) {
            throw IllegalArgumentException(ctx.getString(R.string.err_unsupported))
        }
        val dir = File(ctx.cacheDir, "inbox").apply { deleteRecursively(); mkdirs() }
        val ext = when (kind) {
            FileKind.PDF -> "pdf"
            FileKind.DOCX -> "docx"
            FileKind.XLSX -> "xlsx"
            else -> "img"
        }
        val out = File(dir, "archivo.$ext")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IOException("No se pudo abrir el archivo")
        input.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        return Cached(out, name, kind)
    }
}
