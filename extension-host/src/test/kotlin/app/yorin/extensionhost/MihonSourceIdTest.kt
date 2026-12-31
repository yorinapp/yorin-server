package app.yorin.extensionhost

import app.yorin.sourcehosts.SourceIds
import eu.kanade.tachiyomi.source.online.HttpSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Mihon and Tsundoku source ids stay Mihon's formula (users' libraries name them); the hosted formats' ids are
 * namespaced, so an IReader source for the same site (IReader uses the same formula) gets another id.
 */
class MihonSourceIdTest {
    private class ExampleSite : HttpSource() {
        override val name = "Example Site"
        override val lang = "en"
        override val supportsLatest = false
        override val baseUrl = "https://site.example.test"
    }

    @Test
    fun `the Mihon id formula is unchanged and an IReader source for the same site differs`() {
        val mihon = ExampleSite().id
        // MD5("example site/en/1"), first 8 bytes big-endian, sign bit cleared (Mihon's HttpSource.generateId).
        assertEquals(7488852940346251351L, mihon)
        assertNotEquals(mihon, SourceIds.of("ireader", mihon.toString()))
        assertNotEquals(mihon, SourceIds.of("kotatsu", "Example Site"))
        assertNotEquals(mihon, SourceIds.of("shosetsu", "1"))
    }
}
