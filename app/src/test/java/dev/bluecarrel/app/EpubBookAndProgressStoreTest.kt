package dev.bluecarrel.app

import dev.bluecarrel.app.data.EpubBook
import dev.bluecarrel.app.data.PositionSyncPlanner
import dev.bluecarrel.app.data.ReaderProgressStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubBookAndProgressStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildSampleEpub(): File {
        val file = tmp.newFile("sample.epub")
        ZipOutputStream(file.outputStream()).use { zos ->
            fun add(path: String, content: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            add("mimetype", "application/epub+zip")
            add(
                "META-INF/container.xml",
                """<?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>""".trimIndent(),
            )
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Test Novel</dc:title>
                    <dc:creator>Ada Lovelace</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>""".trimIndent(),
            )
            add(
                "OEBPS/nav.xhtml",
                """<?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <body>
                    <nav epub:type="toc">
                      <ol>
                        <li><a href="text/ch1.xhtml">Chapter One</a></li>
                        <li><a href="text/ch2.xhtml#sec1">Chapter Two</a></li>
                      </ol>
                    </nav>
                  </body>
                </html>""".trimIndent(),
            )
            val ch1Body = "<html><body><h1>Chapter One</h1><p>" + "Alpha ".repeat(50) + "</p></body></html>"
            val ch2Body = "<html><body><h1 id=\"sec1\">Chapter Two</h1><p>" + "Beta ".repeat(150) + "</p></body></html>"
            add("OEBPS/text/ch1.xhtml", ch1Body)
            add("OEBPS/text/ch2.xhtml", ch2Body)
        }
        return file
    }

    @Test
    fun epubBook_parsesSpineTocAndRoundTripsProgress() {
        val epubFile = buildSampleEpub()
        EpubBook.open(epubFile).use { book ->
            assertEquals("Test Novel", book.title)
            assertEquals("Ada Lovelace", book.author)
            assertEquals(2, book.spineCount)
            assertEquals("OEBPS/text/ch1.xhtml", book.spine[0].zipPath)
            assertEquals("OEBPS/text/ch2.xhtml", book.spine[1].zipPath)
            assertEquals(2, book.toc.size)
            assertEquals("Chapter One", book.toc[0].title)
            assertEquals(0, book.toc[0].spineIndex)
            assertEquals("Chapter Two", book.toc[1].title)
            assertEquals(1, book.toc[1].spineIndex)
            assertEquals("sec1", book.toc[1].fragment)
            assertEquals("Chapter Two", book.chapterTitleFor(1))

            // Verify calculateProgress and positionForPercent are consistent
            val pctMidCh2 = book.calculateProgress(1, 0.5f)
            assertTrue(pctMidCh2 > 0.5f && pctMidCh2 < 0.9f)
            val (sp, frac) = book.positionForPercent(pctMidCh2)
            assertEquals(1, sp)
            assertEquals(0.5f, frac, 0.02f)

            // Verify resource reading works
            val bytes = book.readEntry("OEBPS/text/ch1.xhtml")
            assertNotNull(bytes)
            assertTrue(String(bytes!!).contains("Chapter One"))
        }
    }

    @Test
    fun readerProgressStore_savesLoadsAndDeletesAtomically() {
        val dir = tmp.newFolder("progress")
        val store = ReaderProgressStore(dir)
        val pos = PositionSyncPlanner.LocalAppPosition(
            spine = 4,
            spineCount = 12,
            spineFrac = 0.375f,
            percent = 0.4125f,
            setAt = 1_750_000_000L,
        )

        assertNull(store.load("dune.epub"))
        store.save("dune.epub", pos)

        val loaded = store.load("dune.epub")
        assertNotNull(loaded)
        assertEquals(4, loaded!!.spine)
        assertEquals(12, loaded.spineCount)
        assertEquals(0.375f, loaded.spineFrac, 0.0001f)
        assertEquals(0.4125f, loaded.percent, 0.0001f)
        assertEquals(1_750_000_000L, loaded.setAt)

        store.delete("dune.epub")
        assertNull(store.load("dune.epub"))
    }
}
