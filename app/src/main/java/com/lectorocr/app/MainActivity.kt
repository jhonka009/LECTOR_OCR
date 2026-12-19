package com.lectorocr.app

import android.content.Intent
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.lectorocr.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var tts: TtsController

    private val ocrDelegate = lazy { OcrEngine() }
    private val ocr by ocrDelegate

    private var loadJob: Job? = null
    private var pdfAdapter: PdfPagesAdapter? = null
    private var sheets: List<XlsxParser.Sheet> = emptyList()

    private val languages = listOf(
        "Español" to Locale.forLanguageTag("es-CO"),
        "English" to Locale.US,
        "Idioma del dispositivo" to Locale.getDefault()
    )

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) loadUri(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        tts = TtsController(this, ::onTtsState, ::toast)
        setupUi()
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        tts.shutdown()
        if (ocrDelegate.isInitialized()) ocr.close()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI

    private fun setupUi() {
        b.pdfRecycler.layoutManager = LinearLayoutManager(this)
        b.btnOpen.setOnClickListener { openDocument.launch(FileUtils.MIME_TYPES) }

        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val showText = tab.position == 1
                b.viewerPanel.isVisible = !showText
                b.textEdit.isVisible = showText
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        b.langSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, languages.map { it.first }
        )
        b.langSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                tts.setLocale(languages[position].second)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        b.sheetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                renderSheet(position)
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        b.speedBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) =
                updateSpeed(progress)
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        updateSpeed(b.speedBar.progress)

        b.btnPlay.setOnClickListener {
            if (tts.state == TtsController.State.PAUSED) {
                tts.resume()
            } else {
                val text = b.textEdit.text.toString().trim()
                if (text.isEmpty()) toast(getString(R.string.no_text)) else tts.speak(text)
            }
        }
        b.btnPause.setOnClickListener { tts.pause() }
        b.btnStop.setOnClickListener { tts.stop() }
        onTtsState(TtsController.State.IDLE)
        showOnly(b.emptyHint)
    }

    private fun updateSpeed(progress: Int) {
        val rate = 0.5f + progress * 0.1f   // 0.5x .. 2.5x
        b.speedLabel.text = getString(R.string.speed_fmt, rate)
        if (::tts.isInitialized) tts.setRate(rate)
    }

    private fun onTtsState(state: TtsController.State) {
        b.btnPlay.isEnabled = state != TtsController.State.SPEAKING
        b.btnPause.isEnabled = state == TtsController.State.SPEAKING
        b.btnStop.isEnabled = state != TtsController.State.IDLE
        b.btnPlay.setText(if (state == TtsController.State.PAUSED) R.string.resume else R.string.play)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun setBusy(busy: Boolean, msg: String = "") {
        b.busyBar.isVisible = busy
        b.busyText.text = msg
    }

    private fun showOnly(v: View) {
        listOf(b.emptyHint, b.imageView, b.pdfRecycler, b.wordScroll, b.excelContainer)
            .forEach { it.isVisible = it === v }
    }

    // ------------------------------------------------- Recepción de archivos

    private fun handleIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            else -> null
        }
        if (uri != null) loadUri(uri)
    }

    private fun releaseViewers() {
        pdfAdapter?.let { adapter ->
            b.pdfRecycler.adapter = null
            lifecycleScope.launch { adapter.close() }
        }
        pdfAdapter = null
        b.imageView.setImageDrawable(null)
        b.wordText.text = ""
        b.excelTable.removeAllViews()
        sheets = emptyList()
        showOnly(b.emptyHint)
    }

    private fun loadUri(uri: Uri) {
        loadJob?.cancel()
        tts.stop()
        loadJob = lifecycleScope.launch {
            try {
                setBusy(true, getString(R.string.opening))
                releaseViewers()
                b.textEdit.setText("")

                val cached = withContext(Dispatchers.IO) { FileUtils.copyToCache(applicationContext, uri) }
                b.fileName.text = cached.name

                val text = when (cached.kind) {
                    FileKind.IMAGE -> loadImage(cached.file)
                    FileKind.PDF -> loadPdf(cached.file)
                    FileKind.DOCX -> loadDocx(cached.file)
                    FileKind.XLSX -> loadXlsx(cached.file)
                    FileKind.UNSUPPORTED -> ""
                }
                b.textEdit.setText(text)
                if (text.isBlank()) toast(getString(R.string.no_text_found))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(e.message ?: getString(R.string.error_generic))
            } finally {
                if (isActive) setBusy(false)
            }
        }
    }

    // ------------------------------------------------------ Por tipo de archivo

    private suspend fun loadImage(file: File): String {
        val bmp = withContext(Dispatchers.IO) { BitmapUtils.decodeScaled(file) }
            ?: throw IOException(getString(R.string.err_image))
        b.imageView.setImageBitmap(bmp)
        showOnly(b.imageView)
        setBusy(true, getString(R.string.ocr_running))
        return ocr.recognize(bmp)
    }

    private suspend fun loadPdf(file: File): String {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(pfd)
        } catch (e: Exception) {
            pfd.close()
            throw IOException(getString(R.string.err_pdf))
        }
        val adapter = PdfPagesAdapter(renderer, pfd, resources.displayMetrics.widthPixels, lifecycleScope)
        pdfAdapter = adapter
        b.pdfRecycler.adapter = adapter
        showOnly(b.pdfRecycler)

        return PdfUtils.extractText(file, ocr) { page, total ->
            setBusy(true, getString(R.string.ocr_page, page, total))
        }
    }

    private suspend fun loadDocx(file: File): String {
        val paragraphs = withContext(Dispatchers.IO) { DocxParser.parse(file) }
        b.wordText.text = paragraphs.joinToString("\n\n")
        showOnly(b.wordScroll)
        return paragraphs.joinToString("\n")
    }

    private suspend fun loadXlsx(file: File): String {
        val parsed = withContext(Dispatchers.IO) { XlsxParser.parse(file) }
        sheets = parsed
        b.sheetSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, parsed.map { it.name }
        )
        b.sheetSpinner.setSelection(0)
        showOnly(b.excelContainer)
        renderSheet(0)
        return XlsxParser.toSpeechText(parsed)
    }

    private fun renderSheet(index: Int) {
        val sheet = sheets.getOrNull(index) ?: return
        b.excelTable.removeAllViews()
        val d = resources.displayMetrics.density
        val pad = (6 * d).toInt()
        val minW = (80 * d).toInt()
        val maxW = (220 * d).toInt()
        sheet.rows.take(MAX_VIEW_ROWS).forEachIndexed { r, row ->
            val tr = TableRow(this)
            row.forEach { cell ->
                tr.addView(TextView(this).apply {
                    text = cell
                    setPadding(pad, pad, pad, pad)
                    minWidth = minW
                    maxWidth = maxW
                    setBackgroundResource(R.drawable.cell_border)
                    if (r == 0) setTypeface(typeface, Typeface.BOLD)
                })
            }
            b.excelTable.addView(tr)
        }
    }

    private companion object {
        const val MAX_VIEW_ROWS = 500   // el visor muestra 500 filas; el TTS lee todas (hasta 5000)
    }
}
