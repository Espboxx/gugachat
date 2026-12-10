package com.gugachat.app.domain.chat

import com.gugachat.app.core.util.StreamZipUtils
import com.gugachat.app.core.util.StreamZipUtils.readTruncatedBytes
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.min

data class PdfExtractionResult(
    val text: String,
    val pageCount: Int,
    val truncated: Boolean = false,
)

data class ExtractedFileContent(
    val text: String,
    val charCount: Int,
    val estimatedTokens: Int,
    val pageCount: Int = 0,
    val previewSnippet: String = "",
    val isLikelyScannedPdf: Boolean = false,
    val truncatedAtExtraction: Boolean = false,
    val extractionNote: String = "",
    val detectedMimeType: String = "",
)

object FileTextExtractor {
    const val MAX_EXTRACTED_CHARS = 1_500_000
    const val MIME_PDF = "application/pdf"
    const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    const val MIME_EPUB = "application/epub+zip"
    const val MIME_ODT = "application/vnd.oasis.opendocument.text"
    const val MIME_RTF = "application/rtf"
    const val MIME_HTML = "text/html"

    private const val MAX_ZIP_ENTRY_BYTES = 20 * 1024 * 1024
    private const val MAX_XLSX_ROWS_PER_SHEET = 3_000
    private const val MAX_XLSX_SHEETS = 20
    private const val BINARY_SAMPLE_BYTES = 8_192

    private val SCRIPT_STYLE_RE = Regex("(?is)<(script|style|noscript|svg)[^>]*>.*?</\\1>")
    private val HTML_HEADING_RE = Regex("(?is)<h([1-4])\\b[^>]*>(.*?)</h\\1>")
    private val BLOCK_TAG_RE = Regex("(?i)</?(p|div|br|li|tr|h[1-6]|section|article|blockquote|hr|pre)[^>]*>")
    private val ANY_TAG_RE = Regex("<[^>]+>")
    private val MULTI_BLANK_LINES_RE = Regex("\\n{3,}")
    private val NUMERIC_ENTITY_RE = Regex("&#(\\d+);")
    private val HEX_ENTITY_RE = Regex("&#[xX]([0-9a-fA-F]+);")
    private val WHITESPACE_COLLAPSE_RE = Regex("\\s+")
    private val TRAILING_XML_NUMBER_RE = Regex("(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val DOCX_HEADING_STYLE_RE = Regex("^(?:heading|标题)\\s*[_-]?\\s*([1-6])$", RegexOption.IGNORE_CASE)
    private val HTML_DOC_PREFIX_RE = Regex("^\\s*(?:<!doctype\\s+html\\b|<html\\b|<head\\b|<meta\\b|<body\\b)", RegexOption.IGNORE_CASE)

    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
    )
    private val UTF16LE_ENCRYPTED_PACKAGE = "EncryptedPackage".toByteArray(Charsets.UTF_16LE)
    private val UTF16LE_ENCRYPTION_INFO = "EncryptionInfo".toByteArray(Charsets.UTF_16LE)

    private val KNOWN_TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "jsonl", "ndjson", "yaml", "yml", "xml", "csv", "tsv",
        "log", "ini", "cfg", "conf", "toml", "env", "properties", "sql", "graphql", "proto",
        "html", "htm", "xhtml", "css", "scss", "less", "js", "mjs", "cjs", "jsx", "ts", "tsx",
        "py", "kt", "kts", "java", "c", "cc", "cpp", "cxx", "h", "hpp", "cs", "go", "rs", "rb",
        "php", "swift", "dart", "scala", "lua", "sh", "bash", "zsh", "bat", "ps1", "r", "m",
        "vue", "svelte", "gradle", "cmake", "dockerfile", "makefile", "tex", "rst", "srt", "vtt",
        "ass", "lrc", "diff", "patch",
    )

    private val KNOWN_BINARY_EXTENSIONS = setOf(
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "exe", "dll", "so", "dmg", "iso",
        "mp3", "wav", "flac", "aac", "ogg", "m4a", "mp4", "mkv", "mov", "avi", "webm", "flv",
        "ttf", "otf", "woff", "woff2", "db", "sqlite", "bin", "class", "jar", "dex",
    )

    private val RTF_SKIP_DESTINATIONS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object",
        "header", "headerl", "headerr", "headerf",
        "footer", "footerl", "footerr", "footerf",
        "listtable", "listoverridetable", "revtbl", "rsidtbl", "generator",
        "themedata", "colorschememapping", "latentstyles", "datastore",
        "xmlnstbl", "mmathpr", "shppict", "nonshppict", "bkmkstart", "bkmkend", "fldinst",
    )

    private enum class ZipDocKind {
        DOCX,
        XLSX,
        PPTX,
        EPUB,
        ODT,
        UNKNOWN,
    }

    private data class ZipSnapshot(
        val lowerPaths: Set<String>,
        val entriesByLowerPath: Map<String, ByteArray>,
    )

    private data class RtfGroupState(
        var uc: Int = 1,
        var skip: Boolean = false,
    )

    fun extensionOf(fileName: String): String {
        val clean = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        val dot = clean.lastIndexOf('.')
        if (dot <= 0 || dot >= clean.lastIndex) return ""
        return clean.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun resolveEffectiveExtension(fileName: String, mimeType: String): String {
        val lowerMime = mimeType.lowercase(Locale.ROOT).substringBefore(';').trim()
        val fromMime = when {
            lowerMime == MIME_PDF -> "pdf"
            lowerMime.contains("wordprocessingml") -> "docx"
            lowerMime == "application/msword" -> "doc"
            lowerMime == MIME_RTF || lowerMime == "text/rtf" -> "rtf"
            lowerMime.contains("opendocument.text") -> "odt"
            lowerMime.contains("spreadsheetml") -> "xlsx"
            lowerMime.contains("presentationml") -> "pptx"
            lowerMime == MIME_EPUB -> "epub"
            else -> ""
        }
        if (fromMime.isNotEmpty()) return fromMime
        return extensionOf(fileName)
    }

    fun isImageFile(fileName: String, mimeType: String): Boolean {
        if (mimeType.lowercase(Locale.ROOT).startsWith("image/")) return true
        return extensionOf(fileName) in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    }

    fun isImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            return true
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) {
            return true
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return true
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return true
        }
        return false
    }

    fun extractFromBytes(
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
        pdfExtractor: ((ByteArray) -> PdfExtractionResult)? = null,
    ): ExtractedFileContent {
        val ext = extensionOf(fileName)
        val lowerMime = mimeType.lowercase(Locale.ROOT)

        // 1. Content-first magic-byte detection (immune to wrong/missing extensions or MIME types)
        if (hasPdfMagic(bytes)) {
            return extractPdfContent(bytes, pdfExtractor)
        }
        if (StreamZipUtils.isZipBytes(bytes)) {
            return extractFromZipBytes(bytes, ext, lowerMime)
        }
        if (hasOle2Magic(bytes)) {
            if (isEncryptedOle2Ooxml(bytes)) {
                throw IllegalArgumentException("该文档已加密（受密码保护），请先解除密码保护后再导入")
            }
            throw IllegalArgumentException(
                "暂不支持旧版二进制 Office 格式（如 .doc / .wps / .xls / .ppt），请先另存为 .docx / .xlsx / .pptx 或 .pdf 后导入",
            )
        }
        if (hasRtfMagic(bytes)) {
            return extractRtf(bytes)
        }

        // 2. Explicit PDF extension/MIME fallback (keeps mock/non-magic PDF unit tests compatible)
        if (ext == "pdf" || lowerMime == MIME_PDF) {
            return extractPdfContent(bytes, pdfExtractor)
        }

        if (ext in KNOWN_BINARY_EXTENSIONS && ext !in KNOWN_TEXT_EXTENSIONS) {
            throw IllegalArgumentException("暂不支持直接解析 .$ext 二进制文件")
        }

        // 3. Unconditional binary guard (never bypassed by text extensions or xml/text MIME)
        if (looksBinary(bytes)) {
            if (ext in setOf("docx", "xlsx", "pptx", "epub", "odt")) {
                throw IllegalArgumentException("无效的 ${ext.uppercase(Locale.ROOT)} 文件（文件已损坏或格式不受支持）")
            }
            throw IllegalArgumentException("无法提取该二进制文件文本内容")
        }

        // 4. Text decoding & structured text-format detection
        val decoded = decodeTextSmart(bytes)

        if (looksLikeWordXml(decoded)) {
            val wordXml = extractWordXmlText(bytes)
            if (wordXml != null) return wordXml
        }

        if (ext in setOf("html", "htm", "xhtml") || lowerMime.contains(MIME_HTML) ||
            (ext in setOf("doc", "docx", "wps") && looksLikeHtml(decoded))
        ) {
            return finalizeContent(extractHtml(decoded), detectedMimeType = MIME_HTML)
        }

        if (ext == "docx" || lowerMime.contains("wordprocessingml")) {
            throw IllegalArgumentException("无效的 DOCX 文件（缺少 document.xml）")
        }
        if (ext == "xlsx" || lowerMime.contains("spreadsheetml")) {
            throw IllegalArgumentException("无效的 XLSX 文件（未找到工作表）")
        }
        if (ext == "pptx" || lowerMime.contains("presentationml")) {
            throw IllegalArgumentException("无效的 PPTX 文件（未找到幻灯片）")
        }
        if (ext == "epub" || lowerMime == MIME_EPUB) {
            throw IllegalArgumentException("无效的 EPUB 文件（未找到正文内容）")
        }
        if (ext == "odt" || lowerMime.contains("opendocument.text")) {
            throw IllegalArgumentException("无效的 ODT 文件（缺少 content.xml）")
        }

        if ((ext == "json" || lowerMime.contains("json")) && decoded.contains("\"uu-game-save\"")) {
            val distilled = UuSaveCodec.formatAsAttachmentMarkdown(decoded, fileName)
            if (!distilled.isNullOrBlank()) {
                return finalizeContent(
                    rawText = distilled,
                    note = "UU 互动文游存档（已智能提炼，去除冗余元数据）",
                )
            }
        }
        return finalizeContent(decoded)
    }

    private fun extractPdfContent(
        bytes: ByteArray,
        pdfExtractor: ((ByteArray) -> PdfExtractionResult)?,
    ): ExtractedFileContent {
        val pdfRes = pdfExtractor?.invoke(bytes)
            ?: throw IllegalArgumentException("PDF parser unavailable")
        val cleaned = normalizeText(pdfRes.text)
        val nonWs = cleaned.count { !it.isWhitespace() }
        if (nonWs < 40 && pdfRes.pageCount > 0) {
            return ExtractedFileContent(
                text = cleaned,
                charCount = cleaned.length,
                estimatedTokens = ContextBuilder.estimateTextTokens(cleaned),
                pageCount = pdfRes.pageCount,
                previewSnippet = cleaned.take(180),
                isLikelyScannedPdf = true,
                truncatedAtExtraction = pdfRes.truncated,
                extractionNote = "扫描版 PDF（共 ${pdfRes.pageCount} 页，未检测到可选中文字）",
                detectedMimeType = MIME_PDF,
            )
        }
        return finalizeContent(
            rawText = cleaned,
            pageCount = pdfRes.pageCount,
            alreadyTruncated = pdfRes.truncated,
            note = if (pdfRes.pageCount > 0) "共 ${pdfRes.pageCount} 页" else "",
            detectedMimeType = MIME_PDF,
        )
    }

    private fun extractFromZipBytes(
        bytes: ByteArray,
        ext: String,
        lowerMime: String,
    ): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes, ::isRelevantDocZipEntry)
        return when (classifyZipDocument(snapshot, ext, lowerMime)) {
            ZipDocKind.DOCX -> extractDocxFromSnapshot(bytes, snapshot)
            ZipDocKind.XLSX -> extractXlsxFromEntries(snapshot.entriesByLowerPath)
            ZipDocKind.PPTX -> extractPptxFromEntries(snapshot.entriesByLowerPath)
            ZipDocKind.EPUB -> extractEpubFromEntries(snapshot.entriesByLowerPath)
            ZipDocKind.ODT -> extractOdtFromEntries(snapshot.entriesByLowerPath)
            ZipDocKind.UNKNOWN -> when {
                ext == "docx" || lowerMime.contains("wordprocessingml") ->
                    throw IllegalArgumentException("无效的 DOCX 文件（缺少 document.xml）")
                ext == "xlsx" || lowerMime.contains("spreadsheetml") ->
                    throw IllegalArgumentException("无效的 XLSX 文件（未找到工作表）")
                ext == "pptx" || lowerMime.contains("presentationml") ->
                    throw IllegalArgumentException("无效的 PPTX 文件（未找到幻灯片）")
                ext == "epub" || lowerMime == MIME_EPUB ->
                    throw IllegalArgumentException("无效的 EPUB 文件（未找到正文内容）")
                ext == "odt" || lowerMime.contains("opendocument.text") ->
                    throw IllegalArgumentException("无效的 ODT 文件（缺少 content.xml）")
                else ->
                    throw IllegalArgumentException("暂不支持直接解析该 ZIP 压缩包文件")
            }
        }
    }

    private fun classifyZipDocument(
        snapshot: ZipSnapshot,
        ext: String,
        lowerMime: String,
    ): ZipDocKind {
        val paths = snapshot.lowerPaths
        val entries = snapshot.entriesByLowerPath
        val contentTypes = entries["[content_types].xml"]?.toString(Charsets.UTF_8).orEmpty().lowercase(Locale.ROOT)
        val relsTarget = entries["_rels/.rels"]?.let(::resolveOoxmlMainDocumentPath)

        // DOCX detection
        if ("word/document.xml" in paths ||
            (relsTarget != null && (relsTarget.startsWith("word/") || contentTypes.contains("wordprocessingml"))) ||
            contentTypes.contains("wordprocessingml.document.main+xml") ||
            contentTypes.contains("wordprocessingml.template.main+xml")
        ) {
            return ZipDocKind.DOCX
        }

        // XLSX detection
        if ("xl/workbook.xml" in paths ||
            paths.any { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") } ||
            contentTypes.contains("spreadsheetml.sheet.main+xml")
        ) {
            return ZipDocKind.XLSX
        }

        // PPTX detection
        if (paths.any { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") } ||
            contentTypes.contains("presentationml.presentation.main+xml")
        ) {
            return ZipDocKind.PPTX
        }

        // EPUB detection
        val mimetypeText = entries["mimetype"]?.toString(Charsets.UTF_8)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mimetypeText.contains(MIME_EPUB) ||
            "meta-inf/container.xml" in paths ||
            ((ext == "epub" || lowerMime == MIME_EPUB) &&
                paths.any { it.endsWith(".xhtml") || it.endsWith(".html") || it.endsWith(".htm") })
        ) {
            return ZipDocKind.EPUB
        }

        // ODT detection
        if ("content.xml" in paths &&
            (mimetypeText.contains("opendocument.text") ||
                ext == "odt" ||
                lowerMime.contains("opendocument.text") ||
                entries["content.xml"]?.let { raw ->
                    String(raw, 0, min(raw.size, 1024), Charsets.UTF_8).contains("office:document-content")
                } == true)
        ) {
            return ZipDocKind.ODT
        }

        return ZipDocKind.UNKNOWN
    }

    fun decodeTextSmart(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // 1. Check BOMs (4-byte UTF-32 first because UTF-32LE starts with FF FE)
        if (bytes.size >= 4 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
        ) {
            return runCatching { String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32LE")) }
                .getOrElse { String(bytes, Charsets.UTF_8) }
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte()
        ) {
            return runCatching { String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32BE")) }
                .getOrElse { String(bytes, Charsets.UTF_8) }
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }

        // 2. Strict UTF-8 validation first
        decodeStrictOrNull(bytes, Charsets.UTF_8)?.let { return it }

        // 3. Strict GB18030 / GBK validation (common for Windows Chinese TXT/CSV exports)
        val cnCharset = runCatching { Charset.forName("GB18030") }.getOrNull()
            ?: runCatching { Charset.forName("GBK") }.getOrNull()
        if (cnCharset != null) {
            decodeStrictOrNull(bytes, cnCharset)?.let { return it }
        }

        // 4. Both had malformed sequences (e.g. truncated file): only switch to GB18030 if clearly fewer U+FFFD
        val lenientUtf8 = String(bytes, Charsets.UTF_8)
        if (cnCharset != null) {
            val lenientCn = runCatching { String(bytes, cnCharset) }.getOrNull()
            if (lenientCn != null) {
                val utf8Bad = lenientUtf8.count { it == '\uFFFD' }
                val cnBad = lenientCn.count { it == '\uFFFD' }
                if (cnBad * 2 < utf8Bad) return lenientCn
            }
        }
        return lenientUtf8
    }

    private fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? = runCatching {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    fun extractHtml(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        var s = SCRIPT_STYLE_RE.replace(rawHtml, " ")
        s = HTML_HEADING_RE.replace(s) { m ->
            val level = m.groupValues[1].toIntOrNull()?.coerceIn(1, 4) ?: 2
            val inner = decodeHtmlEntities(ANY_TAG_RE.replace(m.groupValues[2], " "))
                .replace(WHITESPACE_COLLAPSE_RE, " ")
                .trim()
            when {
                inner.isEmpty() -> "\n"
                inner.startsWith("#") -> "\n$inner\n"
                else -> "\n${"#".repeat(level)} $inner\n"
            }
        }
        s = BLOCK_TAG_RE.replace(s, "\n")
        s = ANY_TAG_RE.replace(s, "")
        s = decodeHtmlEntities(s)
        return normalizeText(s)
    }

    fun extractDocx(bytes: ByteArray): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes) { lower ->
            lower == "_rels/.rels" ||
                (lower.startsWith("word/") && lower.endsWith(".xml") && (
                    lower.startsWith("word/document") ||
                        lower == "word/styles.xml" ||
                        lower == "word/footnotes.xml" ||
                        lower == "word/endnotes.xml"
                    ))
        }
        return extractDocxFromSnapshot(bytes, snapshot)
    }

    private fun extractDocxFromSnapshot(
        bytes: ByteArray,
        snapshot: ZipSnapshot,
    ): ExtractedFileContent {
        val entries = snapshot.entriesByLowerPath
        val relTarget = entries["_rels/.rels"]?.let(::resolveOoxmlMainDocumentPath)
        val docBytes = entries["word/document.xml"]
            ?: relTarget?.let { target ->
                entries[target] ?: if (target in snapshot.lowerPaths) {
                    readZipSnapshot(bytes) { it == target }.entriesByLowerPath[target]
                } else {
                    null
                }
            }
            ?: entries.entries
                .firstOrNull { it.key.startsWith("word/document") && it.key.endsWith(".xml") }
                ?.value
            ?: throw IllegalArgumentException("无效的 DOCX 文件（缺少 document.xml）")
        val doc = parseXmlSafely(docBytes)
            ?: throw IllegalArgumentException("无法解析 DOCX XML 结构")
        val styleHeadingLevels = entries["word/styles.xml"]?.let(::parseDocxStyleHeadingLevels).orEmpty()

        val out = StringBuilder()
        appendDocxDocumentBody(doc, styleHeadingLevels, out)
        appendDocxNotes(entries["word/footnotes.xml"], out)
        appendDocxNotes(entries["word/endnotes.xml"], out)
        return finalizeContent(out.toString(), detectedMimeType = MIME_DOCX)
    }

    private fun extractWordXmlText(bytes: ByteArray): ExtractedFileContent? {
        val doc = parseXmlSafely(bytes) ?: return null
        val bodyList = doc.getElementsByTagNameNS("*", "body")
        if (bodyList.length == 0) return null
        val styleHeadingLevels = parseDocxStyleHeadingLevelsFromDoc(doc)
        val out = StringBuilder()
        appendDocxDocumentBody(doc, styleHeadingLevels, out)
        val text = out.toString()
        if (text.isBlank()) return null
        return finalizeContent(text, detectedMimeType = MIME_DOCX)
    }

    private fun appendDocxDocumentBody(
        doc: Document,
        styleHeadingLevels: Map<String, Int>,
        out: StringBuilder,
    ) {
        val bodyList = doc.getElementsByTagNameNS("*", "body")
        val rootNode: Node = if (bodyList.length > 0) bodyList.item(0) else doc.documentElement
        val children = rootNode.childNodes
        for (i in 0 until children.length) {
            if (out.length >= MAX_EXTRACTED_CHARS) break
            appendDocxBlockNode(children.item(i), styleHeadingLevels, out)
        }
    }

    private fun appendDocxBlockNode(
        node: Node,
        styleHeadingLevels: Map<String, Int>,
        out: StringBuilder,
    ) {
        if (out.length >= MAX_EXTRACTED_CHARS) return
        when (localTagName(node)) {
            "p" -> {
                val line = collectDocxParagraphText(node).trim()
                if (line.isNotEmpty()) {
                    val headingLevel = resolveDocxHeadingLevel(node, styleHeadingLevels)
                    if (headingLevel != null && !line.startsWith("#")) {
                        if (out.isNotEmpty() && !out.endsWith("\n\n")) {
                            out.appendLine()
                        }
                        out.appendLine("${"#".repeat(headingLevel)} $line")
                    } else {
                        out.appendLine(line)
                    }
                }
            }
            "tbl" -> appendDocxTable(node, out)
            "sdt", "sdtContent", "customXml", "smartTag", "ins" -> {
                val ch = node.childNodes
                for (i in 0 until ch.length) {
                    if (out.length >= MAX_EXTRACTED_CHARS) break
                    appendDocxBlockNode(ch.item(i), styleHeadingLevels, out)
                }
            }
            "AlternateContent" -> {
                val chosen = selectAlternateContentBranch(node)
                if (chosen != null) {
                    val ch = chosen.childNodes
                    for (i in 0 until ch.length) {
                        if (out.length >= MAX_EXTRACTED_CHARS) break
                        appendDocxBlockNode(ch.item(i), styleHeadingLevels, out)
                    }
                }
            }
        }
    }

    private fun appendDocxNotes(notesBytes: ByteArray?, out: StringBuilder) {
        if (notesBytes == null || out.length >= MAX_EXTRACTED_CHARS) return
        val doc = parseXmlSafely(notesBytes) ?: return
        val root = doc.documentElement ?: return
        val noteLines = ArrayList<String>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            val local = localTagName(child)
            if (local != "footnote" && local != "endnote") continue
            val noteType = xmlAttrValue(child, "type")?.lowercase(Locale.ROOT)
            if (noteType == "separator" || noteType == "continuationseparator" || noteType == "continuationnotice") {
                continue
            }
            val sb = StringBuilder()
            val noteChildren = child.childNodes
            for (j in 0 until noteChildren.length) {
                if (localTagName(noteChildren.item(j)) == "p") {
                    val t = collectDocxParagraphText(noteChildren.item(j)).trim()
                    if (t.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(t)
                    }
                }
            }
            val cleaned = sb.toString().trim()
            if (cleaned.isNotEmpty()) noteLines.add(cleaned)
        }
        if (noteLines.isNotEmpty() && out.length < MAX_EXTRACTED_CHARS) {
            if (out.isNotEmpty()) {
                out.appendLine()
                out.appendLine("---")
            }
            for (line in noteLines) {
                if (out.length >= MAX_EXTRACTED_CHARS) break
                out.appendLine(line)
            }
        }
    }

    fun extractXlsx(bytes: ByteArray): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes) { lower ->
            lower == "xl/sharedstrings.xml" ||
                lower == "xl/workbook.xml" ||
                (lower.startsWith("xl/worksheets/sheet") && lower.endsWith(".xml"))
        }
        return extractXlsxFromEntries(snapshot.entriesByLowerPath)
    }

    private fun extractXlsxFromEntries(entries: Map<String, ByteArray>): ExtractedFileContent {
        val sharedStrings = entries["xl/sharedstrings.xml"]?.let(::parseXlsxSharedStrings).orEmpty()
        val sheetNames = entries["xl/workbook.xml"]?.let(::parseXlsxSheetNames).orEmpty()

        val sheetEntries = entries.entries
            .filter { it.key.startsWith("xl/worksheets/sheet") && it.key.endsWith(".xml") }
            .sortedBy { extractTrailingNumber(it.key) }
            .take(MAX_XLSX_SHEETS)

        if (sheetEntries.isEmpty()) {
            throw IllegalArgumentException("无效的 XLSX 文件（未找到工作表）")
        }

        val out = StringBuilder()
        var totalRows = 0
        var truncated = false
        sheetEntries.forEachIndexed { idx, (_, sheetBytes) ->
            if (out.length >= MAX_EXTRACTED_CHARS) {
                truncated = true
                return@forEachIndexed
            }
            val title = sheetNames.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "Sheet ${idx + 1}"
            val doc = parseXmlSafely(sheetBytes) ?: return@forEachIndexed
            val rowNodes = doc.getElementsByTagNameNS("*", "row")
            if (rowNodes.length == 0) return@forEachIndexed

            out.appendLine("## $title")
            val rowLimit = min(rowNodes.length, MAX_XLSX_ROWS_PER_SHEET)
            if (rowNodes.length > MAX_XLSX_ROWS_PER_SHEET) truncated = true

            for (r in 0 until rowLimit) {
                if (out.length >= MAX_EXTRACTED_CHARS) {
                    truncated = true
                    break
                }
                val rowEl = rowNodes.item(r) as? Element ?: continue
                val cells = rowEl.getElementsByTagNameNS("*", "c")
                val values = ArrayList<String>(cells.length)
                for (c in 0 until cells.length) {
                    val cell = cells.item(c) as? Element ?: continue
                    val cellType = cell.getAttribute("t")
                    val value = when (cellType) {
                        "s" -> {
                            val idxText = firstChildText(cell, "v")?.trim()?.toIntOrNull()
                            if (idxText != null && idxText in sharedStrings.indices) sharedStrings[idxText] else ""
                        }
                        "inlineStr" -> collectTagTexts(cell, "t")
                        else -> firstChildText(cell, "v").orEmpty()
                    }.replace('\n', ' ').replace('\t', ' ').trim()
                    values.add(value)
                }
                if (values.any { it.isNotEmpty() }) {
                    out.appendLine(values.joinToString(" | "))
                    totalRows++
                }
            }
            out.appendLine()
        }

        val note = buildString {
            append("${sheetEntries.size} 个工作表 · $totalRows 行")
            if (truncated) append("（已按上限节选）")
        }
        return finalizeContent(
            rawText = out.toString(),
            pageCount = sheetEntries.size,
            alreadyTruncated = truncated,
            note = note,
            detectedMimeType = MIME_XLSX,
        )
    }

    fun extractPptx(bytes: ByteArray): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes) { lower ->
            lower.startsWith("ppt/slides/slide") && lower.endsWith(".xml")
        }
        return extractPptxFromEntries(snapshot.entriesByLowerPath)
    }

    private fun extractPptxFromEntries(entries: Map<String, ByteArray>): ExtractedFileContent {
        val slides = entries.entries
            .filter { it.key.startsWith("ppt/slides/slide") && it.key.endsWith(".xml") }
            .sortedBy { extractTrailingNumber(it.key) }
        if (slides.isEmpty()) {
            throw IllegalArgumentException("无效的 PPTX 文件（未找到幻灯片）")
        }

        val out = StringBuilder()
        slides.forEachIndexed { idx, (_, slideBytes) ->
            if (out.length >= MAX_EXTRACTED_CHARS) return@forEachIndexed
            val doc = parseXmlSafely(slideBytes) ?: return@forEachIndexed
            val pNodes = doc.getElementsByTagNameNS("*", "p")
            val slideLines = ArrayList<String>()
            for (i in 0 until pNodes.length) {
                val txt = collectTagTexts(pNodes.item(i), "t").trim()
                if (txt.isNotEmpty()) slideLines.add(txt)
            }
            if (slideLines.isNotEmpty()) {
                out.appendLine("## 第 ${idx + 1} 页")
                slideLines.forEach { out.appendLine(it) }
                out.appendLine()
            }
        }
        return finalizeContent(
            rawText = out.toString(),
            pageCount = slides.size,
            note = "共 ${slides.size} 页幻灯片",
            detectedMimeType = MIME_PPTX,
        )
    }

    fun extractEpub(bytes: ByteArray): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes) { lower ->
            lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".opf")
        }
        return extractEpubFromEntries(snapshot.entriesByLowerPath)
    }

    private fun extractEpubFromEntries(entries: Map<String, ByteArray>): ExtractedFileContent {
        val htmlEntries = entries.entries
            .filter {
                it.key.endsWith(".xhtml") || it.key.endsWith(".html") || it.key.endsWith(".htm")
            }
            .sortedBy { it.key }
        if (htmlEntries.isEmpty()) {
            throw IllegalArgumentException("无效的 EPUB 文件（未找到正文内容）")
        }

        val out = StringBuilder()
        var chapters = 0
        for ((_, raw) in htmlEntries) {
            if (out.length >= MAX_EXTRACTED_CHARS) break
            val text = extractHtml(decodeTextSmart(raw)).trim()
            if (text.length >= 12) {
                out.appendLine(text)
                out.appendLine()
                chapters++
            }
        }
        return finalizeContent(
            rawText = out.toString(),
            pageCount = chapters,
            note = "共 $chapters 节",
            detectedMimeType = MIME_EPUB,
        )
    }

    fun extractOdt(bytes: ByteArray): ExtractedFileContent {
        val snapshot = readZipSnapshot(bytes) { lower -> lower == "content.xml" }
        return extractOdtFromEntries(snapshot.entriesByLowerPath)
    }

    private fun extractOdtFromEntries(entries: Map<String, ByteArray>): ExtractedFileContent {
        val contentBytes = entries["content.xml"]
            ?: throw IllegalArgumentException("无效的 ODT 文件（缺少 content.xml）")
        val doc = parseXmlSafely(contentBytes)
            ?: throw IllegalArgumentException("无法解析 ODT XML 结构")
        val textList = doc.getElementsByTagNameNS("*", "text")
        val rootNode: Node = if (textList.length > 0) textList.item(0) else doc.documentElement
        val out = StringBuilder()

        fun collectOdtInline(node: Node, sb: StringBuilder) {
            when (node.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> sb.append(node.nodeValue.orEmpty())
                Node.ELEMENT_NODE -> {
                    when (localTagName(node)) {
                        "s" -> {
                            val count = (node as? Element)?.let { xmlAttrValue(it, "c")?.toIntOrNull() }
                                ?.coerceIn(1, 32) ?: 1
                            repeat(count) { sb.append(' ') }
                        }
                        "tab" -> sb.append('\t')
                        "line-break" -> sb.append('\n')
                        else -> {
                            val ch = node.childNodes
                            for (i in 0 until ch.length) collectOdtInline(ch.item(i), sb)
                        }
                    }
                }
            }
        }

        fun walkOdt(node: Node) {
            if (out.length >= MAX_EXTRACTED_CHARS) return
            when (localTagName(node)) {
                "h" -> {
                    val sb = StringBuilder()
                    collectOdtInline(node, sb)
                    val line = sb.toString().trim()
                    if (line.isNotEmpty()) {
                        val level = (node as? Element)?.let { xmlAttrValue(it, "outline-level")?.toIntOrNull() }
                            ?.coerceIn(1, 4) ?: 2
                        if (out.isNotEmpty() && !out.endsWith("\n\n")) out.appendLine()
                        out.appendLine("${"#".repeat(level)} $line")
                    }
                }
                "p" -> {
                    val sb = StringBuilder()
                    collectOdtInline(node, sb)
                    val line = sb.toString().trim()
                    if (line.isNotEmpty()) out.appendLine(line)
                }
                "table" -> {
                    val rows = (node as? Element)?.getElementsByTagNameNS("*", "table-row") ?: return
                    for (r in 0 until rows.length) {
                        if (out.length >= MAX_EXTRACTED_CHARS) break
                        val rowEl = rows.item(r) as? Element ?: continue
                        val cells = rowEl.getElementsByTagNameNS("*", "table-cell")
                        val cols = ArrayList<String>(cells.length)
                        for (c in 0 until cells.length) {
                            val sb = StringBuilder()
                            collectOdtInline(cells.item(c), sb)
                            cols.add(sb.toString().replace('\n', ' ').trim())
                        }
                        if (cols.any { it.isNotEmpty() }) {
                            out.appendLine(cols.joinToString(" | "))
                        }
                    }
                    out.appendLine()
                }
                else -> {
                    val ch = node.childNodes
                    for (i in 0 until ch.length) {
                        if (out.length >= MAX_EXTRACTED_CHARS) break
                        walkOdt(ch.item(i))
                    }
                }
            }
        }

        val ch = rootNode.childNodes
        for (i in 0 until ch.length) {
            if (out.length >= MAX_EXTRACTED_CHARS) break
            walkOdt(ch.item(i))
        }
        return finalizeContent(out.toString(), detectedMimeType = MIME_ODT)
    }

    fun extractRtf(bytes: ByteArray): ExtractedFileContent {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val out = StringBuilder()
        val stack = ArrayDeque<RtfGroupState>()
        var state = RtfGroupState()
        var charset: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        val hexBuf = ByteArrayOutputStream()
        var skipAnsiChars = 0

        fun flushHex() {
            if (hexBuf.size() == 0) return
            if (!state.skip && out.length < MAX_EXTRACTED_CHARS) {
                out.append(String(hexBuf.toByteArray(), charset))
            }
            hexBuf.reset()
        }

        fun appendChar(ch: Char) {
            flushHex()
            if (!state.skip && out.length < MAX_EXTRACTED_CHARS) {
                out.append(ch)
            }
        }

        fun appendText(s: String) {
            flushHex()
            if (!state.skip && out.length < MAX_EXTRACTED_CHARS) {
                out.append(s)
            }
        }

        var i = 0
        val n = raw.length
        while (i < n && out.length < MAX_EXTRACTED_CHARS) {
            val c = raw[i]
            when (c) {
                '{' -> {
                    flushHex()
                    stack.addLast(state.copy())
                    i++
                }
                '}' -> {
                    flushHex()
                    if (stack.isNotEmpty()) {
                        state = stack.removeLast()
                    }
                    i++
                }
                '\r', '\n' -> {
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= n) break
                    val next = raw[i]
                    when {
                        next == '\'' -> {
                            // Hex escape \'xx (may be part of multi-byte GBK/GB18030 sequence)
                            if (i + 2 < n) {
                                val hi = Character.digit(raw[i + 1], 16)
                                val lo = Character.digit(raw[i + 2], 16)
                                i += 3
                                if (hi >= 0 && lo >= 0) {
                                    if (skipAnsiChars > 0) {
                                        skipAnsiChars--
                                    } else if (!state.skip) {
                                        hexBuf.write((hi shl 4) or lo)
                                    }
                                }
                            } else {
                                i++
                            }
                        }
                        next == '*' -> {
                            flushHex()
                            state.skip = true
                            i++
                        }
                        next == '\\' || next == '{' || next == '}' -> {
                            if (skipAnsiChars > 0) {
                                skipAnsiChars--
                            } else {
                                appendChar(next)
                            }
                            i++
                        }
                        next == '~' -> {
                            appendChar(' ')
                            i++
                        }
                        next == '_' -> {
                            appendChar('-')
                            i++
                        }
                        next == '-' -> {
                            flushHex()
                            i++
                        }
                        next == '\r' || next == '\n' -> {
                            appendChar('\n')
                            if (next == '\r' && i + 1 < n && raw[i + 1] == '\n') i += 2 else i++
                        }
                        next in 'a'..'z' || next in 'A'..'Z' -> {
                            flushHex()
                            val wordStart = i
                            while (i < n && (raw[i] in 'a'..'z' || raw[i] in 'A'..'Z')) i++
                            val word = raw.substring(wordStart, i).lowercase(Locale.ROOT)
                            var hasParam = false
                            var neg = false
                            if (i < n && raw[i] == '-') {
                                neg = true
                                i++
                            }
                            val numStart = i
                            while (i < n && raw[i] in '0'..'9') i++
                            var param = 0
                            if (i > numStart) {
                                hasParam = true
                                param = raw.substring(numStart, i).toIntOrNull() ?: 0
                                if (neg) param = -param
                            }
                            // Consume single optional space delimiter after control word
                            if (i < n && raw[i] == ' ') i++

                            when (word) {
                                "ansicpg" -> if (hasParam) {
                                    charset = resolveRtfCodepage(param)
                                }
                                "uc" -> if (hasParam) {
                                    state.uc = param.coerceIn(0, 8)
                                }
                                "u" -> if (hasParam) {
                                    val codeUnit = if (param < 0) param + 65536 else param
                                    if (!state.skip && codeUnit in 0..0xFFFF) {
                                        out.append(codeUnit.toChar())
                                    }
                                    skipAnsiChars = state.uc
                                }
                                "par", "line", "row" -> appendChar('\n')
                                "tab" -> appendChar('\t')
                                "cell" -> appendText(" | ")
                                "emdash" -> appendChar('\u2014')
                                "endash" -> appendChar('\u2013')
                                "lquote" -> appendChar('\u2018')
                                "rquote" -> appendChar('\u2019')
                                "ldblquote" -> appendChar('\u201C')
                                "rdblquote" -> appendChar('\u201D')
                                "bullet" -> appendChar('\u2022')
                                in RTF_SKIP_DESTINATIONS -> state.skip = true
                            }
                        }
                        else -> {
                            flushHex()
                            i++
                        }
                    }
                }
                else -> {
                    if (skipAnsiChars > 0) {
                        skipAnsiChars--
                    } else {
                        appendChar(c)
                    }
                    i++
                }
            }
        }
        flushHex()
        return finalizeContent(out.toString(), detectedMimeType = MIME_RTF)
    }

    private fun resolveRtfCodepage(cpg: Int): Charset {
        val name = when (cpg) {
            936 -> "GB18030"
            950 -> "Big5"
            932 -> "Shift_JIS"
            949 -> "EUC-KR"
            65001 -> "UTF-8"
            else -> "windows-$cpg"
        }
        return runCatching { Charset.forName(name) }.getOrNull()
            ?: runCatching { Charset.forName("GB18030") }.getOrNull()
            ?: Charsets.ISO_8859_1
    }

    private fun finalizeContent(
        rawText: String,
        pageCount: Int = 0,
        alreadyTruncated: Boolean = false,
        note: String = "",
        detectedMimeType: String = "",
    ): ExtractedFileContent {
        val normalized = normalizeText(rawText)
        val truncated = alreadyTruncated || normalized.length > MAX_EXTRACTED_CHARS
        val capped = if (normalized.length > MAX_EXTRACTED_CHARS) {
            normalized.substring(0, MAX_EXTRACTED_CHARS)
        } else {
            normalized
        }
        val tokens = ContextBuilder.estimateTextTokens(capped)
        val preview = capped
            .replace(WHITESPACE_COLLAPSE_RE, " ")
            .trim()
            .take(180)
        val finalNote = buildString {
            if (note.isNotBlank()) append(note)
            if (truncated && !note.contains("节选")) {
                if (isNotEmpty()) append(" · ")
                append("超大文件已截断保留前 150 万字符")
            }
        }
        return ExtractedFileContent(
            text = capped,
            charCount = capped.length,
            estimatedTokens = tokens,
            pageCount = pageCount,
            previewSnippet = preview,
            isLikelyScannedPdf = false,
            truncatedAtExtraction = truncated,
            extractionNote = finalNote,
            detectedMimeType = detectedMimeType,
        )
    }

    private fun normalizeText(input: String): String {
        if (input.isEmpty()) return ""
        val unix = input.replace("\r\n", "\n").replace('\r', '\n')
        var hasControl = false
        for (i in unix.indices) {
            val ch = unix[i]
            if (ch.code < 0x20 && ch != '\n' && ch != '\t') {
                hasControl = true
                break
            }
        }
        val cleaned = if (!hasControl) {
            unix
        } else {
            buildString(unix.length) {
                for (i in unix.indices) {
                    val ch = unix[i]
                    if (ch.code >= 0x20 || ch == '\n' || ch == '\t') {
                        append(ch)
                    }
                }
            }
        }
        return MULTI_BLANK_LINES_RE.replace(cleaned, "\n\n").trim()
    }

    private fun hasPdfMagic(bytes: ByteArray): Boolean {
        var i = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            i = 3
        }
        while (i < bytes.size && i < 64) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D) i++ else break
        }
        if (bytes.size - i < 5) return false
        return bytes[i] == 0x25.toByte() &&
            bytes[i + 1] == 0x50.toByte() &&
            bytes[i + 2] == 0x44.toByte() &&
            bytes[i + 3] == 0x46.toByte() &&
            bytes[i + 4] == 0x2D.toByte()
    }

    private fun hasOle2Magic(bytes: ByteArray): Boolean {
        if (bytes.size < OLE2_MAGIC.size) return false
        for (i in OLE2_MAGIC.indices) {
            if (bytes[i] != OLE2_MAGIC[i]) return false
        }
        return true
    }

    private fun isEncryptedOle2Ooxml(bytes: ByteArray): Boolean =
        containsSubarray(bytes, UTF16LE_ENCRYPTED_PACKAGE) ||
            containsSubarray(bytes, UTF16LE_ENCRYPTION_INFO)

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val lastStart = haystack.size - needle.size
        outer@ for (i in 0..lastStart) {
            if (haystack[i] != needle[0]) continue
            for (j in 1 until needle.size) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun hasRtfMagic(bytes: ByteArray): Boolean {
        var i = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            i = 3
        }
        while (i < bytes.size && i < 64) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D) i++ else break
        }
        if (bytes.size - i < 5) return false
        return bytes[i] == '{'.code.toByte() &&
            bytes[i + 1] == '\\'.code.toByte() &&
            (bytes[i + 2].toInt().toChar().lowercaseChar() == 'r') &&
            (bytes[i + 3].toInt().toChar().lowercaseChar() == 't') &&
            (bytes[i + 4].toInt().toChar().lowercaseChar() == 'f')
    }

    private fun hasUtf16OrUtf32Bom(bytes: ByteArray): Boolean {
        if (bytes.size >= 4 && (
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() && bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()) ||
                    (bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() && bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte())
                )
        ) {
            return true
        }
        if (bytes.size >= 2 && (
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                    (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
                )
        ) {
            return true
        }
        return false
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || hasUtf16OrUtf32Bom(bytes)) return false
        val sampleLen = min(bytes.size, BINARY_SAMPLE_BYTES)
        var nulCount = 0
        var ctrlCount = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) {
                nulCount++
            } else if (b < 0x09 || (b in 0x0E..0x1F && b != 0x1B)) {
                ctrlCount++
            }
        }
        if (nulCount > 0) return true
        return ctrlCount.toDouble() / sampleLen > 0.08
    }

    private fun looksLikeWordXml(text: String): Boolean {
        val head = text.take(2048)
        if (head.contains("progid=\"Word.Document\"", ignoreCase = true)) return true
        if (head.contains("<w:wordDocument", ignoreCase = true)) return true
        if (head.contains("<pkg:package", ignoreCase = true) &&
            head.contains("wordprocessingml", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun looksLikeHtml(text: String): Boolean = HTML_DOC_PREFIX_RE.containsMatchIn(text.take(512))

    private fun isRelevantDocZipEntry(lower: String): Boolean =
        lower == "mimetype" ||
            lower == "_rels/.rels" ||
            lower == "[content_types].xml" ||
            lower == "meta-inf/container.xml" ||
            lower == "content.xml" ||
            (lower.startsWith("word/") && lower.endsWith(".xml") && (
                lower.startsWith("word/document") ||
                    lower == "word/styles.xml" ||
                    lower == "word/footnotes.xml" ||
                    lower == "word/endnotes.xml"
                )) ||
            lower == "xl/workbook.xml" ||
            lower == "xl/sharedstrings.xml" ||
            (lower.startsWith("xl/worksheets/sheet") && lower.endsWith(".xml")) ||
            (lower.startsWith("ppt/slides/slide") && lower.endsWith(".xml")) ||
            lower.endsWith(".xhtml") ||
            lower.endsWith(".html") ||
            lower.endsWith(".htm") ||
            lower.endsWith(".opf")

    private fun readZipSnapshot(
        bytes: ByteArray,
        predicate: (lowerName: String) -> Boolean,
    ): ZipSnapshot {
        val charsets = buildList {
            add(Charsets.UTF_8)
            runCatching { Charset.forName("GB18030") }.getOrNull()?.let { add(it) }
            add(Charsets.ISO_8859_1)
        }.distinct()

        var lastError: Throwable? = null
        for (cs in charsets) {
            val lowerPaths = LinkedHashSet<String>()
            val out = LinkedHashMap<String, ByteArray>()
            var totalBytes = 0L
            try {
                StreamZipUtils.forEachZipEntry(
                    zipBytes = bytes,
                    skipMacOsMeta = false,
                    charset = cs,
                ) { entryName, zis ->
                    val lower = entryName.lowercase(Locale.ROOT)
                    lowerPaths.add(lower)
                    if (predicate(lower)) {
                        val data = zis.readTruncatedBytes(MAX_ZIP_ENTRY_BYTES)
                        totalBytes += data.size
                        if (totalBytes <= MAX_ZIP_ENTRY_BYTES * 3L) {
                            out[lower] = data
                        }
                    }
                }
                return ZipSnapshot(lowerPaths = lowerPaths, entriesByLowerPath = out)
            } catch (iae: IllegalArgumentException) {
                // Non-UTF-8 (e.g. GBK) entry filename inside ZIP -> retry with fallback charset
                lastError = iae
            } catch (t: Throwable) {
                throw IllegalArgumentException("文档压缩包已损坏或无法读取", t)
            }
        }
        throw IllegalArgumentException("无法读取文档压缩包条目", lastError)
    }

    private fun resolveOoxmlMainDocumentPath(relsBytes: ByteArray): String? {
        val doc = parseXmlSafely(relsBytes) ?: return null
        val rels = doc.getElementsByTagNameNS("*", "Relationship")
        for (i in 0 until rels.length) {
            val el = rels.item(i) as? Element ?: continue
            val type = xmlAttrValue(el, "Type")?.lowercase(Locale.ROOT).orEmpty()
            if (type.endsWith("/officedocument")) {
                val target = xmlAttrValue(el, "Target")?.replace('\\', '/')?.trimStart('/')?.lowercase(Locale.ROOT)
                if (!target.isNullOrBlank()) return target
            }
        }
        return null
    }

    private fun parseXmlSafely(bytes: ByteArray): Document? {
        fun parse(raw: ByteArray): Document? = runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            factory.newDocumentBuilder().apply {
                setErrorHandler(org.xml.sax.helpers.DefaultHandler())
            }.parse(ByteArrayInputStream(raw))
        }.getOrNull()

        parse(bytes)?.let { return it }
        // Fallback: strip illegal XML 1.0 C0 control bytes (some older WPS/Word exports embed stray control chars)
        val sanitized = ByteArrayOutputStream(bytes.size)
        var changed = false
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v < 0x20 && v != 0x09 && v != 0x0A && v != 0x0D) {
                changed = true
            } else {
                sanitized.write(v)
            }
        }
        return if (changed) parse(sanitized.toByteArray()) else null
    }

    private fun localTagName(node: Node): String =
        (node.localName ?: node.nodeName).substringAfter(':')

    private fun selectAlternateContentBranch(node: Node): Node? {
        var fallback: Node? = null
        val ch = node.childNodes
        for (i in 0 until ch.length) {
            val child = ch.item(i)
            when (localTagName(child)) {
                "Choice" -> return child
                "Fallback" -> if (fallback == null) fallback = child
            }
        }
        return fallback
    }

    private fun xmlAttrValue(el: Element, localAttrName: String): String? {
        val direct = el.getAttribute(localAttrName)
        if (direct.isNotBlank()) return direct.trim()
        val attrs = el.attributes ?: return null
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i) ?: continue
            val name = (attr.localName ?: attr.nodeName).substringAfter(':')
            if (name == localAttrName) {
                val v = attr.nodeValue?.trim().orEmpty()
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    private fun parseDocxHeadingStyleName(raw: String): Int? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.ROOT)
        if (lower == "title" || clean == "标题") return 1
        if (lower == "subtitle" || clean == "副标题") return 2
        val match = DOCX_HEADING_STYLE_RE.matchEntire(clean) ?: return null
        return match.groupValues[1].toIntOrNull()?.coerceIn(1, 4)
    }

    private fun parseDocxStyleHeadingLevels(stylesBytes: ByteArray): Map<String, Int> {
        val doc = parseXmlSafely(stylesBytes) ?: return emptyMap()
        return parseDocxStyleHeadingLevelsFromDoc(doc)
    }

    private fun parseDocxStyleHeadingLevelsFromDoc(doc: Document): Map<String, Int> {
        val styles = doc.getElementsByTagNameNS("*", "style")
        val out = HashMap<String, Int>()
        for (i in 0 until styles.length) {
            val styleEl = styles.item(i) as? Element ?: continue
            val styleId = xmlAttrValue(styleEl, "styleId") ?: continue
            var level = parseDocxHeadingStyleName(styleId)
            val children = styleEl.childNodes
            for (j in 0 until children.length) {
                val child = children.item(j) as? Element ?: continue
                when (localTagName(child)) {
                    "name" -> {
                        if (level == null) {
                            level = xmlAttrValue(child, "val")?.let(::parseDocxHeadingStyleName)
                        }
                    }
                    "pPr" -> {
                        if (level == null) {
                            level = extractDocxOutlineLevelFromPPr(child)
                        }
                    }
                }
            }
            if (level != null) {
                out[styleId] = level
                out[styleId.lowercase(Locale.ROOT)] = level
            }
        }
        return out
    }

    private fun extractDocxOutlineLevelFromPPr(pPrNode: Node): Int? {
        val children = pPrNode.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (localTagName(child) == "outlineLvl") {
                val raw = xmlAttrValue(child, "val")?.toIntOrNull()
                if (raw != null && raw in 0..3) {
                    return raw + 1
                }
            }
        }
        return null
    }

    private fun resolveDocxHeadingLevel(pNode: Node, styleHeadingLevels: Map<String, Int>): Int? {
        val children = pNode.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (localTagName(child) != "pPr") continue
            val pPrChildren = child.childNodes
            var styleLevel: Int? = null
            var outlineLevel: Int? = null
            for (j in 0 until pPrChildren.length) {
                val prop = pPrChildren.item(j) as? Element ?: continue
                when (localTagName(prop)) {
                    "pStyle" -> {
                        val rawVal = xmlAttrValue(prop, "val")
                        if (rawVal != null) {
                            styleLevel = styleHeadingLevels[rawVal]
                                ?: styleHeadingLevels[rawVal.lowercase(Locale.ROOT)]
                                ?: parseDocxHeadingStyleName(rawVal)
                        }
                    }
                    "outlineLvl" -> {
                        val raw = xmlAttrValue(prop, "val")?.toIntOrNull()
                        if (raw != null && raw in 0..3) {
                            outlineLevel = raw + 1
                        }
                    }
                }
            }
            return styleLevel ?: outlineLevel
        }
        return null
    }

    private fun collectDocxParagraphText(node: Node): String {
        val sb = StringBuilder()
        fun walk(n: Node) {
            when (localTagName(n)) {
                "t" -> sb.append(n.textContent.orEmpty())
                "tab" -> sb.append('\t')
                "br", "cr" -> sb.append('\n')
                "del", "delText", "instrText", "fldData", "moveFrom", "pPr", "rPr" -> return
                "AlternateContent" -> {
                    selectAlternateContentBranch(n)?.let(::walk)
                }
                else -> {
                    val ch = n.childNodes
                    for (i in 0 until ch.length) walk(ch.item(i))
                }
            }
        }
        walk(node)
        return sb.toString()
    }

    private fun collectDocxCellText(cellNode: Node): String {
        val parts = ArrayList<String>()
        fun walk(n: Node) {
            when (localTagName(n)) {
                "p" -> {
                    val t = collectDocxParagraphText(n).replace('\n', ' ').trim()
                    if (t.isNotEmpty()) parts.add(t)
                }
                "tbl" -> {
                    val nested = StringBuilder()
                    appendDocxTable(n, nested)
                    val t = nested.toString().replace('\n', ' ').trim()
                    if (t.isNotEmpty()) parts.add(t)
                }
                "sdt", "sdtContent", "customXml", "smartTag", "ins" -> {
                    val ch = n.childNodes
                    for (i in 0 until ch.length) walk(ch.item(i))
                }
                "AlternateContent" -> {
                    selectAlternateContentBranch(n)?.let(::walk)
                }
            }
        }
        val ch = cellNode.childNodes
        for (i in 0 until ch.length) walk(ch.item(i))
        return parts.joinToString(" ").trim()
    }

    private fun collectDirectChildrenByLocalName(parent: Node, targetLocal: String): List<Node> {
        val out = ArrayList<Node>()
        fun walk(n: Node) {
            val ch = n.childNodes
            for (i in 0 until ch.length) {
                val child = ch.item(i)
                val local = localTagName(child)
                when {
                    local == targetLocal -> out.add(child)
                    local == "sdt" || local == "sdtContent" || local == "customXml" || local == "ins" -> walk(child)
                }
            }
        }
        walk(parent)
        return out
    }

    private fun appendDocxTable(tableNode: Node, out: StringBuilder) {
        val rows = collectDirectChildrenByLocalName(tableNode, "tr")
        for (rowNode in rows) {
            if (out.length >= MAX_EXTRACTED_CHARS) break
            val cells = collectDirectChildrenByLocalName(rowNode, "tc")
            val cols = ArrayList<String>(cells.size)
            for (cellNode in cells) {
                cols.add(collectDocxCellText(cellNode))
            }
            if (cols.any { it.isNotEmpty() }) {
                out.appendLine(cols.joinToString(" | "))
            }
        }
        out.appendLine()
    }

    private fun parseXlsxSharedStrings(bytes: ByteArray): List<String> {
        val doc = parseXmlSafely(bytes) ?: return emptyList()
        val siNodes = doc.getElementsByTagNameNS("*", "si")
        val list = ArrayList<String>(siNodes.length)
        for (i in 0 until siNodes.length) {
            list.add(collectTagTexts(siNodes.item(i), "t"))
        }
        return list
    }

    private fun parseXlsxSheetNames(bytes: ByteArray): List<String> {
        val doc = parseXmlSafely(bytes) ?: return emptyList()
        val sheetNodes = doc.getElementsByTagNameNS("*", "sheet")
        val list = ArrayList<String>(sheetNodes.length)
        for (i in 0 until sheetNodes.length) {
            val el = sheetNodes.item(i) as? Element ?: continue
            list.add(el.getAttribute("name").orEmpty())
        }
        return list
    }

    private fun firstChildText(parent: Element, localName: String): String? {
        val list = parent.getElementsByTagNameNS("*", localName)
        return if (list.length > 0) list.item(0).textContent else null
    }

    private fun collectTagTexts(node: Node, targetLocal: String): String {
        val sb = StringBuilder()
        fun walk(n: Node) {
            if (localTagName(n) == targetLocal) {
                sb.append(n.textContent.orEmpty())
            } else {
                val ch = n.childNodes
                for (i in 0 until ch.length) walk(ch.item(i))
            }
        }
        walk(node)
        return sb.toString()
    }

    private fun extractTrailingNumber(path: String): Int =
        TRAILING_XML_NUMBER_RE.find(path)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
        s = NUMERIC_ENTITY_RE.replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.takeIf { it in 1..0xFFFF }?.toChar()?.toString() ?: m.value
        }
        s = HEX_ENTITY_RE.replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.takeIf { it in 1..0xFFFF }?.toChar()?.toString() ?: m.value
        }
        return s
    }
}
