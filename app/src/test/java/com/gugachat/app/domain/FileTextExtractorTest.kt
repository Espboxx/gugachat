package com.gugachat.app.domain.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileTextExtractorTest {

    private fun buildZip(
        entries: Map<String, String>,
        charset: Charset = Charsets.UTF_8,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos, charset).use { zos ->
            for ((name, body) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildZipRaw(
        entries: Map<String, ByteArray>,
        charset: Charset = Charsets.UTF_8,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos, charset).use { zos ->
            for ((name, body) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun decodeTextSmart_handlesUtf8BomAndGb18030Chinese() {
        val sample = "中文合同条款：第一条 双方约定在 2026 年完成交付。"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sample.toByteArray(Charsets.UTF_8)
        assertEquals(sample, FileTextExtractor.decodeTextSmart(utf8Bom))

        val gbBytes = sample.toByteArray(Charset.forName("GB18030"))
        assertEquals(sample, FileTextExtractor.decodeTextSmart(gbBytes))
    }

    @Test
    fun extractFromBytes_stripsHtmlScriptsAndPreservesText() {
        val html = """
            <html><head><style>.a{color:red}</style><script>alert("xss")</script></head>
            <body><h1>季度报告</h1><p>营收同比增长 &amp; 利润率创新高。</p></body></html>
        """.trimIndent()
        val res = FileTextExtractor.extractFromBytes(html.toByteArray(Charsets.UTF_8), "report.html", "text/html")
        assertTrue(res.text.contains("季度报告"))
        assertTrue(res.text.contains("营收同比增长 & 利润率创新高"))
        assertFalse(res.text.contains("alert"))
        assertFalse(res.text.contains("color:red"))
    }

    @Test
    fun extractDocx_extractsParagraphsAndTables() {
        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>项目需求说明书</w:t></w:r></w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>模块</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>负责人</w:t></w:r></w:p></w:tc>
                  </w:tr>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>文件解析引擎</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>小咕</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val bytes = buildZip(mapOf("word/document.xml" to docXml))
        val res = FileTextExtractor.extractFromBytes(bytes, "spec.docx", "")
        assertTrue(res.text.contains("项目需求说明书"))
        assertTrue(res.text.contains("文件解析引擎"))
        assertTrue(res.text.contains("小咕"))
        assertTrue(res.estimatedTokens > 0)
    }

    @Test
    fun extractXlsx_resolvesSharedStringsAndSheetNames() {
        val workbookXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheets><sheet name="销售明细" sheetId="1"/></sheets>
            </workbook>
        """.trimIndent()
        val sharedStringsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <si><t>产品名</t></si>
              <si><t>营收</t></si>
              <si><t>GuGuChat Pro</t></si>
            </sst>
        """.trimIndent()
        val sheet1Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>98500</v></c></row>
              </sheetData>
            </worksheet>
        """.trimIndent()
        val bytes = buildZip(
            mapOf(
                "xl/workbook.xml" to workbookXml,
                "xl/sharedStrings.xml" to sharedStringsXml,
                "xl/worksheets/sheet1.xml" to sheet1Xml,
            ),
        )
        val res = FileTextExtractor.extractFromBytes(bytes, "sales.xlsx", "")
        assertTrue(res.text.contains("## 销售明细"))
        assertTrue(res.text.contains("产品名 | 营收"))
        assertTrue(res.text.contains("GuGuChat Pro | 98500"))
        assertEquals(1, res.pageCount)
    }

    @Test
    fun extractPptx_ordersSlidesNumerically() {
        val slide1 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>第一页：架构总览</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val slide10 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>第十页：防爆上下文压测</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val bytes = buildZip(
            mapOf(
                "ppt/slides/slide10.xml" to slide10,
                "ppt/slides/slide1.xml" to slide1,
            ),
        )
        val res = FileTextExtractor.extractFromBytes(bytes, "deck.pptx", "")
        assertEquals(2, res.pageCount)
        assertTrue(res.text.indexOf("第一页：架构总览") < res.text.indexOf("第十页：防爆上下文压测"))
    }

    @Test
    fun extractEpub_readsChapterHtml() {
        val ch1 = "<html><body><h2>第一章 启程</h2><p>晨雾笼罩着海港，蒸汽船发出低沉的鸣笛声。</p></body></html>"
        val bytes = buildZip(mapOf("OEBPS/Text/ch01.xhtml" to ch1))
        val res = FileTextExtractor.extractFromBytes(bytes, "novel.epub", "application/epub+zip")
        assertTrue(res.text.contains("第一章 启程"))
        assertTrue(res.text.contains("蒸汽船发出低沉的鸣笛声"))
    }

    @Test
    fun extractPdf_detectsScannedPdfAndNormalPdf() {
        val scanned = FileTextExtractor.extractFromBytes(
            bytes = byteArrayOf(1, 2, 3),
            fileName = "scan.pdf",
            mimeType = "application/pdf",
            pdfExtractor = { PdfExtractionResult(text = "   ", pageCount = 5) },
        )
        assertTrue(scanned.isLikelyScannedPdf)
        assertEquals(5, scanned.pageCount)

        val normal = FileTextExtractor.extractFromBytes(
            bytes = byteArrayOf(1, 2, 3),
            fileName = "paper.pdf",
            mimeType = "application/pdf",
            pdfExtractor = {
                PdfExtractionResult(
                    text = "[第 1 页]\n这是一篇关于大语言模型上下文预算与稀疏检索的详细论文正文内容，包含充分的可提取文本。",
                    pageCount = 12,
                )
            },
        )
        assertFalse(normal.isLikelyScannedPdf)
        assertEquals(12, normal.pageCount)
        assertTrue(normal.text.contains("稀疏检索"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun extractFromBytes_rejectsBinaryExecutable() {
        val binary = byteArrayOf(0x00, 0x01, 0x02, 0x00, 0x7F, 0x45, 0x4C, 0x46)
        FileTextExtractor.extractFromBytes(binary, "app.bin", "application/octet-stream")
    }

    @Test
    fun extractDocx_convertsHeadingStylesAndOutlineLvlToMarkdownHeadings() {
        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="paragraph" w:styleId="a3">
                <w:name w:val="heading 2"/>
              </w:style>
            </w:styles>
        """.trimIndent()
        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p>
                  <w:pPr><w:pStyle w:val="Title"/></w:pPr>
                  <w:r><w:t>恋综2.0后会有期</w:t></w:r>
                </w:p>
                <w:p>
                  <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
                  <w:r><w:t>角色名单</w:t></w:r>
                </w:p>
                <w:p>
                  <w:pPr><w:pStyle w:val="a3"/></w:pPr>
                  <w:r><w:t>男嘉宾档案</w:t></w:r>
                </w:p>
                <w:p>
                  <w:pPr><w:pStyle w:val="标题 3"/></w:pPr>
                  <w:r><w:t>崔晨浩</w:t></w:r>
                </w:p>
                <w:p>
                  <w:pPr><w:outlineLvl w:val="2"/></w:pPr>
                  <w:r><w:t>Day 1 破冰流程</w:t></w:r>
                </w:p>
                <w:p>
                  <w:r><w:t>正文段落内容保持原样。</w:t></w:r>
                </w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val bytes = buildZip(
            mapOf(
                "word/document.xml" to docXml,
                "word/styles.xml" to stylesXml,
            ),
        )
        val res = FileTextExtractor.extractFromBytes(bytes, "show.docx", "")
        assertTrue(res.text.contains("# 恋综2.0后会有期"))
        assertTrue(res.text.contains("# 角色名单"))
        assertTrue(res.text.contains("## 男嘉宾档案"))
        assertTrue(res.text.contains("### 崔晨浩"))
        assertTrue(res.text.contains("### Day 1 破冰流程"))
        assertTrue(res.text.contains("正文段落内容保持原样。"))
        assertFalse(res.text.contains("# 正文段落内容保持原样。"))
    }

    @Test
    fun extractEpub_preservesHtmlHeadingsAsMarkdown() {
        val ch1 = "<html><body><h1>卷一 雾港</h1><h2>第一章 启程</h2><h3>甲板密谈</h3><p>晨雾笼罩着海港，蒸汽船发出低沉的鸣笛声。</p></body></html>"
        val bytes = buildZip(mapOf("OEBPS/Text/ch01.xhtml" to ch1))
        val res = FileTextExtractor.extractFromBytes(bytes, "novel.epub", "application/epub+zip")
        assertTrue(res.text.contains("# 卷一 雾港"))
        assertTrue(res.text.contains("## 第一章 启程"))
        assertTrue(res.text.contains("### 甲板密谈"))
        assertTrue(res.text.contains("蒸汽船发出低沉的鸣笛声"))
    }

    @Test
    fun extractFromBytes_sniffsMisnamedDocxAsXmlNoExtTxtOrDoc() {
        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>姓名：祖铮</w:t></w:r></w:p>
                <w:p><w:r><w:t>身份：高三生/清海一中高三龙头</w:t></w:r></w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val contentTypes = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
        """.trimIndent()
        val bytes = buildZip(
            mapOf(
                "[Content_Types].xml" to contentTypes,
                "word/document.xml" to docXml,
            ),
        )

        val cases = listOf(
            "祖铮deepseek人设_1795382128355_1795412345678.xml" to "application/xml",
            "祖铮deepseek人设_1795382128355_1795412345678" to "application/octet-stream",
            "人设.txt" to "text/plain",
            "人设.doc" to "application/msword",
        )
        for ((name, mime) in cases) {
            val res = FileTextExtractor.extractFromBytes(bytes, name, mime)
            assertTrue("Expected extracted name for $name", res.text.contains("姓名：祖铮"))
            assertTrue("Expected extracted role for $name", res.text.contains("清海一中高三龙头"))
            assertFalse("Must not contain replacement chars for $name", res.text.contains('\uFFFD'))
            assertFalse("Must not contain raw ZIP header for $name", res.text.contains("PK"))
            assertEquals(FileTextExtractor.MIME_DOCX, res.detectedMimeType)
            assertEquals("docx", FileTextExtractor.resolveEffectiveExtension(name, res.detectedMimeType))
        }
    }

    @Test
    fun extractDocx_handlesGbkZipEntryNamesAndCustomRelsAndMixedCase() {
        val relsXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="Word/Document2.xml"/>
            </Relationships>
        """.trimIndent()
        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>来自 GBK 条目名压缩包的正文内容</w:t></w:r></w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val bytes = buildZipRaw(
            entries = mapOf(
                "word/media/插图1.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
                "_rels/.rels" to relsXml.toByteArray(Charsets.UTF_8),
                "Word/Document2.xml" to docXml.toByteArray(Charsets.UTF_8),
            ),
            charset = Charset.forName("GB18030"),
        )
        val res = FileTextExtractor.extractFromBytes(bytes, "wps_export.xml", "application/xml")
        assertTrue(res.text.contains("来自 GBK 条目名压缩包的正文内容"))
        assertEquals(FileTextExtractor.MIME_DOCX, res.detectedMimeType)
    }

    @Test
    fun extractDocx_extractsSdtSkipsDeletedAvoidsAltContentDupesAndSanitizesXml() {
        val docXml = (
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
              <w:body>
                <w:sdt><w:sdtContent><w:p><w:r><w:t>内容控件段落</w:t></w:r></w:p></w:sdtContent></w:sdt>
                <w:p>
                  <w:r><w:t>保留正文</w:t></w:r>
                  <w:del><w:r><w:delText>已删除文本</w:delText></w:r></w:del>
                  <w:r><w:instrText>HYPERLINK "https://example.com"</w:instrText></w:r>
                  <mc:AlternateContent>
                    <mc:Choice><w:r><w:t>文本框唯一内容</w:t></w:r></mc:Choice>
                    <mc:Fallback><w:r><w:t>文本框唯一内容</w:t></w:r></mc:Fallback>
                  </mc:AlternateContent>
                </w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc>
                      <w:p><w:r><w:t>单元格第一段</w:t></w:r></w:p>
                      <w:p><w:r><w:t>单元格第二段</w:t></w:r></w:p>
                    </w:tc>
                    <w:tc><w:p><w:r><w:t>右侧值</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
            """.trimIndent()
            ).replace("保留正文", "保留\u000B正文")
        val footnotesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:footnotes xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:footnote w:type="separator" w:id="-1"><w:p><w:r><w:t>---</w:t></w:r></w:p></w:footnote>
              <w:footnote w:id="1"><w:p><w:r><w:t>脚注补充说明</w:t></w:r></w:p></w:footnote>
            </w:footnotes>
        """.trimIndent()
        val bytes = buildZip(
            mapOf(
                "word/document.xml" to docXml,
                "word/footnotes.xml" to footnotesXml,
            ),
        )
        val res = FileTextExtractor.extractFromBytes(bytes, "complex.docx", "")
        assertTrue(res.text.contains("内容控件段落"))
        assertTrue(res.text.contains("保留正文"))
        assertFalse(res.text.contains("已删除文本"))
        assertFalse(res.text.contains("HYPERLINK"))
        assertEquals(1, Regex("文本框唯一内容").findAll(res.text).count())
        assertTrue(res.text.contains("单元格第一段 单元格第二段 | 右侧值"))
        assertTrue(res.text.contains("脚注补充说明"))
    }

    @Test
    fun extractFromBytes_blocksBinaryMasqueradingAsXmlTxtOrJson() {
        val randomZip = buildZip(mapOf("payload/data.bin" to "abc"))
        val rawBinary = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0xFF.toByte(), 0xFE.toByte(), 0x10, 0x00)
        val attempts = listOf(
            Triple(randomZip, "archive.xml", "application/xml"),
            Triple(randomZip, "archive.txt", "text/plain"),
            Triple(rawBinary, "fake.xml", "application/xml"),
            Triple(rawBinary, "fake.txt", "text/plain"),
            Triple(rawBinary, "fake.json", "application/json"),
        )
        for ((bytes, name, mime) in attempts) {
            try {
                FileTextExtractor.extractFromBytes(bytes, name, mime)
                fail("Expected IllegalArgumentException for binary $name ($mime)")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun extractFromBytes_distinguishesEncryptedOoxmlAndLegacyOle2Doc() {
        val ole2Header = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
        )
        val encryptedDocx = ole2Header + ByteArray(32) + "EncryptedPackage".toByteArray(Charsets.UTF_16LE)
        try {
            FileTextExtractor.extractFromBytes(encryptedDocx, "locked.docx", "")
            fail("Expected encrypted docx error")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("密码"))
        }

        val legacyDoc = ole2Header + ByteArray(64)
        for ((name, mime) in listOf("old.doc" to "application/msword", "old.xml" to "application/xml")) {
            try {
                FileTextExtractor.extractFromBytes(legacyDoc, name, mime)
                fail("Expected legacy OLE2 error for $name")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains(".docx"))
            }
        }
    }

    @Test
    fun extractFromBytes_supportsRtfOdtWordXmlAndHtmlDisguisedAsDoc() {
        // 1. Chinese RTF (GBK hex escapes + Unicode escape + skipped fonttbl/generator)
        val gbkBytes = "祖铮".toByteArray(Charset.forName("GB18030"))
        val gbkEscaped = gbkBytes.joinToString("") { b -> "\\'%02x".format(b.toInt() and 0xFF) }
        val rtf = """{\rtf1\ansi\ansicpg936{\fonttbl{\f0 SimSun;}}{\*\generator WPS;}姓名：$gbkEscaped\par 城市：\u28165?\u28023?}"""
        val rtfRes = FileTextExtractor.extractFromBytes(rtf.toByteArray(Charsets.ISO_8859_1), "sheet.doc", "application/msword")
        assertTrue(rtfRes.text.contains("祖铮"))
        assertTrue(rtfRes.text.contains("清海"))
        assertFalse(rtfRes.text.contains("SimSun"))
        assertFalse(rtfRes.text.contains("WPS"))
        assertEquals(FileTextExtractor.MIME_RTF, rtfRes.detectedMimeType)

        // 2. ODT misnamed as .xml
        val odtContent = """
            <?xml version="1.0" encoding="UTF-8"?>
            <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                     xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
              <office:body><office:text>
                <text:h text:outline-level="1">开放文档标题</text:h>
                <text:p>这是一段 ODT 正文。</text:p>
              </office:text></office:body>
            </office:document-content>
        """.trimIndent()
        val odtBytes = buildZip(
            mapOf(
                "mimetype" to "application/vnd.oasis.opendocument.text",
                "content.xml" to odtContent,
            ),
        )
        val odtRes = FileTextExtractor.extractFromBytes(odtBytes, "doc.xml", "application/xml")
        assertTrue(odtRes.text.contains("# 开放文档标题"))
        assertTrue(odtRes.text.contains("这是一段 ODT 正文。"))
        assertEquals(FileTextExtractor.MIME_ODT, odtRes.detectedMimeType)

        // 3. Word 2003 XML saved as .xml
        val wordXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <?mso-application progid="Word.Document"?>
            <w:wordDocument xmlns:w="http://schemas.microsoft.com/office/word/2003/wordml">
              <w:body><w:p><w:r><w:t>Word 2003 XML 正文</w:t></w:r></w:p></w:body>
            </w:wordDocument>
        """.trimIndent()
        val wordXmlRes = FileTextExtractor.extractFromBytes(wordXml.toByteArray(Charsets.UTF_8), "word2003.xml", "application/xml")
        assertEquals("Word 2003 XML 正文", wordXmlRes.text)
        assertEquals(FileTextExtractor.MIME_DOCX, wordXmlRes.detectedMimeType)

        // 4. HTML disguised as .doc
        val htmlDoc = "<!DOCTYPE html><html><body><h1>网页导出文档</h1><p>正文内容。</p></body></html>"
        val htmlRes = FileTextExtractor.extractFromBytes(htmlDoc.toByteArray(Charsets.UTF_8), "oa_export.doc", "application/msword")
        assertTrue(htmlRes.text.contains("# 网页导出文档"))
        assertTrue(htmlRes.text.contains("正文内容。"))
        assertFalse(htmlRes.text.contains("<html>"))

        // 5. Ordinary XML remains raw XML text
        val normalXml = "<?xml version=\"1.0\"?><config><item>ok</item></config>"
        val normalXmlRes = FileTextExtractor.extractFromBytes(normalXml.toByteArray(Charsets.UTF_8), "config.xml", "application/xml")
        assertTrue(normalXmlRes.text.contains("<item>ok</item>"))
    }

    @Test
    fun extractFromBytes_sniffsMisnamedPdfXlsxPptxEpubAndImageBytes() {
        val pdfBytes = "%PDF-1.7\n%mock".toByteArray(Charsets.US_ASCII)
        val pdfRes = FileTextExtractor.extractFromBytes(
            bytes = pdfBytes,
            fileName = "paper_1795382128355.xml",
            mimeType = "application/xml",
            pdfExtractor = {
                PdfExtractionResult(
                    text = "这是一段通过 PDF 魔数识别提取出的完整学术论文正文内容，字数足够避免被判定为扫描件。",
                    pageCount = 3,
                )
            },
        )
        assertEquals(FileTextExtractor.MIME_PDF, pdfRes.detectedMimeType)
        assertEquals("pdf", FileTextExtractor.resolveEffectiveExtension("paper_1795382128355.xml", pdfRes.detectedMimeType))
        assertTrue(pdfRes.text.contains("PDF 魔数识别"))

        val epubBytes = buildZip(
            mapOf(
                "mimetype" to "application/epub+zip",
                "OEBPS/ch1.xhtml" to "<html><body><p>魔数识别的电子书正文段落内容。</p></body></html>",
            ),
        )
        val epubRes = FileTextExtractor.extractFromBytes(epubBytes, "book_179538.xml", "application/xml")
        assertEquals(FileTextExtractor.MIME_EPUB, epubRes.detectedMimeType)
        assertTrue(epubRes.text.contains("电子书正文段落"))

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        assertTrue(FileTextExtractor.isImageBytes(pngHeader))
        assertFalse(FileTextExtractor.isImageBytes("hello world".toByteArray()))
    }

    @Test
    fun extractFromBytes_allowsUtf16BomAndPrefersUtf8OnSingleCorruptByte() {
        val sample = "UTF-16 记事本中文正文测试。"
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        val utf16Res = FileTextExtractor.extractFromBytes(utf16Le, "memo.txt", "text/plain")
        assertEquals(sample, utf16Res.text)

        val mostlyUtf8 = "这是一段完整清晰的中文说明文档，末尾仅包含一个截断字节。".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xE4.toByte())
        val decoded = FileTextExtractor.decodeTextSmart(mostlyUtf8)
        assertTrue("Mostly-UTF8 text must not scramble to GB18030: $decoded", decoded.contains("完整清晰的中文说明文档"))
    }

    @Test
    fun extractFromBytes_stripsStrayC0ControlCharsInNormalizedOutput() {
        val html = "<html><body><p>保留\u000B正文\u000C段落\t带制表符</p></body></html>"
        val res = FileTextExtractor.extractFromBytes(html.toByteArray(Charsets.UTF_8), "note.html", "text/html")
        assertEquals("保留正文段落\t带制表符", res.text)
    }
}
