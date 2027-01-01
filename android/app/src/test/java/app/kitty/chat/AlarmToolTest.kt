package app.kitty.chat

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.provider.AlarmClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import java.time.ZonedDateTime
import java.util.Calendar

private fun JSONObject.answerText() = getJSONArray("content").getJSONObject(0).getString("text")

class AlarmToolTest {
    private fun input() = JSONObject().put("hour", 7).put("minute", 5)

    @Test fun oneShotHasNoRepeatDays() {
        val alarm = parseAlarm(input())
        assertEquals("07:05", alarm.time)
        assertNull(alarm.message)
        assertTrue(alarm.calendarDays.isEmpty())
        assertEquals("00:00", parseAlarm(input().put("hour", 0).put("minute", 0)).time)
        assertEquals("23:59", parseAlarm(input().put("hour", 23).put("minute", 59)).time)
    }

    @Test fun repeatUsesAndroidWeekdays() {
        val alarm = parseAlarm(input().put("message", "起床").put("days", JSONArray("[1,5,6,7]")))
        assertEquals("起床", alarm.message)
        assertEquals(listOf(Calendar.MONDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY), alarm.calendarDays)
    }

    private val now = ZonedDateTime.parse("2026-12-30T07:06:00+08:00[Asia/Shanghai]")
    private val target = ZonedDateTime.parse("2026-12-31T07:05:00+08:00").toInstant().toEpochMilli()
    private val empty = NextAlarm(null, null)
    private val matching = NextAlarm(target, "clock")

    @Test fun nextTriggerUsesLocalDateAndRequestedWeekdays() {
        val alarm = parseAlarm(input())
        assertEquals(target, alarm.nextTrigger(now))
        assertEquals(target, alarm.nextTrigger(now.minusMinutes(1)))
        assertEquals(target - 86_400_000L, alarm.nextTrigger(now.minusMinutes(2)))
        assertEquals(target + 6 * 86_400_000L, alarm.copy(days = listOf(3)).nextTrigger(now))
        assertEquals(target + 3 * 86_400_000L, alarm.copy(days = listOf(1, 7)).nextTrigger(now))
        val dst = alarm.copy(hour = 2, minute = 30)
        assertNull(dst.nextTrigger(ZonedDateTime.parse("2026-03-29T00:00:00+01:00[Europe/Berlin]")))
        assertNull(dst.nextTrigger(ZonedDateTime.parse("2026-10-25T00:00:00+02:00[Europe/Berlin]")))
    }

    @Test fun waitsForMatchingChangeWithoutRelaunching() = runTest {
        var launches = 0
        var reads = 0
        val answer = requestAlarm("a", parseAlarm(input()), "clock", {
            assertEquals(if (reads == 0) 0 else 1, launches)
            if (++reads < 4) empty else matching
        }, now) { launches++ }
        assertEquals(1, launches)
        assertFalse(answer.getBoolean("is_error"))
        assertTrue(answer.answerText().contains("07:05"))
    }

    @Test fun silenceOldAlarmsAndUnattributableChangesAreUncertain() = runTest {
        for ((before, after) in listOf(
            empty to empty, null to matching, empty to null, matching to matching,
            matching.copy(trigger = target - 60_000L) to matching,
            empty to matching.copy(trigger = target + 86_400_000L),
            empty to matching.copy(creator = "other"), empty to matching.copy(creator = null),
        )) {
            var launches = 0
            val answer = requestAlarm("a", parseAlarm(input()), "clock", {
                if (launches == 0) before else after
            }, now) { launches++ }
            assertEquals(1, launches)
            assertFalse(answer.has("is_error"))
            assertFalse(phoneResult(answer).has("is_error"))
            assertTrue(answer.answerText().contains("已向系统时钟发送"))
        }
    }

    @Test fun nextTimeCannotConfirmLabelOrRepeatRule() = runTest {
        val alarm = parseAlarm(input())
        for (request in listOf(alarm.copy(message = "起床"), alarm.copy(days = listOf(4)))) {
            var launched = false
            val answer = requestAlarm("a", request, "clock", { if (launched) matching else empty }, now) {
                launched = true
            }
            assertFalse(answer.has("is_error"))
            assertFalse(phoneResult(answer).has("is_error"))
            assertTrue(answer.answerText().contains(if (request.message != null) "标签" else "重复规则"))
        }
    }

    @Test fun noReceiptIsNotAnErrorOnEitherTransport() = runTest {
        for (clock in listOf(null, "android", "clock")) {
            var launches = 0
            val answer = requestAlarm("alarm-id", parseAlarm(input()), clock, { empty }, now) { launches++ }
            val chat = Outbound(JSONArray(), 12L, results = JSONArray().put(answer))
                .body("session", false).getJSONArray("tool_results").getJSONObject(0)
            val phone = phoneResult(answer)
            assertFalse(chat.has("is_error"))
            assertFalse(phone.has("is_error"))
            assertEquals("alarm-id", phone.getString("id"))
            assertTrue(chat.answerText().contains("07:05"))
            assertFalse(phone.answerText().contains("已核实"))
            assertEquals(1, launches)
        }
    }

    @Test fun invalidInputsNeverTurnIntoADifferentAlarm() {
        for (value in listOf(-1, 24, 1.2, "8", JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { parseAlarm(input().put("hour", value)) }
        }
        for (bad in listOf(JSONObject(), input().put("minute", 60), input().put("minute", -1), input().put("days", 1),
            input().put("days", JSONArray("[0]")), input().put("days", JSONArray("[1,1]")), input().put("days", JSONArray("[8]")),
            input().put("date", "2030-01-01"), input().put("message", 2))) {
            assertThrows(IllegalArgumentException::class.java) { parseAlarm(bad) }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlarmLaunchTest {
    private val input = JSONObject().put("hour", 7).put("minute", 5)
    private val launches = mutableListOf<Intent>()
    private var failure: RuntimeException? = null
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun startActivity(intent: Intent) {
            launches.add(intent)
            failure?.let { throw it }
        }
    }

    @Test fun permissionIsOnlyNeededInBackgroundAndNoOtherActivityIsLaunched() = runTest {
        ShadowSettings.setCanDrawOverlays(false)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.addObserver(AlarmVisibility)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        try {
            val answer = setPhoneAlarm(context, "a", input.put("days", JSONArray("[1,7]")).put("message", "起床"))
            assertFalse(answer.has("is_error"))
            assertFalse(phoneResult(answer).has("is_error"))
            assertTrue(answer.answerText().contains("已向系统时钟发送"))
            val intent = launches.single()
            assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action)
            assertTrue(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
            assertEquals(7, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(5, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertEquals("起床", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
            assertEquals(listOf(Calendar.MONDAY, Calendar.SUNDAY), intent.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))
        } finally {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }
        launches.clear()
        val denied = setPhoneAlarm(context, "b", input)
        assertTrue(denied.getBoolean("is_error"))
        assertTrue(denied.answerText().contains("后台"))
        assertTrue(launches.isEmpty())
        ShadowSettings.setCanDrawOverlays(true)
        assertFalse(setPhoneAlarm(context, "c", input).has("is_error"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, launches.single().action)
    }

    @Test fun absentClockAndRejectedLaunchAreErrors() = runTest {
        ShadowSettings.setCanDrawOverlays(true)
        for ((error, reason) in listOf(ActivityNotFoundException() to "没有", SecurityException() to "拒绝",
            IllegalStateException() to "无法确认")) {
            failure = error
            val answer = setPhoneAlarm(context, "a", input)
            assertTrue(answer.getBoolean("is_error"))
            assertTrue(answer.answerText().contains(reason))
        }
        assertEquals(3, launches.size)
    }
}
