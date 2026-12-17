package de.uditkaro.rax.ui.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ChooserTypesTest {
    private val known = mapOf("pdf" to "application/pdf", "png" to "image/png", "jpg" to "image/jpeg")

    private fun types(vararg accept: String) = chooserTypes(arrayOf(*accept)) { known[it] }

    @Test
    fun aFieldThatNamesNoTypeTakesAnyFile() {
        assertArrayEquals(arrayOf("*/*"), types())
        // WebView passes one empty value for a field without `accept`.
        assertArrayEquals(arrayOf("*/*"), types(""))
        assertArrayEquals(arrayOf("*/*"), types(" , "))
    }

    @Test
    fun typesAndExtensionsBecomeTypes() {
        assertArrayEquals(arrayOf("image/*"), types("image/*"))
        assertArrayEquals(arrayOf("application/pdf"), types(".pdf"))
        assertArrayEquals(arrayOf("image/png", "image/jpeg"), types(".PNG", "image/jpeg"))
        // One value can hold several, separated by commas.
        assertArrayEquals(arrayOf("image/png", "application/pdf"), types("image/png, .pdf"))
    }

    @Test
    fun repeatedTypesComeOnce() {
        assertArrayEquals(arrayOf("image/png"), types(".png", "image/png"))
    }

    @Test
    fun onlyUnknownExtensionsTakeAnyFile() {
        assertArrayEquals(arrayOf("*/*"), types(".xyz"))
        assertArrayEquals(arrayOf("application/pdf"), types(".xyz", ".pdf"))
    }
}
