package app.kitty.band

import app.kitty.band.data.BandStore
import app.kitty.band.data.DailyRow
import app.kitty.band.data.ManualRow
import app.kitty.band.data.MinuteRate
import app.kitty.band.data.MinuteRow
import app.kitty.band.data.MinuteStage
import app.kitty.band.data.SleepRow
import app.kitty.band.data.StoredFile
import app.kitty.band.data.WorkoutRow
import app.kitty.band.tool.BAND_TOOL_LIMIT
import app.kitty.band.tool.BAND_TOOL_NAME
import app.kitty.band.tool.BAND_TOPICS
import app.kitty.band.tool.BandFacts
import app.kitty.band.tool.BandQuery
import app.kitty.band.tool.answerBandQuery
import app.kitty.band.tool.bandDefinition
import app.kitty.band.tool.bandScope
import app.kitty.band.tool.connectFailureNote
import app.kitty.band.tool.parseBandQuery
import app.kitty.ui.Brand
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** 助手的 band_health 工具：定义、参数和把本地数据整理成文字。数据全是这里现编的。 */
class BandQueryTest {
    private lateinit var oldZone: TimeZone

    @Before fun useOneZone() {
        oldZone = TimeZone.getDefault()
        TimeZone.setDefault(ZONE)
    }

    @After fun restoreZone() { TimeZone.setDefault(oldZone) }

    // ------------------------------------------------------------------ 定义与参数

    @Test fun definitionListsTheTenTopicsAndTheSevenDayLimit() {
        val definition = bandDefinition()
        val schema = definition.getJSONObject("input_schema")
        val props = schema.getJSONObject("properties")
        assertEquals("band_health", definition.getString("name"))
        assertEquals(BAND_TOPICS.map { it.first }, strings(props.getJSONObject("what").getJSONArray("enum")))
        assertEquals(7, props.getJSONObject("days").getInt("maximum"))
        assertEquals(1, props.getJSONObject("days").getInt("default"))
        assertEquals(listOf("what"), strings(schema.getJSONArray("required")))
        assertFalse(schema.getBoolean("additionalProperties"))
        assertTrue(definition.getString("description").contains("自动连接"))
        assertFalse(definition.toString().contains("不可信"))
    }

    @Test fun withoutADateItMeansTodayOnly() {
        val query = parseBandQuery(JSONObject("""{"what":"sleep"}"""), NOW, ZONE)
        assertEquals(BandQuery("sleep", TODAY, TODAY + DAY, 1), query)
    }

    @Test fun withoutADateItMeansTheMostRecentDays() {
        assertEquals(TODAY - 2 * DAY, parseBandQuery(JSONObject("""{"what":"steps","days":3}"""), NOW, ZONE).from)
        val week = parseBandQuery(JSONObject("""{"what":"steps","days":7}"""), NOW, ZONE)
        assertEquals(TODAY - 6 * DAY, week.from)
        assertEquals(TODAY + DAY, week.to)
        assertEquals(7, week.days)
    }

    @Test fun theWholeDayCountsEvenJustAfterMidnight() {
        // 刚过零点的时候，“今天”已经换成新的一天
        val query = parseBandQuery(JSONObject("""{"what":"sleep","days":2}"""), at(2026, 12, 27, 0, 5), ZONE)
        assertEquals(at(2026, 12, 26, 0, 0), query.from)
        assertEquals(at(2026, 12, 28, 0, 0), query.to)
    }

    @Test fun aDateStartsTheRangeThereAndCrossesMonthEnds() {
        val query = parseBandQuery(JSONObject("""{"what":"steps","date":"2026-11-28","days":7}"""), NOW, ZONE)
        assertEquals(at(2026, 11, 28, 0, 0), query.from)
        assertEquals(at(2026, 12, 5, 0, 0), query.to)
    }

    @Test fun todayIsAllowedAsTheDate() {
        assertEquals(TODAY, parseBandQuery(JSONObject("""{"what":"sleep","date":"2026-12-26"}"""), NOW, ZONE).from)
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownTopicIsRejected() { parseBandQuery(JSONObject("""{"what":"gps"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownArgumentIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","metric":"hr"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun aMissingTopicIsRejected() { parseBandQuery(JSONObject("""{"days":2}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun eightDaysIsTooMany() { parseBandQuery(JSONObject("""{"what":"sleep","days":8}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun zeroDaysIsNothing() { parseBandQuery(JSONObject("""{"what":"sleep","days":0}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun fractionalDaysIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","days":1.5}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun daysAsTextIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","days":"2"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun aDateThatDoesNotExistIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"2026-02-30"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun monthThirteenIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"2026-13-01"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun aLooseDateFormatIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"2026-2-3"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun aFutureDateIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"2027-01-01"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun tomorrowIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"2026-12-27"}"""), NOW, ZONE) }

    @Test(expected = IllegalArgumentException::class)
    fun anAbsurdYearIsRejected() { parseBandQuery(JSONObject("""{"what":"sleep","date":"1999-12-31"}"""), NOW, ZONE) }

    // ------------------------------------------------------------------ 回答

    @Test fun theCardKeywordSaysWhatAndWhichDays() {
        assertEquals(BAND_TOOL_NAME, bandDefinition().getString("name"))
        assertEquals("睡眠 · 最近 3 天", bandScope(JSONObject("""{"what":"sleep","days":3}""")))
        assertEquals("心率 · 今天", bandScope(JSONObject("""{"what":"heart_rate"}""")))
        assertEquals("运动记录 · 2026-12-20 起 7 天", bandScope(JSONObject("""{"what":"workouts","date":"2026-12-20","days":7}""")))
        assertEquals("实时心率", bandScope(JSONObject("""{"what":"live_heart_rate","days":7}""")))
        assertEquals("电量", bandScope(JSONObject("""{"what":"battery"}""")))
        // 卡片只负责显示，不替它校验：写错的原样显示
        assertEquals("gps · 今天", bandScope(JSONObject("""{"what":"gps"}""")))
    }

    @Test fun nothingSyncedYet() {
        val text = answer(FakeStore(), "sleep")
        assertTrue(text.startsWith("手环数据（只读，来自这台手机上已同步的记录）\n上次同步：还没同步过；手环现在没连着\n范围：12月26日至12月26日，共 1 天\n"))
        assertTrue(text.contains("手环还没同步过数据，这次也没能同步下来。"))
        // 工具会自动连接和同步，不提示用户手动操作
        assertFalse(text.contains("点同步"))
    }

    @Test fun nothingInTheRangeButSomethingBefore() {
        val store = FakeStore().apply { dailyRows = listOf(day(TODAY - DAY, 8000)) }
        val text = answer(store, "steps", facts(syncedAt = NOW - 3_600_000L))
        assertTrue(text.contains("上次同步：今天 13:32；手环现在没连着"))
        assertTrue(text.contains("12月26日至12月26日，共 1 天里没有查到步数的记录。\n"))
        assertFalse(text.contains("点同步"))
    }

    @Test fun whatTheToolDidByItselfIsStatedAfterTheHeader() {
        val range = "范围：12月26日至12月26日，共 1 天\n"
        val off = answer(FakeStore(), "steps", facts(note = "手环现在不在身边或者连不上，这次没连上，稍后再试一次。"))
        assertTrue(off.contains("手环现在没连着\n${range}手环现在不在身边或者连不上，这次没连上，稍后再试一次。\n"))
        val on = answer(FakeStore(), "steps", facts(connected = true, note = "刚才自动同步了一次，新解开 4 个文件。"))
        assertTrue(on.contains("手环现在连着\n${range}刚才自动同步了一次，新解开 4 个文件。\n"))
        // 没什么要说的就不多这一行
        assertFalse(answer(FakeStore(), "steps").contains("\n\n"))
    }

    @Test fun whyItCouldNotConnectIsToldWithoutSendingTheModelToTheOwner() {
        fun note(
            paired: Boolean = true, authFailed: Boolean = false, waitingBluetooth: Boolean = false,
            error: String? = null, wanted: Boolean = false,
        ) = connectFailureNote(
            BandState(paired = paired, authFailed = authFailed, waitingBluetooth = waitingBluetooth, error = error, wanted = wanted),
        )
        assertEquals("这台手机还没配对手环。", note(paired = false))
        val brand = Brand.current
        assertEquals("手环鉴权失败，要${brand.userName}在${brand.phoneAppName}的「手环」页改一次密钥才能连。", note(authFailed = true))
        assertEquals("手机的蓝牙关着，连不上手环。", note(waitingBluetooth = true))
        assertEquals("手环现在不在身边或者连不上，这次没连上，稍后再试一次。", note())
        // 运行时已经不连了的（没权限、手机不支持蓝牙、密钥读不出）：原因原样告诉助手
        assertEquals("手环没连上：请先允许“附近设备”权限", note(error = "请先允许“附近设备”权限"))
        // 还想连着时上次失败的原因不是定论，不说
        assertEquals("手环现在不在身边或者连不上，这次没连上，稍后再试一次。", note(error = "读断了", wanted = true))
    }

    @Test fun sleepShowsStagesAndHeartRateButNotUnverifiedBreathing() {
        val sleep = at(2026, 12, 25, 23, 30)
        val store = FakeStore()
        store.sleepRows = listOf(SleepRow(sleep, at(2026, 12, 26, 7, 30), 470, 98, 261, 62, 49, at(2026, 12, 25, 23, 15)))
        store.stageRows[sleep] = listOf(
            MinuteStage(at(2026, 12, 25, 23, 30), 3), MinuteStage(at(2026, 12, 25, 23, 31), 3),
            MinuteStage(at(2026, 12, 25, 23, 44), 2), MinuteStage(at(2026, 12, 26, 0, 30), 5), MinuteStage(at(2026, 12, 26, 0, 36), 2),
        )
        store.hrRows[sleep] = listOf(
            MinuteRate(at(2026, 12, 25, 23, 35), 55), MinuteRate(at(2026, 12, 25, 23, 45), 58),
            MinuteRate(at(2026, 12, 26, 0, 10), 50), MinuteRate(at(2026, 12, 26, 0, 20), 52), MinuteRate(at(2026, 12, 26, 0, 30), 54),
        )
        store.rrRows[sleep] = listOf(MinuteRate(at(2026, 12, 25, 23, 40), 15), MinuteRate(at(2026, 12, 26, 0, 40), 16))
        val text = answer(store, "sleep")

        assertTrue(text.contains("【睡眠】\n12月25日 23:30 入睡，12月26日 07:30 醒来，共 470 分钟：深睡 98、浅睡 261、快速眼动 62、清醒 49\n  躺下 23:15\n"))
        assertTrue(text.contains("12月25日入睡的那次：23:30 浅睡 14 分钟 → 23:44 深睡 46 分钟 → 00:30 清醒 6 分钟 → 00:36 深睡 414 分钟\n"))
        assertTrue(text.contains("【睡眠里的心率】每小时的最低 / 平均 / 最高，次/分\n12月25日 23 点：55 / 57 / 58\n12月26日 0 点：50 / 52 / 54\n"))
        assertFalse(text.contains("呼吸率"))
        assertFalse(text.contains("15 / 15 / 15"))
        assertFalse(bandDefinition().toString().contains("呼吸率"))
        // 睡眠是按“和这段时间有交叠”取的，范围原样交给存储
        assertEquals(listOf("sleeps $TODAY ${TODAY + DAY}"), store.asked)
    }

    @Test fun aShortSleepFlaggedUnfinishedReadsLikeANormalSleepInBothViews() {
        val sleep = at(2026, 12, 26, 2, 28)
        val store = FakeStore().apply {
            sleepRows = listOf(SleepRow(sleep, at(2026, 12, 26, 5, 28), 23, 0, 0, 0, 0, null, unfinished = true))
        }
        val local = app.kitty.band.tool.localHealth(store, BandQuery("sleep", TODAY, TODAY + DAY, 1), ZONE)
        for (text in listOf(answer(store, "sleep"), local)) {
            assertTrue(text.contains("12月26日 05:28 醒来，共 23 分钟"))
            assertFalse(text.contains("未结束"))
            assertFalse(text.contains("暂无"))
            assertFalse(text.contains("深睡 0"))
        }
    }

    @Test fun aSleepWithoutAWakeTimeShowsOnlyWhenItStarted() {
        val store = FakeStore().apply { sleepRows = listOf(SleepRow(TODAY, 0, 0, 0, 0, 0, 0, null, unfinished = true)) }
        val text = answer(store, "sleep")
        assertTrue(text.contains("入睡"))
        assertFalse(text.contains("醒来"))
        assertFalse(text.contains("未结束"))
        assertFalse(text.contains("0 分钟"))
    }

    @Test fun aSleepWithNoStagesOrRatesSkipsThoseSections() {
        val sleep = at(2026, 12, 25, 23, 30)
        val store = FakeStore().apply { sleepRows = listOf(SleepRow(sleep, at(2026, 12, 26, 7, 30), 470, 98, 261, 62, 49, null)) }
        val text = answer(store, "sleep")
        assertTrue(text.contains("【睡眠】\n12月25日 23:30 入睡"))
        assertFalse(text.contains("躺下"))
        assertFalse(text.contains("睡眠分期"))
        assertFalse(text.contains("睡眠里的心率"))
        assertFalse(text.contains("没有查到"))
    }

    @Test fun heartRateFromTheDailySummaryAndManualMeasurements() {
        val store = full()
        val text = answer(store, "heart_rate")
        assertTrue(text.contains("【每天的心率】\n12月26日  静息 60，平均 80，最低 55，最高 180\n"))
        assertTrue(text.contains("【手动测量的心率】次/分\n12月26日（共 3 条）  08:10 72，08:20 75，12:00 80\n"))
        // 手环自动记的每分钟数据也查了，这里一条都没有，就不出那一段
        assertFalse(text.contains("每小时"))
        assertEquals(listOf("daily $TODAY ${TODAY + DAY}", "minutes $TODAY ${TODAY + DAY}", "manual $TODAY ${TODAY + DAY}"), store.asked)
    }

    @Test fun theMinutesTheBandRecordedByItselfAreSummedUpByHour() {
        val store = full()
        store.minuteRows = listOf(
            minute(at(2026, 12, 26, 14, 5), heartRate = 70, spo2 = 98, stress = 30, steps = 80),
            minute(at(2026, 12, 26, 14, 40), heartRate = 74, spo2 = 97, stress = 45, steps = 120),
            minute(at(2026, 12, 26, 15, 1), heartRate = 0, spo2 = 0, stress = 0, steps = 0),
            minute(at(2026, 12, 26, 15, 30), heartRate = 66, spo2 = 99, stress = 20, steps = 200),
            minute(at(2026, 12, 25, 23, 50), heartRate = 58, spo2 = null, stress = null, steps = 0),
        )
        val heart = answer(store, "heart_rate")
        // 只算查的那一天里的；值是 0 的那几分钟不算
        assertTrue(heart.contains("【每小时的心率】每小时的最低 / 平均 / 最高，次/分\n12月26日 14 点：70 / 72 / 74\n12月26日 15 点：66 / 66 / 66\n"))
        assertFalse(heart.contains("12月25日"))
        // 三段都在：每天的整体、每小时的、手动测的
        assertTrue(heart.indexOf("【每天的心率】") < heart.indexOf("【每小时的心率】"))
        assertTrue(heart.indexOf("【每小时的心率】") < heart.indexOf("【手动测量的心率】"))

        assertTrue(answer(store, "spo2").contains("【每小时的血氧】每小时的最低 / 平均 / 最高，%\n12月26日 14 点：97 / 98 / 98\n12月26日 15 点：99 / 99 / 99\n"))
        assertTrue(answer(store, "stress").contains("【每小时的压力】每小时的最低 / 平均 / 最高\n12月26日 14 点：30 / 38 / 45\n12月26日 15 点：20 / 20 / 20\n"))
    }

    @Test fun stepsComeWithAnHourlyBreakdown() {
        val store = full()
        store.minuteRows = listOf(
            minute(at(2026, 12, 26, 14, 5), steps = 80),
            minute(at(2026, 12, 26, 14, 40), steps = 120),
            minute(at(2026, 12, 26, 15, 1), steps = 0),
            minute(at(2026, 12, 26, 16, 30), steps = 200),
        )
        val text = answer(store, "steps")
        assertTrue(text.contains("【每小时的步数】\n12月26日 14 点：200 步\n12月26日 16 点：200 步\n"))
        // 每天那段在前
        assertTrue(text.indexOf("【每天的步数与热量】") < text.indexOf("【每小时的步数】"))
    }

    @Test fun minuteRecordsAloneAreEnoughForAnAnswer() {
        val store = FakeStore().apply { minuteRows = listOf(minute(TODAY + 60_000L, heartRate = 71, spo2 = null, stress = null, steps = 0)) }
        val heart = answer(store, "heart_rate", facts(syncedAt = NOW))
        assertTrue(heart.contains("【每小时的心率】每小时的最低 / 平均 / 最高，次/分\n12月26日 0 点：71 / 71 / 71\n"))
        assertFalse(heart.contains("没有查到"))
        // 没有手动测量就不出那段
        assertFalse(heart.contains("手动测量"))
        // 血氧那一项没数，血氧的回答里就没有它
        assertTrue(answer(store, "spo2", facts(syncedAt = NOW)).contains("没有查到血氧的记录"))
    }

    @Test fun aDayWithTooManyMeasurementsOnlyListsTheFirstOnes() {
        val store = FakeStore().apply {
            manualRows = List(60) { i -> ManualRow(at(2026, 12, 26, 8, 0) + i * 60_000L, ManualRow.TYPE_HR, 60 + i % 20) }
        }
        val text = answer(store, "heart_rate")
        assertTrue(text.contains("12月26日（共 60 条）  08:00 60，08:01 61"))
        assertTrue(text.contains("08:47 67 …\n"))
        assertFalse(text.contains("08:48"))
    }

    @Test fun missingNumbersShowAsADash() {
        // 时区、步数、热量、心率、站立、血氧、压力、恢复、负荷、活力值，一样都没有
        val blank = DailyRow(
            TODAY,
            null, null, null, null,  // 时区、步数、活动热量、总热量
            null, null, null, null,  // 静息、平均、最低、最高心率
            null, null, null, null,  // 站立、血氧平均、最低、最高
            null, null, null, null,  // 压力平均、最高、最低、恢复时间
            null, null, null, null,  // 负荷当天、本周、等级、活力值轻度
            null, null, null,        // 活力值中度、高强度、当天
        )
        val text = answer(FakeStore().apply { dailyRows = listOf(blank) }, "heart_rate")
        assertTrue(text.contains("12月26日  静息 —，平均 —，最低 —，最高 —"))
    }

    @Test fun oxygenAndStressAlsoComeWithManualMeasurements() {
        val store = full()
        val oxygen = answer(store, "spo2")
        assertTrue(oxygen.contains("【每天的血氧】\n12月26日  平均 95%，最低 92%，最高 99%\n"))
        assertTrue(oxygen.contains("【手动测量的血氧】%\n12月26日（共 2 条）  08:12 97，08:13 96\n"))
        val stress = answer(store, "stress")
        assertTrue(stress.contains("【每天的压力】\n12月26日  平均 40，最低 10，最高 90\n"))
        assertTrue(stress.contains("【手动测量的压力】\n12月26日（共 1 条）  08:15 30\n"))
    }

    @Test fun manualMeasurementsWithoutADailySummaryStillCount() {
        val store = FakeStore().apply { manualRows = listOf(ManualRow(TODAY + 60_000L, ManualRow.TYPE_SPO2, 98)) }
        val text = answer(store, "spo2")
        assertTrue(text.contains("【手动测量的血氧】%\n12月26日（共 1 条）  00:01 98\n"))
        assertFalse(text.contains("【每天的血氧】"))
        assertFalse(text.contains("没有查到"))
    }

    @Test fun stepsCarryCaloriesAndTheStandingHours() {
        val text = answer(full(), "steps")
        assertTrue(text.contains("【每天的步数与热量】\n12月26日  步数 5300，活动热量 250 千卡，总热量 2200 千卡，站立 2 个钟头（12、14 点）\n"))
        val none = answer(FakeStore().apply { dailyRows = listOf(day(TODAY, 1).copy(standing = 0)) }, "steps")
        assertTrue(none.contains("没有站立时段"))
    }

    @Test fun vitalityAndTrainingLoad() {
        val store = full()
        assertTrue(answer(store, "vitality").contains("【每天的活力值】\n12月26日  轻度运动 +5，中度运动 +25，高强度运动 +40，当天活力值 280\n"))
        assertTrue(answer(store, "load").contains("【训练负荷】\n12月26日  当天 130，本周 700，等级 2，恢复时间 8 小时\n"))
    }

    @Test fun workoutsAreSpelledOutAndZeroesAreLeftOut() {
        val data = """
            {"activeSeconds":{"value":2700,"unit":"seconds"},"distanceMeters":{"value":5230,"unit":"meters"},
             "ascentMeters":{"value":0,"unit":"meters"},"active_calories":{"value":350,"unit":"calories_unit"},
             "averageHR":{"value":140,"unit":"bpm"},"maxHR":{"value":165,"unit":"bpm"},"minHR":{"value":100,"unit":"bpm"},
             "steps":{"value":5200,"unit":"steps_unit"},"averageKMPaceSeconds":{"value":310,"unit":"seconds_km"},
             "startTime":{"value":1795149600,"unit":"unix_epoch_seconds"},"maxAltitude":{"value":82,"unit":"meters"},
             "xiaomiWorkoutType":{"value":1,"unit":"xiaomiWorkoutType"},"hrZoneAerobic":{"value":1200,"unit":"seconds"},
             "swimStyle":{"value":0,"unit":"xiaomiWorkoutType"}}
        """.trimIndent()
        val store = FakeStore().apply {
            workoutRows = listOf(WorkoutRow(at(2026, 12, 25, 18, 0), at(2026, 12, 25, 18, 45), 0x040000b1, data))
        }
        val text = answer(store, JSONObject("""{"what":"workouts","date":"2026-12-25"}"""))
        assertTrue(text, text.contains("【运动记录】\n12月25日 18:00–18:45 户外跑步\n"))
        assertTrue(text.contains(
            "  时长 45 分，距离 5.23 公里，活动热量 350 千卡，平均心率 140 次/分，最高心率 165 次/分，最低心率 100 次/分，步数 5200，平均配速 5'10\"\n",
        ))
        assertTrue(text.contains("  有氧心率区 20 分，最高海拔 82 米，小米运动类型码 1\n"))
        // 值是 0 的不写；开始时刻已经在行首
        assertFalse(text.contains("爬升"))
        assertFalse(text.contains("泳姿"))
        assertFalse(text.contains("开始"))
    }

    @Test fun aWorkoutWeCannotNameOrReadIsStillListed() {
        val store = FakeStore().apply {
            // 今天 01:00–01:15 和 02:00–02:15
            workoutRows = listOf(
                WorkoutRow(TODAY + 3_600_000L, TODAY + 4_500_000L, 0x7fffffff, "{}"),
                WorkoutRow(TODAY + 7_200_000L, TODAY + 8_100_000L, 0x00000010, "not json"),
            )
        }
        val text = answer(store, "workouts")
        assertTrue(text, text.contains("12月26日 01:00–01:15 其他运动\n  没有解出这项运动的明细\n"))
        assertTrue(text, text.contains("12月26日 02:00–02:15 跑步\n  没有解出这项运动的明细\n"))
    }

    @Test fun aLongWorkoutWithFractions() {
        val store = FakeStore().apply {
            workoutRows = listOf(
                WorkoutRow(TODAY, TODAY + 5_433_000L, 0x04000001, """{"activeSeconds":{"value":5433,"unit":"seconds"},"caloriesBurnt":{"value":612.5,"unit":"calories_unit"}}"""),
            )
        }
        assertTrue(answer(store, "workouts").contains("  时长 1 小时 30 分，总热量 612.5 千卡\n"))
    }

    @Test fun liveHeartRateNeedsAConnection() {
        val off = answer(FakeStore(), "live_heart_rate")
        assertTrue(off.contains("手环现在没连着，测不了实时心率。稍后再试一次就行，不用让${Brand.current.userName}操作。"))
        assertFalse(off.contains("范围："))
        assertFalse(off.contains("点连接"))

        val measured = answer(FakeStore(), "live_heart_rate", facts(connected = true, liveHeartRate = 72))
        assertTrue(measured.contains("手环现在连着\n刚刚让手环测了一次，实时心率是 72 次/分。\n"))

        val nothing = answer(FakeStore(), "live_heart_rate", facts(connected = true))
        assertTrue(nothing.contains("手环连着，但这次没有测到心率。请确认手环戴在手腕上，稍后再试一次。"))
    }

    @Test fun batteryIsFromTheLastTimeTheBandWasConnected() {
        val never = answer(FakeStore(), "battery")
        assertTrue(never.contains("还没读到过手环的电量。"))

        val read = at(2026, 12, 26, 9, 0)
        val text = answer(FakeStore(), "battery", facts(battery = 80, readAt = read, firmware = "1.2.3.4", model = "M2345B1", connected = true))
        assertTrue(text.contains("手环现在连着\n手环电量 80%（12月26日 09:00 连接时读到）\n固件版本 1.2.3.4，型号 M2345B1\n"))
        assertFalse(text.contains("范围："))
    }

    @Test fun theAnswerStopsWholeLinesBeforeTheLimit() {
        val store = FakeStore().apply {
            manualRows = List(7 * 60) { i ->
                ManualRow(TODAY - (6 - i / 60) * DAY + 8 * 3_600_000L + (i % 60) * 60_000L, ManualRow.TYPE_HR, 60 + i % 30)
            }
        }
        val query = parseBandQuery(JSONObject("""{"what":"heart_rate","days":7}"""), NOW, ZONE)
        val text = answerBandQuery(store, query, facts(), NOW, ZONE, limit = 2000)
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 2000)
        assertTrue(text.contains("范围：12月20日至12月26日，共 7 天"))
        assertTrue(text.contains("12月20日（共 60 条）"))
        assertTrue(text.contains("12月21日（共 60 条）"))
        // 放不下的那一行整个不写，最后注明被截断
        assertFalse(text.contains("12月23日"))
        assertTrue(text.endsWith("（内容太长，后面的没有给出；可以把 days 改小，或者只查一项）\n"))

        val roomy = answerBandQuery(store, query, facts(), NOW, ZONE)
        assertTrue(roomy.toByteArray(Charsets.UTF_8).size <= BAND_TOOL_LIMIT)
        assertFalse(roomy.contains("内容太长"))
    }

    // ------------------------------------------------------------------ 样例

    private fun facts(
        syncedAt: Long? = null, battery: Int? = null, readAt: Long? = null, firmware: String? = null,
        model: String? = null, connected: Boolean = false, liveHeartRate: Int? = null, note: String = "",
    ) = BandFacts(syncedAt, battery, readAt, firmware, model, connected, liveHeartRate, note)

    private fun answer(store: BandStore, input: JSONObject, about: BandFacts = facts()): String =
        answerBandQuery(store, parseBandQuery(input, NOW, ZONE), about, NOW, ZONE)

    private fun answer(store: BandStore, what: String, about: BandFacts = facts()): String =
        answer(store, JSONObject().put("what", what), about)

    private fun strings(array: org.json.JSONArray): List<String> = List(array.length()) { array.getString(it) }

    private fun full() = FakeStore().apply {
        dailyRows = listOf(day(TODAY, 5300))
        manualRows = listOf(
            ManualRow(at(2026, 12, 26, 8, 10), ManualRow.TYPE_HR, 72), ManualRow(at(2026, 12, 26, 8, 20), ManualRow.TYPE_HR, 75),
            ManualRow(at(2026, 12, 26, 12, 0), ManualRow.TYPE_HR, 80),
            ManualRow(at(2026, 12, 26, 8, 12), ManualRow.TYPE_SPO2, 97), ManualRow(at(2026, 12, 26, 8, 13), ManualRow.TYPE_SPO2, 96),
            ManualRow(at(2026, 12, 26, 8, 15), ManualRow.TYPE_STRESS, 30),
        )
    }

    private fun day(ts: Long, steps: Int) = DailyRow(
        ts, 8, steps, 250, 2200, 60, 80, 55, 180, (1 shl 12) or (1 shl 14), 95, 92, 99, 40, 90, 10, 8, 130, 700, 2, 5, 25, 40, 280,
    )

    /** 手环自动记下的一分钟。没给的项就是没测到。 */
    private fun minute(ts: Long, steps: Int? = null, heartRate: Int? = null, spo2: Int? = null, stress: Int? = null) =
        MinuteRow(ts, steps, null, null, heartRate, null, spo2, stress)

    /** 内存里的存储：记下每次查询的范围，数据由测试现编。 */
    private class FakeStore : BandStore {
        val values = HashMap<String, String>()
        var dailyRows = listOf<DailyRow>()
        var sleepRows = listOf<SleepRow>()
        val stageRows = HashMap<Long, List<MinuteStage>>()
        val hrRows = HashMap<Long, List<MinuteRate>>()
        val rrRows = HashMap<Long, List<MinuteRate>>()
        var manualRows = listOf<ManualRow>()
        var workoutRows = listOf<WorkoutRow>()
        var minuteRows = listOf<MinuteRow>()
        val asked = ArrayList<String>()

        override fun meta(key: String): String? = values[key]
        override fun setMeta(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun apply(file: StoredFile) = Unit
        override fun daily(from: Long, to: Long): List<DailyRow> {
            asked.add("daily $from $to")
            return dailyRows.filter { it.ts >= from && it.ts < to }
        }

        override fun sleeps(from: Long, to: Long): List<SleepRow> {
            asked.add("sleeps $from $to")
            return sleepRows.filter { it.ts < to && (it.wakeup >= from || it.unfinished && it.wakeup == 0L && it.ts >= from) }
        }

        override fun stages(sleepTs: Long): List<MinuteStage> = stageRows[sleepTs].orEmpty()
        override fun heartRate(sleepTs: Long): List<MinuteRate> = hrRows[sleepTs].orEmpty()
        override fun breathing(sleepTs: Long): List<MinuteRate> = rrRows[sleepTs].orEmpty()
        override fun manual(from: Long, to: Long): List<ManualRow> {
            asked.add("manual $from $to")
            return manualRows.filter { it.ts >= from && it.ts < to }
        }

        override fun workouts(from: Long, to: Long): List<WorkoutRow> = workoutRows.filter { it.ts >= from && it.ts < to }

        override fun minutes(from: Long, to: Long): List<MinuteRow> {
            asked.add("minutes $from $to")
            return minuteRows.filter { it.ts >= from && it.ts < to }.sortedBy { it.ts }
        }
        override fun wipe() = Unit
    }

    companion object {
        val ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
        private const val DAY = 86_400_000L
        private val NOW = at(2026, 12, 26, 14, 32)
        private val TODAY = at(2026, 12, 26, 0, 0)

        private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long = Calendar.getInstance(ZONE).apply {
            clear(); set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis
    }
}

