package app.kitty.chat

import java.io.BufferedReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 服务器主动推送（/api/events）和照网页来的那几个时间常数。 */
class EventsTest {
    @Test fun recordsAreDeliveredWholeAcrossCommentsBomAndEof() {
        val wire = ": ping\n\nid: 7\nretry: 1000\n\n" +
            "event: sync\ndata: {\"a\":1}\n\n" +
            "data: x\ndata: y\nevent: note\n\n" +
            "event: sync\ndata: {\"b\":" + "\n\n" + "event: sync\ndata: {}"
        for (text in listOf(wire, "\uFEFF" + wire.replace("\n", "\r\n"))) {
            val got = mutableListOf<String>()
            var lines = 0
            // 强制字节一个一个过读边界。
            val input = object : java.io.ByteArrayInputStream(text.toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
            }
            runBlocking { readEvents(input.bufferedReader(), { lines++ }) { name, data -> got.add("$name|$data") } }
            assertEquals(listOf("sync|{\"a\":1}", "note|x\ny", "sync|{\"b\":", "sync|{}"), got)
            // 心跳和注释也各算一行，读到头（null）再算一行：连接活着与否靠的就是这个。
            assertEquals(text.count { it == '\n' } + 2, lines)
        }
        val blank = mutableListOf<String>()
        runBlocking { readEvents(BufferedReader("event: sync\n\n".reader())) { _, _ -> blank.add("x") } }
        assertTrue(blank.isEmpty())
    }

    @Test fun syncPayloadCarriesTheSameFieldsAsPolling() {
        val data = JSONObject("""{"sessions_sig":"3:1700000000000","devices_online":1,
            "session":{"count":5,"last_id":9,"leaf":9,"sig":"5:9","streaming":true,"live":"今天"}}""")
        assertEquals("3:1700000000000", data.getString("sessions_sig"))
        assertEquals(1, data.getInt("devices_online"))
        val session = data.getJSONObject("session")
        assertTrue(session.getBoolean("streaming"))
        assertEquals("今天", session.getString("live"))
        assertEquals("5:9", session.getString("sig"))
    }

    @Test fun reconnectBackoffAndPollIntervalsFollowTheWeb() {
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 5000L, 5000L), (0..5).map { eventsDelay(it) })
        assertEquals(500L, eventsDelay(-3))
        assertEquals(15_000L, pollDelay(eventsUp = true, remote = true))
        assertEquals(15_000L, pollDelay(eventsUp = true, remote = false))
        assertEquals(800L, pollDelay(eventsUp = false, remote = true))
        assertEquals(3_000L, pollDelay(eventsUp = false, remote = false))
    }

    @Test fun stalledLocalStreamIsCutOnlyWhenServerAlreadyFinished() {
        fun stalls(streaming: Boolean = true, stopped: Boolean = false, gone: Boolean = false,
                   server: Boolean = false, changed: Boolean = true, idle: Long = 4001) =
            streamStalled(streaming, stopped, gone, server, changed, idle)
        assertTrue(stalls())
        // 本机在跑工具的那段空档不算：那时服务器本来就不在回复
        assertFalse(stalls(streaming = false))
        assertFalse(stalls(stopped = true))
        assertFalse(stalls(gone = true))
        // 服务器还在写：等它，不掐
        assertFalse(stalls(server = true))
        // 记录没变：说明它真在慢慢想
        assertFalse(stalls(changed = false))
        assertFalse(stalls(idle = 4000))
        assertEquals(20_000L, RESUME_STALL_MS)
    }

    @Test fun stalledEventsReconnectAfterTwoMissedHeartbeatsAndFirstSyncRetryIsImmediate() {
        assertFalse(eventsStale(15_000))
        assertFalse(eventsStale(30_000))
        assertTrue(eventsStale(35_000))
        assertEquals(listOf(0L, 500L, 1000L, 2000L, 4000L, 5000L), (1..6).map(::syncRetryDelay))
    }

    @Test fun busyAndEditReleaseForceFreshStatusInsteadOfReplayingOldPush() = runBlocking {
        val inbox = SyncInbox()
        fun push(version: Long) = SyncInbox.Push("s", version, JSONObject())
        inbox.defer()
        inbox.defer()
        inbox.drain(blocked = true)
        val live = push(1)
        inbox.push(live)
        assertEquals(live, inbox.next(1000))
        inbox.push(push(1))
        inbox.drain(blocked = false)
        inbox.push(push(2))
        assertEquals(null, inbox.next(1000))
        inbox.drain(blocked = false)
        val latest = push(3)
        inbox.push(push(2)); inbox.push(latest)
        assertEquals(latest, inbox.next(1000))
    }

    @Test fun foregroundInterruptsAnOldRequestWithoutStoppingTheConsumer() = runBlocking {
        val inbox = SyncInbox()
        val started = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val consumer = launch {
            inbox.reconcile { started.complete(Unit); awaitCancellation() }
            assertEquals(null, inbox.next(15_000))
            inbox.reconcile { completed.complete(Unit) }
        }
        withTimeout(2_000) {
            started.await()
            inbox.request()
            completed.await()
            consumer.join()
        }
        assertFalse(consumer.isCancelled)
    }

    @Test fun foregroundServiceOnlyWhileReplyingAwayFromTheApp() {
        assertTrue(needsHold(inForeground = false, replying = true, authenticated = true))
        assertFalse(needsHold(inForeground = true, replying = true, authenticated = true))
        assertFalse(needsHold(inForeground = false, replying = false, authenticated = true))
        assertFalse(needsHold(inForeground = false, replying = true, authenticated = false))
    }
}
