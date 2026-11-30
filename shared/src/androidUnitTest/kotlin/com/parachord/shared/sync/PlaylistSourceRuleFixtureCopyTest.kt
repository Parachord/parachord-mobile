package com.parachord.shared.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The cases in [PLAYLIST_SOURCE_RULE_CASES] are desktop's file, unchanged. */
class PlaylistSourceRuleFixtureCopyTest {
    @Test fun theKotlinCopyMatchesTheFixtureFile() {
        val file = File("src/commonTest/fixtures/playlist-source-rule-cases.json").readText()
        assertEquals(file, PLAYLIST_SOURCE_RULE_CASES)
    }
}
