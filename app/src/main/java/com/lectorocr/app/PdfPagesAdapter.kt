package com.lectorocr.app

import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Visor de PDF: una página por ítem. PdfRenderer solo admite una página abierta a la vez, por eso el Mutex. */
class PdfPagesAdapter(
    private val renderer: PdfRenderer,
    private val pfd: ParcelFileDescriptor,
    private val widthPx: Int,
    private val scope: CoroutineScope
) : RecyclerView.Adapter<PdfPagesAdapter.VH>() {

    class VH(val image: ImageView) : RecyclerView.ViewHolder(image) {
        var job: Job? = null
    }

    private val mutex = Mutex()
    @Volatile private var closed = false
    private val pages = renderer.pageCount

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val iv = ImageView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12 }
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFFFFFFFF.toInt())
        }
        return VH(iv)
    }

    override fun getItemCount() = pages

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.job?.cancel()
        holder.image.setImageDrawable(null)
        holder.image.minimumHeight = (widthPx * 1.4f).toInt() // alto provisional mientras renderiza
        holder.job = scope.launch {
            val bmp = mutex.withLock {
                if (closed) null
                else withContext(Dispatchers.Default) { PdfUtils.renderPage(renderer, position, widthPx) }
            }
            if (bmp != null) {
                holder.image.minimumHeight = 0
                holder.image.setImageBitmap(bmp)
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.job?.cancel()
    }

    suspend fun close() {
        mutex.withLock {
            closed = true
            runCatching { renderer.close() }
            runCatching { pfd.close() }
        }
    }
}
