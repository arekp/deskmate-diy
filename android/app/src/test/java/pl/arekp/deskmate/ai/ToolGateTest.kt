package pl.arekp.deskmate.ai

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolGateTest {
    private var count = 0
    private val timer = object : AssistantTool {
        override val name = "set_timer"
        override val description = ""
        override val inputSchema = JSONObject()
        override suspend fun run(input: JSONObject): ToolResult {
            count++
            yield()
            return ToolResult.text("alarm $count")
        }
    }

    @Test fun retrySharesResultButNextTurnIsIndependent() = runBlocking {
        val turn = ToolGate { true }
        val args = JSONObject().put("seconds", 10).put("label", "herbata")
        val live = async { turn.guard(timer).run(args) }
        val fallback = async {
            turn.guard(timer).run(JSONObject().put("label", "herbata").put("seconds", 10))
        }
        assertEquals(live.await().text, fallback.await().text)
        assertEquals(1, count)
        ToolGate { true }.guard(timer).run(args)
        assertEquals(2, count)
    }

    @Test fun privacyBlocksExistingToolsIncludingCachedResults() = runBlocking {
        var access = true
        val guarded = ToolGate { access }.guard(timer)
        val args = JSONObject().put("seconds", 10)
        assertFalse(guarded.run(args).isError)
        access = false
        assertTrue(guarded.run(args).isError)
        assertTrue(guarded.run(JSONObject().put("seconds", 20)).isError)
        assertEquals(1, count)
    }
}
