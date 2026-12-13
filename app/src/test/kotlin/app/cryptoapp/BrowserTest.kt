package app.cryptoapp

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserTest {
    private val list = listOf(
        VEntry("b.mp4", false, "1", 300), VEntry("Zoo", true, "2"), VEntry("A.jpg", false, "3", 100),
        VEntry("c.jpg", false, "4", -1), VEntry("alpha", true, "5"), VEntry("d.gif", false, "6", 300),
    )
    private fun names(by: Sort) = sorted(list, by).map { it.name }

    @Test fun foldersFirstThenFilesByName() =
        assertEquals(listOf("alpha", "Zoo", "A.jpg", "b.mp4", "c.jpg", "d.gif"), names(Sort.Name))

    @Test fun largestFirstUnknownSizeLastTiesByName() =
        assertEquals(listOf("alpha", "Zoo", "b.mp4", "d.gif", "A.jpg", "c.jpg"), names(Sort.Size))

    @Test fun byExtensionThenName() =
        assertEquals(listOf("alpha", "Zoo", "d.gif", "A.jpg", "c.jpg", "b.mp4"), names(Sort.Type))
}
