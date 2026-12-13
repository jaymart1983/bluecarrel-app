package dev.bluecarrel.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SourceBookLinkStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sampleCwaBook = Book(
        id = "urn:uuid:11111111-2222-3333-4444-555555555555",
        title = "Fourth Wing",
        author = "Rebecca Yarros",
        downloadUrl = "https://cwa.example.com/opds/download/42/epub/",
        coverUrl = "https://cwa.example.com/opds/cover/42",
        filename = "Fourth Wing - Rebecca Yarros.epub",
        description = "Twenty-year-old Violet Sorrengail was supposed to enter the Scribe Quadrant.",
        publisher = "Entangled: Red Tower Books",
        language = "eng",
        published = "2023",
        tags = listOf("Fantasy", "Dragons"),
        series = "The Empyrean",
        seriesIndex = 1.0,
        asin = "B0BGDM197Q",
        isbn = "9781649374042",
    )

    @Test
    fun roundTripPutReloadAndRemove() {
        val file = File(tmp.root, SourceBookLinkStore.FILENAME)
        val store = SourceBookLinkStore(file)

        val link = SourceBookLink.fromCwaBook(
            sourceId = "cc-1",
            sourceBookId = "kindle:B0BGDM197Q",
            cwaBook = sampleCwaBook,
            autoMatched = false,
            linkedAtMs = 1734000000000L,
        )
        store.put(link)

        val reloaded = SourceBookLinkStore(file).get("cc-1", "kindle:B0BGDM197Q")
        assertNotNull(reloaded)
        assertEquals("Fourth Wing", reloaded!!.cwaTitle)
        assertEquals("Rebecca Yarros", reloaded.cwaAuthor)
        assertEquals("The Empyrean #1", reloaded.seriesLabel)
        assertEquals("https://cwa.example.com/opds/cover/42", reloaded.cwaCoverUrl)
        assertEquals(listOf("Fantasy", "Dragons"), reloaded.cwaTags)
        assertFalse(reloaded.autoMatched)

        val afterRemove = store.remove("cc-1", "kindle:B0BGDM197Q")
        assertTrue(afterRemove.isEmpty())
        assertNull(SourceBookLinkStore(file).get("cc-1", "kindle:B0BGDM197Q"))
    }

    @Test
    fun augmentCarrelCastOverlaysCwaMetadataAndKeepsFallbackCover() {
        val ccBook = CarrelCastCatalogBook(
            id = "kindle:B0BGDM197Q",
            site = "kindle",
            title = "Fourth Wing (The Empyrean, Book 1)",
            author = "Yarros, Rebecca",
            coverUrl = "https://m.media-amazon.com/images/I/cover.jpg",
        )
        val link = SourceBookLink.fromCwaBook("cc-1", ccBook.id, sampleCwaBook, autoMatched = false)

        val aug = SourceBookLinkStore.augmentCarrelCast(ccBook, link)
        assertEquals("Fourth Wing", aug.title)
        assertEquals("Rebecca Yarros", aug.author)
        assertEquals("The Empyrean #1", aug.seriesLabel)
        assertEquals("https://cwa.example.com/opds/cover/42", aug.cwaCoverUrl)
        assertEquals("https://m.media-amazon.com/images/I/cover.jpg", aug.sourceCoverUrl)
        assertTrue(aug.isManuallyLinked)
        assertTrue(aug.isCwaAugmented)
    }

    @Test
    fun manualLinkBridgesCrossSourceIndexEvenWhenTitlesDiffer() {
        val ccBook = CarrelCastCatalogBook(
            id = "kindle:CUSTOM123",
            site = "kindle",
            title = "Totally Different Subtitle Edition",
            author = "Unknown",
        )
        val manualLink = SourceBookLink.fromCwaBook("cc-1", ccBook.id, sampleCwaBook, autoMatched = false)

        val index = CrossSourceBookIndex.fromStoreState(
            cwaConfigured = true,
            cwaBooks = listOf(sampleCwaBook),
            externalSourceBooksCache = emptyMap(),
            bookSources = emptyList(),
            carrelCastBooks = listOf(ccBook),
            carrelCastSourceId = "cc-1",
            carrelCastSourceLabel = "CarrelCast",
            sourceBookLinks = mapOf(manualLink.sourceKey to manualLink),
        )

        assertEquals(listOf("Calibre"), index.otherSourcesFor("cc-1", ccBook))
        assertEquals(listOf("CarrelCast"), index.otherSourcesFor(CrossSourceBookIndex.CWA_SOURCE_ID, sampleCwaBook))
    }

    @Test
    fun resolveCwaLinkPrefersManualOverAutoMatch() {
        val ccBook = CarrelCastCatalogBook(
            id = "kindle:B0BGDM197Q",
            site = "kindle",
            title = "Fourth Wing",
            author = "Rebecca Yarros",
        )

        val auto = CrossSourceBookIndex.resolveCwaLink(
            sourceId = "cc-1",
            book = ccBook,
            manualLinks = emptyMap(),
            cwaBooks = listOf(sampleCwaBook),
        )
        assertNotNull(auto)
        assertTrue(auto!!.autoMatched)
        assertEquals("The Empyrean #1", auto.seriesLabel)

        val customCwa = sampleCwaBook.copy(
            id = "urn:uuid:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            title = "Fourth Wing (Special Edition)",
        )
        val manual = SourceBookLink.fromCwaBook("cc-1", ccBook.id, customCwa, autoMatched = false)
        val resolved = CrossSourceBookIndex.resolveCwaLink(
            sourceId = "cc-1",
            book = ccBook,
            manualLinks = mapOf(manual.sourceKey to manual),
            cwaBooks = listOf(sampleCwaBook),
        )
        assertNotNull(resolved)
        assertFalse(resolved!!.autoMatched)
        assertEquals("Fourth Wing (Special Edition)", resolved.cwaTitle)
    }
}
