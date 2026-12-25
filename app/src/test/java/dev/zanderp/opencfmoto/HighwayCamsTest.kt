// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import dev.zanderp.opencfmoto.HighwayCams.Camera
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HighwayCamsTest {
    private val duta = Camera("NKVE-01.jpg", "JALAN DUTA KM28.2 NB", "duta")
    private val shahAlam = Camera("NKVE-02.jpg", "SHAH ALAM KM9.45 SB", "shah")
    private val shuffled = listOf(shahAlam.copy(file = "NKVE-01.jpg"), duta.copy(file = "NKVE-02.jpg"))

    private fun photo(tag: Int) = HighwayCams.Photo(byteArrayOf(tag.toByte()), 1L, 0L)

    @Test fun reshuffleDuringDownloadIsReloadedWithTheNewNames() {
        val lists = ArrayDeque(listOf(listOf(duta, shahAlam), shuffled, shuffled))
        var fetched = 0
        val shots = HighwayCams.load({ lists.removeFirst() }) { photo(++fetched) }
        assertEquals(4, fetched)
        // Only photos from the second pass, each under the name of the new list.
        assertEquals(listOf("duta" to 4, "shah" to 3), shots.map { it.camera.id to it.photo!!.jpeg[0].toInt() })
    }

    @Test fun neverShowsPhotosWhenTheListKeepsChanging() {
        var n = 0
        assertThrows(IOException::class.java) {
            HighwayCams.load({ if (n++ % 2 == 0) listOf(duta, shahAlam) else shuffled }) { photo(1) }
        }
    }

    @Test fun oneBrokenCameraDoesNotHideTheOthers() {
        val shots = HighwayCams.load({ listOf(duta, shahAlam) }) { if (it == duta) throw IOException() else photo(1) }
        assertNull(shots.first { it.camera == duta }.photo)
        assertEquals(1, shots.count { it.photo != null })
    }

    @Test fun emptyListIsAnError() {
        assertThrows(IOException::class.java) { HighwayCams.load({ emptyList() }) { photo(1) } }
    }

    @Test fun rejectsFilesOutsideTheFolder() {
        assertNull(HighwayCams.camera("../x.jpg", "A", "a"))
        assertNull(HighwayCams.camera("http://x/a.jpg", "A", "a"))
        assertEquals("a", HighwayCams.camera("A-1.jpg", " ", "a")!!.name)
    }

    @Test fun splitsTheDirection() {
        assertEquals("SHAH ALAM KM9.45" to "SB", HighwayCams.splitDirection("SHAH ALAM KM9.45 SB"))
        assertEquals("KL SEREMBAN" to null, HighwayCams.splitDirection("KL SEREMBAN"))
        assertEquals("" to null, HighwayCams.splitDirection(""))
    }

    @Test fun highwaysAreUnique() {
        assertEquals(32, HighwayCams.HIGHWAYS.map { it.folder }.toSet().size)
        assertTrue(HighwayCams.HIGHWAYS.map { it.label }.toSet().size == 32)
    }
}
