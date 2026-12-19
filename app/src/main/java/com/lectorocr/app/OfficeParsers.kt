package com.lectorocr.app

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

private fun newParser(input: InputStream): XmlPullParser =
    Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(input, null)
    }

private val XmlPullParser.local: String get() = (name ?: "").substringAfter(':')

private fun XmlPullParser.attr(localName: String): String? {
    for (i in 0 until attributeCount) {
        if (getAttributeName(i).substringAfter(':') == localName) return getAttributeValue(i)
    }
    return null
}

/** Lector ligero de .docx (sin Apache POI): extrae el texto de word/document.xml por párrafos. */
object DocxParser {

    fun parse(file: File): List<String> {
        return ZipFile(file).use { zip ->
            val entry = zip.getEntry("word/document.xml")
                ?: throw IOException("Archivo .docx no válido")
            zip.getInputStream(entry).use { parseDocument(it) }
        }
    }

    private fun parseDocument(input: InputStream): List<String> {
        val p = newParser(input)
        val paragraphs = mutableListOf<String>()
        val sb = StringBuilder()
        var inText = false
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (p.local) {
                    "t" -> inText = true
                    "tab" -> sb.append('\t')
                    "br" -> sb.append('\n')
                }
                XmlPullParser.TEXT -> if (inText) sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.local) {
                    "t" -> inText = false
                    "p" -> {
                        val t = sb.toString().trim()
                        if (t.isNotEmpty()) paragraphs.add(t)
                        sb.clear()
                    }
                }
            }
            event = p.next()
        }
        return paragraphs
    }
}

/** Lector ligero de .xlsx: hojas, cadenas compartidas y celdas. Las fechas se muestran como número de serie. */
object XlsxParser {

    data class Sheet(val name: String, val rows: List<List<String>>)

    private const val MAX_ROWS = 5000

    fun parse(file: File): List<Sheet> {
        return ZipFile(file).use { zip ->
            val shared = zip.getEntry("xl/sharedStrings.xml")
                ?.let { e -> zip.getInputStream(e).use { parseSharedStrings(it) } } ?: emptyList()

            val workbook = zip.getEntry("xl/workbook.xml")
                ?: throw IOException("Archivo .xlsx no válido")
            val sheetRefs = zip.getInputStream(workbook).use { parseWorkbook(it) }

            val rels = zip.getEntry("xl/_rels/workbook.xml.rels")
                ?.let { e -> zip.getInputStream(e).use { parseRels(it) } } ?: emptyMap()

            val result = mutableListOf<Sheet>()
            for ((index, ref) in sheetRefs.withIndex()) {
                val target = rels[ref.second]?.let { normalize(it) }
                    ?: "xl/worksheets/sheet${index + 1}.xml"
                val entry = zip.getEntry(target) ?: continue
                val rows = zip.getInputStream(entry).use { parseSheet(it, shared) }
                result.add(Sheet(ref.first, rows))
            }
            if (result.isEmpty()) throw IOException("El libro no contiene hojas legibles")
            result.toList()
        }
    }

    /** Texto para TTS: "Hoja X." y cada fila como frase. */
    fun toSpeechText(sheets: List<Sheet>): String = buildString {
        for (s in sheets) {
            append("Hoja ").append(s.name).append(".\n")
            for (row in s.rows) {
                val cells = row.filter { it.isNotBlank() }
                if (cells.isNotEmpty()) append(cells.joinToString(", ")).append(".\n")
            }
            append("\n")
        }
    }

    private fun normalize(target: String): String {
        val t = target.trimStart('/')
        return if (target.startsWith("/")) t else "xl/$t"
    }

    private fun parseWorkbook(input: InputStream): List<Pair<String, String>> {
        val p = newParser(input)
        val out = mutableListOf<Pair<String, String>>()
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && p.local == "sheet") {
                val name = p.attr("name") ?: "Hoja${out.size + 1}"
                val rid = p.attr("id") ?: ""
                out.add(name to rid)
            }
            event = p.next()
        }
        return out
    }

    private fun parseRels(input: InputStream): Map<String, String> {
        val p = newParser(input)
        val out = mutableMapOf<String, String>()
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && p.local == "Relationship") {
                val id = p.attr("Id")
                val target = p.attr("Target")
                if (id != null && target != null) out[id] = target
            }
            event = p.next()
        }
        return out
    }

    private fun parseSharedStrings(input: InputStream): List<String> {
        val p = newParser(input)
        val list = ArrayList<String>()
        val sb = StringBuilder()
        var inT = false
        var inPhonetic = false
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (p.local) {
                    "si" -> sb.clear()
                    "t" -> inT = true
                    "rPh" -> inPhonetic = true
                }
                XmlPullParser.TEXT -> if (inT && !inPhonetic) sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.local) {
                    "t" -> inT = false
                    "rPh" -> inPhonetic = false
                    "si" -> list.add(sb.toString())
                }
            }
            event = p.next()
        }
        return list
    }

    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) {
            if (ch.isLetter()) n = n * 26 + (ch.uppercaseChar() - 'A' + 1) else break
        }
        return n - 1
    }

    private fun parseSheet(input: InputStream, shared: List<String>): List<List<String>> {
        val p = newParser(input)
        val cells = ArrayList<Triple<Int, Int, String>>()
        var row = -1
        var col = -1
        var type: String? = null
        var inV = false
        var inT = false
        val sb = StringBuilder()
        var maxCol = 0

        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (p.local) {
                    "row" -> {
                        row = p.attr("r")?.toIntOrNull()?.minus(1) ?: (row + 1)
                        col = -1
                    }
                    "c" -> {
                        val ref = p.attr("r")
                        col = if (ref != null) colIndex(ref) else col + 1
                        type = p.attr("t")
                        sb.clear()
                    }
                    "v" -> inV = true
                    "t" -> inT = true
                }
                XmlPullParser.TEXT -> if (inV || inT) sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.local) {
                    "v" -> inV = false
                    "t" -> inT = false
                    "c" -> {
                        val raw = sb.toString()
                        val value = when (type) {
                            "s" -> shared.getOrElse(raw.trim().toIntOrNull() ?: -1) { "" }
                            "b" -> if (raw.trim() == "1") "VERDADERO" else "FALSO"
                            else -> raw
                        }
                        if (value.isNotBlank() && row in 0 until MAX_ROWS && col >= 0) {
                            cells.add(Triple(row, col, value))
                            if (col + 1 > maxCol) maxCol = col + 1
                        }
                    }
                }
            }
            event = p.next()
        }

        if (cells.isEmpty()) return emptyList()
        val rowCount = cells.maxOf { it.first } + 1
        val grid = List(rowCount) { MutableList(maxCol) { "" } }
        for ((r, c, v) in cells) grid[r][c] = v
        return grid
    }
}
