package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import io.github.xchacha20_poly1305.libghostty.GhosttyImage
import io.github.xchacha20_poly1305.libghostty.GhosttyKittyPlacement
import io.github.xchacha20_poly1305.libghostty.GhosttyRenderState
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import java.util.Base64
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class KittyImageCacheTest {

    init {
        // The session posts to the main thread, which a JVM test does not have.
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    private val session = GhosttyTerminalSession(GhosttyTerminalSession.Options(columns = 20, rows = 5))
        .also { it.resize(20, 5, 10, 20) }

    @AfterTest
    fun close() {
        session.close()
        Dispatchers.resetMain()
    }

    private class Bitmap(override val width: Int, override val height: Int) : ImageBitmap {
        override val colorSpace: ColorSpace
            get() = throw UnsupportedOperationException()
        override val hasAlpha = true
        override val config = ImageBitmapConfig.Argb8888

        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) {}

        override fun prepareToDraw() {}
    }

    private fun write(text: String) = session.feedOutput(text.encodeToByteArray())

    /** Sends a 4x4 image with [id] and places it at the start of [row]. */
    private fun place(id: Int, row: Int) {
        val pixels = Base64.getEncoder().encodeToString(ByteArray(4 * 4 * 4))
        write("\u001b[${row + 1};1H\u001b_Ga=T,f=32,s=4,v=4,i=$id,q=2;$pixels\u001b\\")
    }

    private fun delete(id: Int) = write("\u001b_Ga=d,d=I,i=$id,q=2\u001b\\")

    private val render = GhosttyRenderState()

    private fun placements(): List<GhosttyKittyPlacement> {
        session.withTerminal { render.update(it) }
        return render.kittyPlacements
    }

    private fun CoroutineScope.cache(maxPixels: Long, toBitmap: (GhosttyImage) -> ImageBitmap) =
        KittyImageCache(this, onLoaded = {}, maxPixels, EmptyCoroutineContext, toBitmap)

    @Test
    fun placedImagesDoNotPushEachOtherOut() = runBlocking<Unit> {
        val loaded = mutableListOf<Int>()
        // Room for one 4x4 image.
        val cache = cache(maxPixels = 20) { image ->
            loaded += image.pixels.size
            Bitmap(image.width, image.height)
        }
        place(1, row = 0)
        place(2, row = 2)
        val both = placements()
        assertEquals(listOf(1, 2), both.map { it.imageId })
        val (first, second) = both

        cache.update(session, both)
        yield()
        assertNotNull(cache[first.imageGeneration])
        assertNull(cache[second.imageGeneration], "it does not fit next to the first, which is placed too")

        // Later frames keep the same image, and load nothing again.
        repeat(3) {
            cache.update(session, both)
            yield()
        }
        assertNotNull(cache[first.imageGeneration])
        assertNull(cache[second.imageGeneration])
        assertEquals(listOf(16), loaded)

        // Once the first image is gone, the second takes its room.
        delete(1)
        val onlySecond = placements()
        assertEquals(listOf(2), onlySecond.map { it.imageId })
        cache.update(session, onlySecond)
        yield()
        assertNull(cache[first.imageGeneration])
        assertNotNull(cache[second.imageGeneration])
        assertEquals(listOf(16, 16), loaded)
    }

    @Test
    fun imagesThatDoNotFitInMemoryDoNotLoadAgain() = runBlocking<Unit> {
        var tries = 0
        val cache = cache(maxPixels = 100) {
            tries++
            throw OutOfMemoryError()
        }
        place(1, row = 0)
        val placed = placements()
        repeat(3) {
            cache.update(session, placed)
            yield()
        }
        assertEquals(1, tries)
        assertNull(cache[placed.single().imageGeneration])
    }

    @Test
    fun aNewGenerationOfAnImageLoadsAgain() = runBlocking<Unit> {
        val cache = cache(maxPixels = 100) { Bitmap(it.width, it.height) }
        place(1, row = 0)
        val before = placements().single()
        cache.update(session, listOf(before))
        yield()
        assertNotNull(cache[before.imageGeneration])

        place(1, row = 0)
        val after = placements().first { it.imageId == 1 }
        assertEquals(before.imageId, after.imageId)
        cache.update(session, listOf(after))
        yield()
        assertNotNull(cache[after.imageGeneration])
    }
}
