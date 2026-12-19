package com.lectorocr.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

object PdfUtils {

    fun renderPage(renderer: PdfRenderer, index: Int, targetWidth: Int): Bitmap {
        val page = renderer.openPage(index)
        try {
            val height = (targetWidth.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetWidth, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE) // PdfRenderer no pinta el fondo
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            page.close()
        }
    }

    /**
     * Rasteriza cada página y le aplica OCR. Funciona tanto con PDFs escaneados
     * como con PDFs digitales (el texto se "lee" de la imagen renderizada).
     */
    suspend fun extractText(
        file: File,
        ocr: OcrEngine,
        targetWidth: Int = 1600,
        onProgress: suspend (page: Int, total: Int) -> Unit
    ): String = withContext(Dispatchers.Default) {
        val sb = StringBuilder()
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val renderer = PdfRenderer(pfd)
            try {
                val total = renderer.pageCount
                for (i in 0 until total) {
                    ensureActive()
                    withContext(Dispatchers.Main) { onProgress(i + 1, total) }
                    val bmp = renderPage(renderer, i, targetWidth)
                    try {
                        sb.append(ocr.recognize(bmp)).append("\n\n")
                    } finally {
                        bmp.recycle()
                    }
                }
            } finally {
                renderer.close()
            }
        } finally {
            pfd.close()
        }
        sb.toString().trim()
    }
}
