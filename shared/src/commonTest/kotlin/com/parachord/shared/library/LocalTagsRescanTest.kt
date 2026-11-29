package com.parachord.shared.library

import com.parachord.shared.library.LocalTagsRescan.Action
import com.parachord.shared.store.KvStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalTagsRescanTest {
    private val kv = KvStore(MapSettings())

    @Test fun `files and permission means scan`() = runTest {
        assertEquals(Action.SCAN, LocalTagsRescan.decide(kv, { 12 }, canRead = true))
        assertFalse(kv.getBoolean(LocalTagsRescan.DONE_KEY))
    }

    @Test fun `no files means skip and done`() = runTest {
        assertEquals(Action.SKIP, LocalTagsRescan.decide(kv, { 0 }, canRead = true))
        assertTrue(kv.getBoolean(LocalTagsRescan.DONE_KEY))
    }

    @Test fun `no permission waits for the next launch`() = runTest {
        assertEquals(Action.LATER, LocalTagsRescan.decide(kv, { 12 }, canRead = false))
        assertFalse(kv.getBoolean(LocalTagsRescan.DONE_KEY))
    }

    @Test fun `done stays done`() = runTest {
        LocalTagsRescan.markDone(kv)
        assertEquals(Action.SKIP, LocalTagsRescan.decide(kv, { 12 }, canRead = true))
    }
}
