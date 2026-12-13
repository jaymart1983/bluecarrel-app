package dev.bluecarrel.app

import dev.bluecarrel.app.data.Book
import dev.bluecarrel.app.data.BookSourceConfig
import dev.bluecarrel.app.data.BookSourceType
import dev.bluecarrel.app.data.CarrelCastCatalogBook
import dev.bluecarrel.app.data.CrossSourceBookIndex
import dev.bluecarrel.app.data.StoreSourceBookRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossSourceBookIndexTest {

    @Test
    fun asinMatchesIncludingCarrelCastKindlePrefix() {
        val index = CrossSourceBookIndex(
            listOf(
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "Completely Different Edition Title",
                    author = "Someone Else",
                    asin = "B08XYZ1234",
                ),
                StoreSourceBookRef(
                    sourceId = "cc-1",
                    sourceLabel = "CarrelCast",
                    title = "Kindle Edition",
                    author = "",
                    asin = "kindle:B08XYZ1234",
                ),
            )
        )

        assertEquals(
            listOf("CarrelCast"),
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "Completely Different Edition Title",
                author = "Someone Else",
                asin = "B08XYZ1234",
            ),
        )
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "cc-1",
                title = "Kindle Edition",
                author = "",
                asin = "kindle:B08XYZ1234",
            ),
        )
        assertEquals("B08XYZ1234", CrossSourceBookIndex.extractAsinFromCarrelCastId("kindle:b08xyz1234"))
    }

    @Test
    fun isbn13AndCalibreUuidMatchAcrossSources() {
        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        val index = CrossSourceBookIndex(
            listOf(
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "The Left Hand of Darkness",
                    author = "Ursula K. Le Guin",
                    isbn = "978-0-441-47812-5",
                    calibreUuid = "urn:uuid:$uuid",
                ),
                StoreSourceBookRef(
                    sourceId = "kobo-1",
                    sourceLabel = "Kobo",
                    title = "Left Hand of Darkness (Anniversary)",
                    author = "",
                    isbn = "9780441478125",
                ),
                StoreSourceBookRef(
                    sourceId = "opds-1",
                    sourceLabel = "Mirror OPDS",
                    title = "Untitled Mirror Copy",
                    author = "",
                    calibreUuid = uuid.uppercase(),
                ),
            )
        )

        assertEquals(
            listOf("Kobo", "Mirror OPDS"),
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "The Left Hand of Darkness",
                author = "Ursula K. Le Guin",
                isbn = "9780441478125",
                calibreUuid = "urn:uuid:$uuid",
            ),
        )
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "kobo-1",
                title = "Other",
                isbn = "urn:isbn:978-0-441-47812-5",
            ),
        )
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "opds-1",
                title = "Other",
                calibreUuid = uuid,
            ),
        )
    }

    @Test
    fun normalizedTitleAndAuthorMatchAcrossFormatsAndDiacritics() {
        val index = CrossSourceBookIndex(
            listOf(
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "Dune: Deluxe Edition",
                    author = "Herbert, Frank",
                ),
                StoreSourceBookRef(
                    sourceId = "kobo-1",
                    sourceLabel = "Kobo",
                    title = "The Martian (Movie Tie-In)",
                    author = "Andy Weir",
                ),
                StoreSourceBookRef(
                    sourceId = "opds-1",
                    sourceLabel = "Standard Ebooks",
                    title = "Les Misérables",
                    author = "Hugo, Victor",
                ),
            )
        )

        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "kobo-1",
                title = "Dune",
                author = "Frank Herbert",
            ),
        )
        assertEquals(
            listOf("Kobo"),
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "Martian",
                author = "Weir, Andy",
            ),
        )
        assertEquals(
            listOf("Standard Ebooks"),
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "Les Miserables",
                author = "Victor Hugo",
            ),
        )
    }

    @Test
    fun blankAuthorFallbackMatchesLongTitlesOnlyAndRespectsDifferentAuthors() {
        val index = CrossSourceBookIndex(
            listOf(
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "Project Hail Mary",
                    author = "Andy Weir",
                ),
                StoreSourceBookRef(
                    sourceId = "cc-1",
                    sourceLabel = "CarrelCast",
                    title = "Neuromancer",
                    author = "",
                ),
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "It",
                    author = "Stephen King",
                ),
                StoreSourceBookRef(
                    sourceId = "kobo-1",
                    sourceLabel = "Kobo",
                    title = "It",
                    author = "",
                ),
            )
        )

        // Blank queried author matches indexed book with >=5 char title
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "cc-1",
                title = "Project Hail Mary",
                author = "",
            ),
        )
        // Non-blank queried author matches indexed blank-author book with >=5 char title
        assertEquals(
            listOf("CarrelCast"),
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "Neuromancer",
                author = "William Gibson",
            ),
        )
        // Different non-blank authors do NOT match via title-only fallback
        assertTrue(
            index.otherSourcesFor(
                currentSourceId = "opds-1",
                title = "Project Hail Mary",
                author = "Different Author",
            ).isEmpty(),
        )
        // Short title ("It", len 2 < 5) does NOT match via blank-author fallback in either direction
        assertTrue(
            index.otherSourcesFor(
                currentSourceId = "cc-1",
                title = "It",
                author = "",
            ).isEmpty(),
        )
        assertTrue(
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "It",
                author = "Stephen King",
            ).isEmpty(),
        )
        // Short title DOES still match when both title and author match
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "opds-1",
                title = "It",
                author = "King, Stephen",
            ),
        )
    }

    @Test
    fun selfSourceIsExcludedFromResults() {
        val index = CrossSourceBookIndex(
            listOf(
                StoreSourceBookRef(
                    sourceId = "cwa",
                    sourceLabel = "Calibre",
                    title = "Snow Crash",
                    author = "Neal Stephenson",
                    asin = "B000FBJCJE",
                ),
            )
        )

        assertTrue(
            index.otherSourcesFor(
                currentSourceId = "cwa",
                title = "Snow Crash",
                author = "Neal Stephenson",
                asin = "B000FBJCJE",
            ).isEmpty(),
        )
        assertEquals(
            listOf("Calibre"),
            index.otherSourcesFor(
                currentSourceId = "kobo-1",
                title = "Snow Crash",
                author = "Neal Stephenson",
                asin = "B000FBJCJE",
            ),
        )
    }

    @Test
    fun formatOtherSourcesLabelHandlesZeroOneTwoAndMany() {
        assertNull(CrossSourceBookIndex.formatOtherSourcesLabel(emptyList()))
        assertEquals("In Calibre", CrossSourceBookIndex.formatOtherSourcesLabel(listOf("Calibre")))
        assertEquals(
            "In Calibre, Kobo",
            CrossSourceBookIndex.formatOtherSourcesLabel(listOf("Calibre", "Kobo")),
        )
        assertEquals(
            "In Calibre, Kobo +1",
            CrossSourceBookIndex.formatOtherSourcesLabel(listOf("Calibre", "Kobo", "CarrelCast")),
        )
        assertEquals(
            "In Calibre, Kobo +2",
            CrossSourceBookIndex.formatOtherSourcesLabel(listOf("Calibre", "Kobo", "CarrelCast", "Dropbox")),
        )
    }

    @Test
    fun fromStoreStateLinksCwaExternalAndCarrelCastBooks() {
        val cwaBook = Book(
            id = "urn:uuid:11111111-2222-3333-4444-555555555555",
            title = "Dune: Deluxe Edition",
            author = "Herbert, Frank",
            downloadUrl = "https://cwa.example/download/1.epub",
            coverUrl = null,
            filename = "dune.epub",
            asin = "B08XYZ1234",
            sourceId = "cwa",
            sourceType = "CWA",
        )
        val koboSrc = BookSourceConfig(
            id = "kobo-1",
            name = "Kobo",
            type = BookSourceType.KOBO,
        )
        val koboBook = Book(
            id = "kobo-ent-1",
            title = "Dune",
            author = "Frank Herbert",
            downloadUrl = null,
            coverUrl = null,
            filename = "Dune - Frank Herbert.epub",
            sourceId = "kobo-1",
            sourceType = "KOBO",
        )
        val ccBook = CarrelCastCatalogBook(
            id = "kindle:B08XYZ1234",
            site = "Kindle",
            title = "Dune (Kindle)",
            author = "Frank Herbert",
            openUrl = "https://read.amazon.com/?asin=B08XYZ1234",
        )

        val index = CrossSourceBookIndex.fromStoreState(
            cwaConfigured = true,
            cwaBooks = listOf(cwaBook),
            externalSourceBooksCache = mapOf("kobo-1" to listOf(koboBook)),
            bookSources = listOf(koboSrc),
            carrelCastBooks = listOf(ccBook),
            carrelCastSourceId = "cc-1",
            carrelCastSourceLabel = "CarrelCast",
        )

        assertEquals(listOf("CarrelCast", "Kobo"), index.otherSourcesFor("cwa", cwaBook))
        assertEquals(listOf("Calibre", "CarrelCast"), index.otherSourcesFor("kobo-1", koboBook))
        assertEquals(listOf("Calibre", "Kobo"), index.otherSourcesFor("cc-1", ccBook))
        assertEquals("In Calibre, Kobo", index.formatOtherSourcesLabel(index.otherSourcesFor("cc-1", ccBook)))
    }
}
