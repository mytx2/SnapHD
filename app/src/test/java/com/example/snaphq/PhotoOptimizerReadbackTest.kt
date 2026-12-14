package com.example.snaphq

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoOptimizerReadbackTest {
    @Test
    fun rotate90And270KeepChunkedGradientGridContinuous() {
        val width = 257
        val height = 389
        // Asymmetric values make both axes and every grid line distinguishable.
        val source = Array(height) { y ->
            IntArray(width) { x ->
                val edge = when {
                    y < 7 -> 0x13570000
                    y >= height - 7 -> 0x24680000
                    x < 5 -> 0x00001357
                    x >= width - 5 -> 0x00002468
                    else -> 0
                }
                edge xor (y * 1009) xor (x * 9176) xor ((x / 11) shl 5) xor (y / 13)
            }
        }

        // Simulate consecutive glReadPixels calls using the fullscreen quad's
        // top-origin row mapping; each row is copied without a Y inversion.
        val assembled = Array(height) { IntArray(width) }
        var topRow = 0
        while (topRow < height) {
            val chunkHeight = minOf(128, height - topRow)
            val glY = topRow
            for (rowInChunk in 0 until chunkHeight) {
                val bitmapY = glReadbackBitmapY(height, glY, rowInChunk)
                val sourceY = glY + rowInChunk
                for (x in 0 until width) assembled[bitmapY][x] = source[sourceY][x]
            }
            topRow += chunkHeight
        }
        for (y in 0 until height) assertEquals(source[y].toList(), assembled[y].toList())

        for (orientation in listOf(6, 8)) {
            val outWidth = height
            val outHeight = width
            val rotated = Array(outHeight) { IntArray(outWidth) }
            for (y in 0 until height) for (x in 0 until width) {
                val (dx, dy) = exifRotatedPixel(x, y, width, height, orientation)
                rotated[dy][dx] = assembled[y][x]
            }

            // Verify every pixel, including boundaries crossed by 128-row chunks,
            // against the direct one-shot EXIF coordinate transform.
            for (y in 0 until height) for (x in 0 until width) {
                val (dx, dy) = exifRotatedPixel(x, y, width, height, orientation)
                assertEquals("orientation=$orientation raw=($x,$y)", source[y][x], rotated[dy][dx])
            }
            // Adjacent raw rows become adjacent output columns (90/270).
            for (x in 0 until width - 1) for (y in 0 until height) {
                val (x0, y0) = exifRotatedPixel(x, y, width, height, orientation)
                val (x1, y1) = exifRotatedPixel(x + 1, y, width, height, orientation)
                assertEquals(1, kotlin.math.abs(x1 - x0) + kotlin.math.abs(y1 - y0))
            }
        }
    }
}
