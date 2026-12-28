package dev.herdr.mobile.session

import kotlin.test.Test
import kotlin.test.assertEquals

class UploadsTest {
    @Test
    fun keepsTheNameWithWhatItIsNow() {
        assertEquals("PXL_20261108.png", named("PXL_20261108.png", "png", 0))
        // A camera's HEIC goes as a JPEG: its name says so.
        assertEquals("IMG_0042.jpg", named("IMG_0042.HEIC", "jpg", 0))
        assertEquals("archive.tar.jpg", named("archive.tar.gz", "jpg", 0))
    }

    @Test
    fun noNameIsMadeUp() {
        assertEquals("image-1700000000000.png", named(null, "png", 1_700_000_000_000))
        assertEquals("image-5.jpg", named(".jpg", "jpg", 5))
    }

    @Test
    fun aNameIsOneFile() {
        assertEquals("a_b.png", named("a/b.png", "png", 0))
    }

    @Test
    fun aFileKeepsItsName() {
        assertEquals("build log (2).txt", fileName("build log (2).txt", 0))
        assertEquals("a_b.csv", fileName("a/b.csv", 0))
        assertEquals("a_b.csv", fileName("a\\b.csv", 0))
        assertEquals("file-7", fileName(null, 7))
        assertEquals("file-7", fileName(" ", 7))
    }

    // A pasted line break runs the line before it.
    @Test
    fun aNameHasNoControlCharacters() {
        assertEquals("arm -rf ~.txt", fileName("a\r\nrm -rf ~\u0000.txt", 0))
        assertEquals("a[31mb.png", named("a\u001b[31mb\u007f\u0085\u2028.png", "png", 0))
        assertEquals("file-7", fileName("\n\u0000", 7))
        assertEquals("file-7", fileName("..", 7))
        assertEquals("image-7.png", named("\r\n.png", "png", 7))
        // Everything else is the person's own.
        assertEquals("día 🧑‍💻.md", fileName("día 🧑‍💻.md", 0))
    }

    @Test
    fun tooBigSaysWhatTakesIt() {
        assertEquals("dump.sql is over 8 MB, the most herdr-core takes in one file", tooBig("dump.sql"))
    }
}
