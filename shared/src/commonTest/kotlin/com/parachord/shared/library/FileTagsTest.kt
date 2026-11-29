package com.parachord.shared.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FileTagsTest {
    @Test fun `a number with a disc splits into both`() {
        assertEquals(DiscTrack(3, 5), MediaStoreTrackNumber.split(3005))
    }

    @Test fun `a plain track number has no disc`() {
        assertEquals(DiscTrack(null, 7), MediaStoreTrackNumber.split(7))
    }

    @Test fun `zero and missing are unset`() {
        assertEquals(DiscTrack(null, null), MediaStoreTrackNumber.split(0))
        assertEquals(DiscTrack(null, null), MediaStoreTrackNumber.split(null))
    }

    @Test fun `a disc with no track keeps the disc`() {
        assertEquals(DiscTrack(2, null), MediaStoreTrackNumber.split(2000))
    }

    @Test fun `tag numbers and years`() {
        assertNull(tagNumberOrNull(0))
        assertEquals(4, tagNumberOrNull(4))
        assertEquals(2019, tagYearOrNull("2019-05-03"))
        assertNull(tagYearOrNull("May 2019"))
        assertNull(tagYearOrNull(null))
        assertNull(tagYearOrNull("0000"))
    }
}
