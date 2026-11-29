package com.parachord.shared.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class AppendOnlyPushTest {

    @Test
    fun `a playlist that holds everything needs nothing appended`() {
        assertEquals(emptyList(), AppendOnlyPush.missingIds(listOf("a", "b", "c"), listOf("a", "b", "c")))
    }

    @Test
    fun `only the tracks it lacks are appended — in order`() {
        assertEquals(listOf("b", "d"), AppendOnlyPush.missingIds(listOf("a", "c"), listOf("a", "b", "c", "d")))
    }

    @Test
    fun `a repeated track is appended only as often as it's missing`() {
        assertEquals(listOf("a"), AppendOnlyPush.missingIds(listOf("a", "b"), listOf("a", "a", "b")))
        assertEquals(emptyList(), AppendOnlyPush.missingIds(listOf("a", "a", "b"), listOf("a", "b")))
    }

    @Test
    fun `an empty playlist gets the whole list`() {
        assertEquals(listOf("a", "b"), AppendOnlyPush.missingIds(emptyList(), listOf("a", "b")))
    }

    // ── A song Apple lists under another id (#883, desktop parachord#1706) ──

    private fun t(id: String, artist: String, title: String) = PushedTrack(id, trackNameKey(artist, title))

    @Test
    fun `a song the remote lists under another id isn't appended`() {
        val present = listOf(t("999", "Winter Sleep", "We're Sleeping"))
        val intended = listOf(t("111", "Winter Sleep", "We're Sleeping"))
        val plan = AppendOnlyPush.plan(present, intended)
        assertEquals(emptyList(), plan.toAppend)
        assertEquals(listOf("999"), plan.replaceIds, "a replace keeps the id Apple already has")
    }

    @Test
    fun `a different song by the same artist is still appended`() {
        val present = listOf(t("999", "Winter Sleep", "We're Sleeping"))
        val intended = listOf(t("111", "Winter Sleep", "We're Sleeping"), t("222", "Winter Sleep", "Cold Hands"))
        assertEquals(listOf("222"), AppendOnlyPush.plan(present, intended).toAppend)
    }

    @Test
    fun `names match the way sync's identity does — case and punctuation aside`() {
        val present = listOf(t("999", "winter sleep", "Were Sleeping"))
        val intended = listOf(t("111", "Winter Sleep", "We're Sleeping!"))
        assertEquals(trackNameKey("winter sleep", "Were Sleeping"), trackNameKey("Winter Sleep", "We're Sleeping!"))
        assertEquals(emptyList(), AppendOnlyPush.plan(present, intended).toAppend)
    }

    @Test
    fun `a remote track whose own id is wanted doesn't stand in for another`() {
        // The remote's "999" is itself on the list, so it can't also count as "111".
        val present = listOf(t("999", "A", "Song"))
        val intended = listOf(t("999", "A", "Song"), t("111", "A", "Song"))
        val plan = AppendOnlyPush.plan(present, intended)
        assertEquals(listOf("111"), plan.toAppend)
        assertEquals(listOf("999", "111"), plan.replaceIds)
    }

    @Test
    fun `each remote track stands in for one intended id`() {
        val present = listOf(t("999", "A", "Song"))
        val intended = listOf(t("111", "A", "Song"), t("112", "A", "Song"))
        val plan = AppendOnlyPush.plan(present, intended)
        assertEquals(listOf("112"), plan.toAppend)
        assertEquals(listOf("999", "112"), plan.replaceIds)
    }

    @Test
    fun `no names means ids only — as before`() {
        val plan = AppendOnlyPush.plan(listOf(PushedTrack("999", null)), listOf(PushedTrack("111", null)))
        assertEquals(listOf("111"), plan.toAppend)
        assertEquals(listOf("111"), plan.replaceIds)
    }
}
