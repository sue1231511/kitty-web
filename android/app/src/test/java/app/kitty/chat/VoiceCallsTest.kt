package app.kitty.chat

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KittyApplication::class, manifest = Config.NONE)
class VoiceCallsTest {
    private val app = RuntimeEnvironment.getApplication() as KittyApplication
    private val calls = app.calls
    private val notifications = app.getSystemService(NotificationManager::class.java)!!
    private val requests = CopyOnWriteArrayList<FakeApi>()
    private val original = AppConfig.current
    private val enabled = ServerConfig(voiceUrl = "https://voice.example.invalid", ringEnabled = true)

    @Before fun setup() { configure(enabled) }
    @After fun reset() {
        calls.logout()
        configure(original)
    }

    private fun configure(config: ServerConfig) {
        AppConfig.current = config
        calls.configChanged()
    }

    private fun login(ok: Boolean = true) {
        calls.login(KittyApi("https://example.invalid", "fixture") { url ->
            val body = if (url.path == "/api/ring") """{"ring":null}""" else """{"ok":$ok,"status":"answered"}"""
            FakeApi(url, body).also { requests.add(it) }
        })
        await { requests.any { it.url.path == "/api/ring" && it.closed } }
    }

    private fun await(done: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(300) {
            main.idle()
            if (done()) return
            Thread.sleep(5)
        }
        fail("未收到预期的模拟事件")
    }

    private fun ring() = calls.receive(JSONObject().put("type", "ring").put("id", "abc")
        .put("expires_at", System.currentTimeMillis() + 5000L))

    @Test fun noEndpointBlocksAllCallsButDisablingRingStillAllowsDial() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val api = KittyApi("https://example.invalid", "fixture") { url ->
            FakeApi(url, """{"ok":true}""").also { requests.add(it) }
        }
        calls.foreground(activity)
        try {
            configure(enabled.copy(voiceUrl = ""))
            calls.login(api); calls.check(); ring(); calls.dial(api, null)
            assertNull(calls.active); assertNull(calls.ringing)
            assertNull(shadowOf(activity).nextStartedActivity)
            configure(enabled.copy(ringEnabled = false))
            calls.check(); ring(); calls.dial(api, null)
            assertNull(calls.ringing); assertNotNull(calls.active)
            assertEquals(VoiceActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
            configure(enabled.copy(voiceUrl = ""))
            assertNull(calls.active)
            await { requests.any { it.closed } }
            assertEquals(listOf("/api/call/out"), requests.map { it.url.path })
        } finally {
            calls.background(activity)
            controller.pause().stop().destroy()
        }
    }

    @Test fun disablingWithdrawsNotificationAndReenableDoesNotReplayOldRing() {
        login(); ring()
        configure(enabled.copy(assistantName = "测试助手"))
        val notification = notifications.activeNotifications.single().notification
        val caller = notification.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
        assertEquals("测试助手", caller?.name?.toString())
        configure(enabled.copy(ringEnabled = false))
        assertNull(calls.ringing)
        assertTrue(notifications.activeNotifications.isEmpty())
        calls.respond("abc", true); calls.check(); ring()
        assertNull(calls.answering); assertNull(calls.ringing)
        configure(enabled)
        await { requests.count { it.closed } >= 2 }
        ring()
        assertNull(calls.ringing)
        calls.receive(JSONObject().put("type", "ring").put("id", "new").put("expires_at", System.currentTimeMillis() + 5000))
        assertEquals("new", calls.ringing?.id)
        assertEquals(listOf("/api/ring", "/api/ring"), requests.map { it.url.path })
    }

    @Test fun disablingDisconnectsOutstandingSnapshotAndDropsItsResult() {
        val reading = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val snapshot = JSONObject().put("ring", JSONObject().put("id", "late").put("status", "ringing")
            .put("expires_at", System.currentTimeMillis() + 10_000)).toString()
        calls.login(KittyApi("https://example.invalid", "fixture") { url ->
            object : FakeApi(url, snapshot) {
                override fun getInputStream(): java.io.InputStream {
                    reading.countDown()
                    disconnected.await(5, TimeUnit.SECONDS)
                    returned.countDown()
                    return super.getInputStream()
                }
                override fun disconnect() {
                    super.disconnect()
                    disconnected.countDown()
                }
            }
        })
        await { reading.count == 0L }
        configure(enabled.copy(ringEnabled = false))
        await { returned.count == 0L }
        assertNull(calls.ringing)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun switchingOffAndBackDuringAnswerSettlesLateSuccessWithoutOpeningVoice() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        calls.login(KittyApi("https://example.invalid", "fixture") { url ->
            object : FakeApi(url, if (url.path == "/api/ring") """{"ring":null}""" else """{"ok":true}""") {
                override fun getInputStream(): java.io.InputStream {
                    if (url.path.endsWith("/answer")) {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                    return super.getInputStream()
                }
            }.also { requests.add(it) }
        })
        try {
            ring(); calls.respond("abc", true)
            await { started.count == 0L }
            assertEquals("abc", calls.answering)
            configure(enabled.copy(ringEnabled = false))
            assertNull(calls.answering)
            configure(enabled)
        } finally { release.countDown() }
        await { requests.any { it.url.path.endsWith("/end") && it.closed } }
        val end = requests.single { it.url.path == "/api/ring/abc/end" }
        assertEquals(0, JSONObject(end.sent.toString("UTF-8")).getInt("duration_s"))
        assertNull(calls.active); assertNull(calls.answering)
    }

    @Test fun postsAndWithdrawsSystemCallNotificationOnTimeoutAndLogout() {
        login(); ring()
        val alert = notifications.activeNotifications.single().notification
        assertEquals(Notification.CATEGORY_CALL, alert.category)
        assertNotNull(alert.fullScreenIntent)
        assertTrue(alert.flags and Notification.FLAG_INSISTENT != 0)
        shadowOf(Looper.getMainLooper()).idleFor(5100, TimeUnit.MILLISECONDS)
        assertNull(calls.ringing)
        assertTrue(notifications.activeNotifications.isEmpty())
        calls.receive(JSONObject().put("type", "ring").put("id", "next").put("expires_at", System.currentTimeMillis() + 5000))
        calls.logout()
        assertNull(calls.ringing)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertTrue(requests.none { it.requestMethod == "POST" })
    }

    @Test fun localAnswerSurvivesEarlyBroadcastAndReportsEndOnce() {
        login(); ring(); calls.respond("abc", true)
        calls.receive(JSONObject("""{"type":"ring-end","id":"abc","result":"answered"}"""))
        await { calls.active != null }
        val active = calls.active!!
        assertNull(calls.ringing)
        calls.hangup(active); calls.hangup(active)
        await { requests.any { it.url.path.endsWith("/end") && it.closed } }
        assertEquals(listOf("/api/ring", "/api/ring/abc/answer", "/api/ring/abc/end"), requests.map { it.url.path })
        assertTrue(requests.all { it.getRequestProperty("Authorization") == "Bearer fixture" })
        assertTrue(JSONObject(requests.last().sent.toString("UTF-8")).has("duration_s"))
        calls.logout()
    }

    @Test fun lostAnswerAndDeclineDoNotCreateCalls() {
        login(false); ring(); calls.respond("abc", true)
        await { calls.answering == null }
        assertNull(calls.active)
        calls.receive(JSONObject().put("type", "ring").put("id", "next").put("expires_at", System.currentTimeMillis() + 5000))
        calls.respond("abc", false)
        assertEquals("next", calls.ringing?.id)
        calls.respond("next", false)
        await { requests.any { it.url.path == "/api/ring/next/decline" && it.requestMethod == "POST" } }
        assertNull(calls.active)
        assertNull(calls.ringing)
        calls.logout()
    }
}
