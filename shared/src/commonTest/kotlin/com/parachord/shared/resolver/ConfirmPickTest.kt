package com.parachord.shared.resolver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** [confirmPick]: a plug-in's `confirmSources` on the one result the app picked (#1007, desktop parachord#1740). */
class ConfirmPickTest {

    private val pick = """{"title":"Clover","artist":"Tundra 212","bandcampUrl":"https://t.bandcamp.com/track/clover","bandcampTrackId":7}"""

    private suspend fun confirmed(answer: String?, tookMs: Long = 100) = confirmPick(pick, tookMs) { answer }

    @Test fun aPlugInWithNoCheckKeepsThePick() = runTest { assertEquals(pick, confirmed(null)) }

    @Test fun itIsAskedOnceWithAListHoldingOnlyThePick() = runTest {
        val asked = mutableListOf<String>()
        confirmPick(pick, 100) { asked += it; null }
        val list = Json.parseToJsonElement(asked.single()).jsonArray
        assertEquals(listOf(Json.parseToJsonElement(pick)), list.toList())
    }

    @Test fun theAnswerIsLaidOverThePickAndLosesNoField() = runTest {
        val out = confirmed("""[{"streamable":false,"title":"Clover (Deluxe)"}]""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals(false, pluginStreamable(out))
        assertEquals("\"Clover (Deluxe)\"", obj["title"].toString())
        assertEquals("7", obj["bandcampTrackId"].toString())
        assertEquals("7", pluginBandcampTrackId(out))
        assertEquals("\"Tundra 212\"", obj["artist"].toString())
    }

    @Test fun onlyTheFirstEntryIsRead() = runTest {
        val out = confirmed("""[{"streamable":true},{"title":"Another","streamable":false}]""")
        assertEquals(true, pluginStreamable(out))
        assertEquals("\"Clover\"", Json.parseToJsonElement(out).jsonObject["title"].toString())
    }

    @Test fun anAnswerThatIsntAListOfTracksKeepsThePick() = runTest {
        for (bad in listOf("", "null", "[]", "[null]", "[[]]", "[\"x\"]", "\"x\"", "7", "not json", """{"streamable":false}""")) {
            assertEquals(pick, confirmed(bad), bad)
        }
    }

    @Test fun aCheckThatThrowsKeepsThePick() = runTest {
        assertEquals(pick, confirmPick(pick, 100) { throw IllegalStateException("offline") })
    }

    @Test fun aCheckThatDoesntAnswerInTimeKeepsThePick() = runTest {
        assertEquals(pick, confirmPick(pick, 100) { delay(CONFIRM_BUDGET_MS + 1); """[{"streamable":false}]""" })
        val inTime = confirmPick(pick, 100) { delay(CONFIRM_BUDGET_MS - 1); """[{"streamable":false}]""" }
        assertEquals(false, pluginStreamable(inTime))
    }

    @Test fun anAnswerThatMakesTheTrackUnreadableKeepsThePick() = runTest {
        assertEquals(pick, confirmPick(pick, 100, readable = { false }) { """[{"title":{}}]""" })
    }

    @Test fun aSlowResolveIsntChecked() = runTest {
        var asked = 0
        assertEquals(pick, confirmPick(pick, CONFIRM_START_BY_MS + 1) { asked++; """[{"streamable":false}]""" })
        assertEquals(0, asked)
        confirmPick(pick, CONFIRM_START_BY_MS) { asked++; null }
        assertEquals(1, asked)
    }

    @Test fun cancellingTheResolveIsntSwallowed() = runTest {
        assertFailsWith<CancellationException> { confirmPick(pick, 100) { throw CancellationException("stop") } }
    }

    @Test fun onlyALiteralBooleanSaysWhetherItStreams() {
        assertEquals(false, pluginStreamable("""{"streamable":false}"""))
        assertEquals(true, pluginStreamable("""{"streamable":true}"""))
        for (v in listOf("\"false\"", "0", "null", "{}", "[]")) assertNull(pluginStreamable("""{"streamable":$v}"""), v)
        assertNull(pluginStreamable("{}"))
        assertNull(pluginStreamable("nope"))
    }
}
