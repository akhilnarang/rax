package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.ui.graphics.ImageBitmap
import io.github.xchacha20_poly1305.libghostty.GhosttyImage
import io.github.xchacha20_poly1305.libghostty.GhosttyKittyPlacement
import io.github.xchacha20_poly1305.libghostty.GhosttyTerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Kitty graphics images as bitmaps, kept by image generation within a budget of [maxPixels]. An image loads on
 * [loadContext], off the main thread, and [onLoaded] runs on the main thread once it can be drawn.
 *
 * The images the frame places come first. To make room for one of them, the images the frame does not place are
 * evicted, the one used longest ago first. An image that does not fit next to the other placed ones does not load and
 * is not drawn, so the placed images do not push each other out in turn.
 *
 * Main thread only.
 */
internal class KittyImageCache(
    private val scope: CoroutineScope,
    private val onLoaded: () -> Unit,
    private val maxPixels: Long = GhosttyKittyPlacement.MAX_IMAGE_PIXELS,
    private val loadContext: CoroutineContext = Dispatchers.Default,
    private val toBitmap: (GhosttyImage) -> ImageBitmap = { imageBitmapOf(it.width, it.height, it.pixels) },
) {
    private val images = LinkedHashMap<Long, ImageBitmap>(16, 0.75f, true)

    /** The images that load, by generation. */
    private val loading = HashMap<Long, Job>()

    /** The images that did not fit in memory, which do not load again. */
    private val tooLarge = HashSet<Long>()

    /** The pixels of [images] and of the images that load. */
    private var pixels = 0L

    operator fun get(generation: Long): ImageBitmap? = images[generation]

    /** Starts to load the images of [placements] that are not loaded yet, as far as the budget allows. */
    fun update(session: GhosttyTerminalSession, placements: List<GhosttyKittyPlacement>) {
        for (placement in placements) {
            val generation = placement.imageGeneration
            if (generation in images || generation in loading || generation in tooLarge) continue
            val size = placement.imagePixels
            if (size <= 0 || !makeRoom(size, placements)) continue
            pixels += size
            loading[generation] = scope.launch {
                val bitmap = try {
                    withContext(loadContext) { session.withTerminal { it.kittyImage(placement) }?.let(toBitmap) }
                } catch (_: OutOfMemoryError) {
                    tooLarge += generation
                    null
                }
                loading -= generation
                if (bitmap == null) {
                    pixels -= size
                } else {
                    images[generation] = bitmap
                    onLoaded()
                }
            }
        }
    }

    /**
     * Evicts images [placements] does not place until [size] more pixels fit. Evicts nothing and returns false when
     * they do not fit even then.
     */
    private fun makeRoom(size: Long, placements: List<GhosttyKittyPlacement>): Boolean {
        if (pixels + size <= maxPixels) return true
        val placed = placements.mapTo(HashSet()) { it.imageGeneration }
        val evictable = images.entries.filter { it.key !in placed }
        if (pixels - evictable.sumOf { it.value.pixelCount } + size > maxPixels) return false
        for ((generation, image) in evictable) {
            if (pixels + size <= maxPixels) break
            images -= generation
            pixels -= image.pixelCount
        }
        return true
    }

    fun clear() {
        loading.values.forEach { it.cancel() }
        loading.clear()
        images.clear()
        tooLarge.clear()
        pixels = 0
    }

    private val ImageBitmap.pixelCount: Long
        get() = width.toLong() * height
}
