package app.dslrphoto

import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PhotoType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionStateTest {
    private fun item(h: Int, name: String) = PhotoItem(h, name, 1000, "", 0x3801)

    private val photos = listOf(
        item(1, "DSC_0001.JPG"),
        item(2, "DSC_0001.NEF"),
        item(3, "IMG_0002.jpeg"),
        item(4, "IMG_0002.CR2"),
        item(5, "clip.mp4"),
    )

    @Test fun photoTypes() {
        assertEquals(
            listOf(PhotoType.JPG, PhotoType.RAW, PhotoType.JPG, PhotoType.RAW, PhotoType.OTHER),
            photos.map { it.type },
        )
    }

    @Test fun selectAllSelectsEverything() {
        val s = SelectionState<Int>()
        s.selectAll(photos.map { it.handle })
        assertEquals(5, s.count)
        assertTrue(s.allSelected(photos.map { it.handle }))
    }

    @Test fun selectAllJpgOnly() {
        val s = SelectionState<Int>()
        s.replaceWith(photos.filter { it.type == PhotoType.JPG }.map { it.handle })
        assertEquals(setOf(1, 3), s.snapshot())
    }

    @Test fun selectAllRawReplacesPreviousSelection() {
        val s = SelectionState<Int>()
        s.replaceWith(listOf(1, 3))
        s.replaceWith(photos.filter { it.type == PhotoType.RAW }.map { it.handle })
        assertEquals(setOf(2, 4), s.snapshot())
    }

    @Test fun toggleAndClear() {
        val s = SelectionState<Int>()
        assertTrue(s.toggle(1))
        assertFalse(s.toggle(1))
        s.selectAll(listOf(1, 2))
        s.clear()
        assertEquals(0, s.count)
    }

    @Test fun allSelectedFalseWhenEmptyList() {
        assertFalse(SelectionState<Int>().allSelected(emptyList()))
    }

    @Test fun retainOnlyDropsDeletedItems() {
        val s = SelectionState<Int>()
        s.selectAll(listOf(1, 2, 3))
        s.retainOnly(listOf(2, 3, 9))
        assertEquals(setOf(2, 3), s.snapshot())
    }
}
