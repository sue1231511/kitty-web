package app.kitty.chat

import app.kitty.band.data.*
import kotlinx.coroutines.runBlocking
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiManualSample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class HeartCheckinTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = SqliteBandStore(app)
    private val t = 1_800_000_000_000L
    private val minute = 60_000L
    private fun sample(ts: Long, bpm: Int?, steps: Int? = 0) = MinuteRow(ts, steps, null, null, bpm, null, null, null)
    private fun push(rows: List<MinuteRow>) = store.apply(StoredFile(byteArrayOf(1), t, true, minutes = rows))
    private fun rest(at: Long, bpm: Int) = (5 downTo 0).map { sample(at - it * minute, if (it == 0) bpm else 70) }
    private fun pending(now: Long = t) = store.collectHeartCheckins("login", now)

    @Test fun onlyNewReadingsTriggerAndCooldownSurvivesReopen() {
        push(rest(t, 120))
        val first = pending().single()
        assertEquals("rest_high", first.kind)
        assertEquals(120, first.bpm)
        val reopened = SqliteBandStore(app)
        assertEquals(first, reopened.collectHeartCheckins("login", t + 1).single())
        reopened.finishHeartCheckin(first.cid)
        push(listOf(sample(t + minute, 45), sample(t + 2 * minute, 130)))
        val low = pending(t + 30 * minute - 1).single()
        assertEquals("rest_low", low.kind)
        store.finishHeartCheckin(low.cid)
        push(listOf(sample(t + 2 * minute, 130)))
        assertTrue(pending(t + 30 * minute).isEmpty())
        push(listOf(sample(t + 3 * minute, 120)))
        assertNotEquals(first.cid, pending(t + 30 * minute).single().cid)
        store.wipe()
        assertTrue(pending().isEmpty())
    }

    @Test fun sleepIntervalAndStepsAreResolvedAfterTheWholeSync() {
        push(listOf(sample(t - 1, 101), sample(t, 100), sample(t + minute, 119)))
        val sleep = XiaomiSleepTimeSample().apply { timestamp = t; wakeupTime = t + minute }
        store.apply(StoredFile(byteArrayOf(2), t, true, sleeps = listOf(sleep)))
        val hit = pending().single()
        assertEquals("sleep_high", hit.kind)
        assertEquals(t, hit.time)
        assertEquals(100, hit.bpm)
        store.finishHeartCheckin(hit.cid)
        val detail = StoredFile(byteArrayOf(3), t, true, sleeps = listOf(sleep),
            heartRate = listOf(t to listOf(MinuteRate(t, 104))))
        store.apply(detail)
        val fromPulses = pending(t + 30 * minute).single()
        assertEquals(104, fromPulses.bpm)
        store.finishHeartCheckin(fromPulses.cid)
        store.apply(detail)
        assertTrue(pending(t + 60 * minute).isEmpty())
    }

    @Test fun manualMeasurementUsesTheSameSixMinuteWindowAndNeverCrossesLogins() {
        val manual = XiaomiManualSample().apply { timestamp = t + 32000; type = ManualRow.TYPE_HR; value = 10 }
        store.apply(StoredFile(byteArrayOf(2), t, true, manual = listOf(manual)))
        push(rest(t, 70))
        assertEquals("rest_low", pending().single().kind)
        assertTrue(store.collectHeartCheckins("other", t).isEmpty())
        push(listOf(sample(t + minute, 120)))
        assertTrue(store.collectHeartCheckins(null, t).isEmpty())
        assertTrue(pending().isEmpty())
    }

    @Test fun onlyTheCheckinIsSentAndRetriesReuseTheSameId() = runBlocking {
        push(rest(t, 120))
        val alert = pending().single()
        var code = 409
        var reason = "session_busy"
        val api = KittyApi("https://example.invalid", "mock") { url ->
            assertEquals("/api/band/checkin", url.path)
            object : FakeApi(url, if (code == 200) """{"ok":true}""" else """{"code":"$reason"}""", code) {
                override fun getResponseCode(): Int {
                    assertEquals("POST", requestMethod)
                    val json = JSONObject(sent.toString("UTF-8"))
                    assertEquals(4, json.length())
                    assertEquals("rest_high", json.getString("kind"))
                    assertEquals(120, json.getInt("bpm"))
                    assertEquals("2027-01-15T16:00:00+08:00", json.getString("time"))
                    assertEquals(alert.cid, json.getString("client_msg_id"))
                    return super.getResponseCode()
                }
            }
        }
        val zone = ZoneId.of("Asia/Shanghai")
        assertFalse(sendCheckin(api, alert, zone))
        code = 503; reason = "generation_failed"
        assertFalse(sendCheckin(api, alert, zone))
        code = 409; reason = "stopped"
        assertTrue(sendCheckin(api, alert, zone))
        code = 200
        assertTrue(sendCheckin(api, alert, zone))
    }
}
