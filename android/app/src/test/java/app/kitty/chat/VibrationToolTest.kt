package app.kitty.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VibrationToolTest {
    private fun duration(ms: Any) = JSONObject().put("duration_ms", ms)
    private fun pattern(ms: String) = JSONObject().put("pattern_ms", JSONArray(ms))

    @Test fun continuousVibrationIncludesBothEndpoints() {
        assertArrayEquals(longArrayOf(0, 1), parseVibration(duration(1)))
        assertArrayEquals(longArrayOf(0, 5000), parseVibration(duration(5000)))
    }

    @Test fun rhythmStartsImmediatelyAndCountsPauses() {
        assertArrayEquals(longArrayOf(0, 100, 4700, 200), parseVibration(pattern("[100,4700,200]")))
        assertArrayEquals(longArrayOf(0, 100, 4900), parseVibration(pattern("[100,4900]")))
        for (bad in listOf("[100,4701,200]", "[100,4901]", "[5000,1,1]")) {
            assertThrows(IllegalArgumentException::class.java) { parseVibration(pattern(bad)) }
        }
    }

    @Test fun acceptsExactlyOneKnownArgumentWithIntegerMilliseconds() {
        for (bad in listOf(JSONObject(), duration(50).put("pattern_ms", JSONArray("[10]")),
            duration(50).put("extra", 1), JSONObject().put("other", 1), JSONObject().put("pattern_ms", 100),
            pattern("[]"), pattern("[100,0,200]"))) {
            assertThrows(IllegalArgumentException::class.java) { parseVibration(bad) }
        }
        for (value in listOf(-1, 0, 5001, Long.MAX_VALUE, 1.5, "100", true, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { parseVibration(duration(value)) }
            val input = JSONObject().put("pattern_ms", JSONArray().put(100).put(value).put(100))
            assertThrows(IllegalArgumentException::class.java) { parseVibration(input) }
        }
    }

    @Test fun advertisedSchemaAndReturnedCallUseTheSameTool() {
        val body = Outbound(JSONArray().put(chatText("模拟")), null).body("s", true)
        val tool = body.getJSONArray("tools").rows().single { it.getString("name") == "vibrate" }
        val schema = tool.getJSONObject("input_schema")
        assertEquals(1, schema.getInt("minProperties"))
        assertEquals(1, schema.getInt("maxProperties"))
        assertFalse(schema.getBoolean("additionalProperties"))
        val props = schema.getJSONObject("properties")
        assertEquals(5000, props.getJSONObject("duration_ms").getInt("maximum"))
        assertEquals("integer", props.getJSONObject("pattern_ms").getJSONObject("items").getString("type"))
        val call = JSONObject().put("type", "tool_use").put("name", tool.getString("name"))
            .put("id", "v1").put("input", pattern("[100,150,200]"))
        val frame = StreamFrame(blocks = JSONArray().put(call), stopReason = "tool_use")
        val received = toolsForClient(frame).single()
        assertEquals("v1", received.getString("id"))
        assertArrayEquals(longArrayOf(0, 100, 150, 200), parseVibration(received.getJSONObject("input")))
    }
}
