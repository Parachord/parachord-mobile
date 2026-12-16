package com.parachord.shared.ios

import com.parachord.shared.home.WEEKLY_EXPLORATION_CONTEXT
import com.parachord.shared.recommendations.WeeklyHeader
import kotlin.test.Test
import kotlin.test.assertEquals

class IosWeeklyHeaderTest {
    private fun header(type: String) = WeeklyHeader(
        id = "pl1", contextType = type, title = "Weekly Exploration", weekLabel = "Last Week",
        blurb = "New tracks", date = null, dateLabel = "",
    )

    @Test
    fun `the header carries its context type so a link-opened weekly playlist plays as weekly`() {
        val ios = header(WEEKLY_EXPLORATION_CONTEXT).toIos()
        assertEquals(WEEKLY_EXPLORATION_CONTEXT, ios.contextType)
        assertEquals("pl1", ios.id)
        assertEquals("Last Week", ios.weekLabel)
    }
}
