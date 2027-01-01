package app.kitty.band.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiDailySummarySample
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample

private fun values(vararg pairs: Pair<String, Any?>) = ContentValues().apply {
    for ((key, value) in pairs) {
        when (value) {
            null -> putNull(key)
            is Long -> put(key, value)
            is Int -> put(key, value)
            is String -> put(key, value)
            else -> throw IllegalArgumentException("unexpected $value")
        }
    }
}

private fun Cursor.int(column: String): Int? {
    val i = getColumnIndexOrThrow(column)
    return if (isNull(i)) null else getInt(i)
}

private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))

private fun Cursor.text(column: String): String = getString(getColumnIndexOrThrow(column))

private fun <T> Cursor.rows(block: Cursor.() -> T): List<T> =
    generateSequence { if (moveToNext()) this else null }.map { it.block() }.toList()

/** 沿用旧库的文件主键：7 字节编号的小写十六进制文本。 */
internal fun ByteArray.hexKey() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * 手机本地的一个 SQLite 库，只存手环的数据，不上传。表结构见 [SCHEMA]。
 * 所有方法都是同步的读写，调用方负责放在后台线程上。
 */
class SqliteBandStore(context: Context) : BandStore {
    private val helper = Helper(context.applicationContext)

    companion object {
        const val NAME = "kitty.band.db"

        // 版本号一直是 1：旧包见不得更大的版本号（它的 onDowngrade 直接抛异常，回退后一进手环页就崩）。
        // 表结构的变化在 Helper.onOpen 里补，不走版本号。
        const val VERSION = 1

        private val TABLES = listOf("daily", "sleep", "sleep_stage", "sleep_hr", "sleep_rr", "manual", "workout", "minute", "synced",
            "heart_incoming", "heart_checkin")

        // 每分钟的自动记录。2026-12-27 下午加的表，之前的包里没有：旧库在 Helper.onOpen 里补上。
        // 旧包不认识这张表，库里多一张不碍事（它的 wipe 只清它自己认识的那几张）
        private const val MINUTE_COLUMNS =
            "(ts INTEGER PRIMARY KEY, steps INTEGER, distance_cm INTEGER, active_calories INTEGER, " +
                "heart_rate INTEGER, energy INTEGER, spo2 INTEGER, stress INTEGER)"

        val SCHEMA = listOf(
            """CREATE TABLE daily (
                ts INTEGER PRIMARY KEY,
                tz INTEGER, steps INTEGER, active_calories INTEGER, calories INTEGER,
                hr_resting INTEGER, hr_avg INTEGER, hr_min INTEGER, hr_max INTEGER,
                standing INTEGER, spo2_avg INTEGER, spo2_min INTEGER, spo2_max INTEGER,
                stress_avg INTEGER, stress_max INTEGER, stress_min INTEGER, recovery_hours INTEGER,
                training_load_day INTEGER, training_load_week INTEGER, training_load_level INTEGER,
                vitality_light INTEGER, vitality_moderate INTEGER, vitality_high INTEGER, vitality_current INTEGER)""",
            """CREATE TABLE sleep (
                ts INTEGER PRIMARY KEY,
                wakeup INTEGER NOT NULL,
                is_awake INTEGER NOT NULL,
                total INTEGER NOT NULL,
                deep INTEGER NOT NULL,
                light INTEGER NOT NULL,
                rem INTEGER NOT NULL,
                awake INTEGER NOT NULL,
                into_bed INTEGER)""",
            "CREATE TABLE sleep_stage (ts INTEGER PRIMARY KEY, sleep_ts INTEGER NOT NULL, stage INTEGER NOT NULL)",
            "CREATE TABLE sleep_hr (sleep_ts INTEGER NOT NULL, minute INTEGER NOT NULL, bpm INTEGER NOT NULL, samples INTEGER NOT NULL, PRIMARY KEY (sleep_ts, minute))",
            "CREATE TABLE sleep_rr (ts INTEGER PRIMARY KEY, sleep_ts INTEGER NOT NULL, rate INTEGER NOT NULL)",
            "CREATE TABLE manual (ts INTEGER PRIMARY KEY, type INTEGER NOT NULL, value INTEGER NOT NULL)",
            "CREATE TABLE workout (ts INTEGER PRIMARY KEY, end_ts INTEGER NOT NULL, kind INTEGER NOT NULL, data TEXT NOT NULL)",
            "CREATE TABLE minute $MINUTE_COLUMNS",
            // 只作诊断，不参与取件。保留旧包使用的 timeouts 列。
            "CREATE TABLE synced (file_id TEXT PRIMARY KEY, synced_at INTEGER NOT NULL, parsed INTEGER NOT NULL, timeouts INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)",
            "CREATE INDEX sleep_stage_sleep ON sleep_stage (sleep_ts)",
        )
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {
        override fun onCreate(db: SQLiteDatabase) = SCHEMA.forEach(db::execSQL)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        // 2026-12-27 上午出过一版把版本号升到 2 的包，装过它的手机上文件版本是 2；
        // 那一版的表结构和现在一样，什么都不用做，框架随后会把版本号记回 1
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        // 每次打开都看一眼：从旧包升上来的库里 synced 还没有 timeouts 列，补上（回退到 bandservice 系列的旧包时它要读这一列）。
        // 回退到旧包后，旧代码对着多出来的这一列照常读写（没写的列取默认值）。
        // 每分钟的自动记录那张表也是这样补：2026-12-27 下午之前的包建的库里没有它。
        override fun onOpen(db: SQLiteDatabase) {
            val hasTimeouts = db.rawQuery("SELECT 1 FROM pragma_table_info('synced') WHERE name = 'timeouts'", null)
                .use { it.moveToFirst() }
            if (!hasTimeouts) db.execSQL("ALTER TABLE synced ADD COLUMN timeouts INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE TABLE IF NOT EXISTS minute $MINUTE_COLUMNS")
            db.checkinTables()
        }
    }

    private val db get() = helper.writableDatabase

    fun collectHeartCheckins(owner: String?, now: Long) = db.collectCheckins(owner, now)

    fun finishHeartCheckin(cid: String) {
        db.execSQL("UPDATE heart_checkin SET sent=1 WHERE cid=?", arrayOf(cid))
    }

    override fun meta(key: String): String? = db.rawQuery(
        "SELECT value FROM meta WHERE key = ?", arrayOf(key),
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    override fun setMeta(key: String, value: String?) {
        if (value == null) db.delete("meta", "key = ?", arrayOf(key))
        else db.insertWithOnConflict("meta", null, values("key" to key, "value" to value), SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * 一个文件的所有样本一起写进去，要么全写进去，要么一条都不写。
     * 睡眠行还是那条规则：已经有一次醒得更晚的，就不让这次盖掉它。
     * 真盖掉的时候，这次文件带了哪种数据（分期、心率、呼吸率），就先把那种数据的旧记录清掉再写。
     */
    override fun apply(file: StoredFile) {
        db.beginTransaction()
        try {
            for (sample in file.daily) {
                // 上游的实体是 Java 类，主键没有非空保证
                val ts: Long? = sample.timestamp
                if (ts == null) continue
                db.insertWithOnConflict("daily", null, dailyValues(ts, sample), SQLiteDatabase.CONFLICT_REPLACE)
            }

            val covered = HashSet<Long>()
            for (sample in file.sleeps) {
                val ts: Long? = sample.timestamp
                if (ts == null) continue
                val existing = db.rawQuery("SELECT wakeup FROM sleep WHERE ts = ?", arrayOf(ts.toString())).use {
                    if (it.moveToFirst()) it.getLong(0) else null
                }
                if (existing != null && existing > sample.wakeupTime) continue
                db.insertWithOnConflict("sleep", null, sleepValues(ts, sample), SQLiteDatabase.CONFLICT_REPLACE)
                covered.add(ts)
            }

            for (sleep in file.stages.map { it.first }.distinct()) {
                if (sleep in covered) db.delete("sleep_stage", "sleep_ts = ?", arrayOf(sleep.toString()))
            }
            for ((sleep, stage) in file.stages) {
                db.insertWithOnConflict(
                    "sleep_stage", null, values("ts" to stage.timestamp, "sleep_ts" to sleep, "stage" to stage.stage),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            for ((sleep, rates) in file.heartRate) {
                if (rates.isEmpty()) continue
                val previous = heartRate(sleep).associate { it.minute to it.value }
                if (sleep in covered) db.delete("sleep_hr", "sleep_ts = ?", arrayOf(sleep.toString()))
                for (rate in rates) {
                    if (previous[rate.minute] != rate.value) db.newRate("sleep", rate.minute, rate.value)
                    db.insertWithOnConflict(
                        "sleep_hr", null,
                        values("sleep_ts" to sleep, "minute" to rate.minute, "bpm" to rate.value, "samples" to rate.samples),
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
            }

            for ((sleep, rate) in file.breathing) {
                db.insertWithOnConflict(
                    "sleep_rr", null, values("ts" to rate.minute, "sleep_ts" to sleep, "rate" to rate.value),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            for (sample in file.manual) {
                val ts = sample.timestamp
                if (sample.type == ManualRow.TYPE_HR) {
                    val previous = db.rawQuery("SELECT value FROM manual WHERE ts=? AND type=?",
                        arrayOf(ts.toString(), ManualRow.TYPE_HR.toString())).use { if (it.moveToFirst()) it.getInt(0) else null }
                    if (sample.value != previous) db.newRate("manual", ts, sample.value)
                }
                db.insertWithOnConflict(
                    "manual", null,
                    values("ts" to ts, "type" to sample.type, "value" to sample.value),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            for (row in file.minutes) {
                val previous = db.rawQuery("SELECT heart_rate FROM minute WHERE ts=?", arrayOf(row.ts.toString()))
                    .use { if (it.moveToFirst()) it.int("heart_rate") else null }
                if (previous != row.heartRate) db.newRate("minute", row.ts, row.heartRate)
                // 同一分钟取到两次（文件版本不同、或者手环又推了一遍）就用后一次的
                db.insertWithOnConflict(
                    "minute", null,
                    values(
                        "ts" to row.ts, "steps" to row.steps, "distance_cm" to row.distanceCm,
                        "active_calories" to row.activeCalories, "heart_rate" to row.heartRate, "energy" to row.energy,
                        "spo2" to row.spo2, "stress" to row.stress,
                    ),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            for (summary in file.workouts) {
                val start = summary.startTime?.time ?: continue
                db.insertWithOnConflict(
                    "workout", null,
                    values(
                        "ts" to start,
                        "end_ts" to (summary.endTime?.time ?: start),
                        "kind" to summary.activityKind,
                        "data" to (summary.summaryData ?: "{}"),
                    ),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            // 同一编号只保留最后一次回确认的结果，旧包记过的超时次数随之归零。
            db.insertWithOnConflict(
                "synced", null,
                values(
                    "file_id" to file.fileId.hexKey(), "synced_at" to file.syncedAt,
                    "parsed" to if (file.parsed) 1 else 0, "timeouts" to 0,
                ),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun dailyValues(ts: Long, s: XiaomiDailySummarySample) = values(
        "ts" to ts, "tz" to s.timezone, "steps" to s.steps, "active_calories" to s.activeCalories,
        "calories" to s.calories, "hr_resting" to s.hrResting, "hr_avg" to s.hrAvg, "hr_min" to s.hrMin,
        "hr_max" to s.hrMax, "standing" to s.standing, "spo2_avg" to s.spo2Avg, "spo2_min" to s.spo2Min,
        "spo2_max" to s.spo2Max, "stress_avg" to s.stressAvg, "stress_max" to s.stressMax, "stress_min" to s.stressMin,
        "recovery_hours" to s.recoveryHours, "training_load_day" to s.trainingLoadDay,
        "training_load_week" to s.trainingLoadWeek, "training_load_level" to s.trainingLoadLevel,
        "vitality_light" to s.vitalityIncreaseLight, "vitality_moderate" to s.vitalityIncreaseModerate,
        "vitality_high" to s.vitalityIncreaseHigh, "vitality_current" to s.vitalityCurrent,
    )

    private fun sleepValues(ts: Long, s: XiaomiSleepTimeSample) = values(
        "ts" to ts, "wakeup" to s.wakeupTime, "is_awake" to if (s.isAwake) 1 else 0,
        "total" to s.totalDuration, "deep" to s.deepSleepDuration, "light" to s.lightSleepDuration,
        "rem" to s.remSleepDuration, "awake" to s.awakeDuration, "into_bed" to s.intoBedTime,
    )

    override fun daily(from: Long, to: Long): List<DailyRow> = db.rawQuery(
        "SELECT * FROM daily WHERE ts >= ? AND ts < ? ORDER BY ts", arrayOf(from.toString(), to.toString()),
    ).use {
        it.rows {
            DailyRow(
                ts = long("ts"), tz = int("tz"), steps = int("steps"), activeCalories = int("active_calories"),
                calories = int("calories"), hrResting = int("hr_resting"), hrAvg = int("hr_avg"), hrMin = int("hr_min"),
                hrMax = int("hr_max"), standing = int("standing"), spo2Avg = int("spo2_avg"), spo2Min = int("spo2_min"),
                spo2Max = int("spo2_max"), stressAvg = int("stress_avg"), stressMax = int("stress_max"),
                stressMin = int("stress_min"), recoveryHours = int("recovery_hours"),
                trainingLoadDay = int("training_load_day"), trainingLoadWeek = int("training_load_week"),
                trainingLoadLevel = int("training_load_level"), vitalityLight = int("vitality_light"),
                vitalityModerate = int("vitality_moderate"), vitalityHigh = int("vitality_high"),
                vitalityCurrent = int("vitality_current"),
            )
        }
    }

    override fun sleeps(from: Long, to: Long): List<SleepRow> = db.rawQuery(
        // 未结束又没有醒来时间的记录按入睡时间归入区间，避免旧记录一直命中。
        "SELECT * FROM sleep WHERE ts < ? AND " +
            "(CASE WHEN is_awake = 1 AND wakeup = 0 THEN ts ELSE wakeup END) >= CAST(? AS INTEGER) ORDER BY ts",
        arrayOf(to.toString(), from.toString()),
    ).use {
        it.rows {
            SleepRow(
                ts = long("ts"), wakeup = long("wakeup"), totalMinutes = int("total") ?: 0,
                deepMinutes = int("deep") ?: 0, lightMinutes = int("light") ?: 0, remMinutes = int("rem") ?: 0,
                awakeMinutes = int("awake") ?: 0,
                intoBed = if (isNull(getColumnIndexOrThrow("into_bed"))) null else long("into_bed"),
                unfinished = int("is_awake") == 1,
            )
        }
    }

    override fun stages(sleepTs: Long): List<MinuteStage> = db.rawQuery(
        "SELECT ts, stage FROM sleep_stage WHERE sleep_ts = ? ORDER BY ts", arrayOf(sleepTs.toString()),
    ).use { it.rows { MinuteStage(long("ts"), int("stage") ?: 0) } }

    override fun heartRate(sleepTs: Long): List<MinuteRate> = db.rawQuery(
        "SELECT minute, bpm, samples FROM sleep_hr WHERE sleep_ts = ? ORDER BY minute", arrayOf(sleepTs.toString()),
    ).use { it.rows { MinuteRate(long("minute"), int("bpm") ?: 0, int("samples") ?: 1) } }

    override fun breathing(sleepTs: Long): List<MinuteRate> = db.rawQuery(
        "SELECT ts, rate FROM sleep_rr WHERE sleep_ts = ? ORDER BY ts", arrayOf(sleepTs.toString()),
    ).use { it.rows { MinuteRate(long("ts"), int("rate") ?: 0) } }

    override fun manual(from: Long, to: Long): List<ManualRow> = db.rawQuery(
        "SELECT ts, type, value FROM manual WHERE ts >= ? AND ts < ? ORDER BY ts", arrayOf(from.toString(), to.toString()),
    ).use { it.rows { ManualRow(long("ts"), int("type") ?: 0, int("value") ?: 0) } }

    override fun workouts(from: Long, to: Long): List<WorkoutRow> = db.rawQuery(
        "SELECT ts, end_ts, kind, data FROM workout WHERE ts >= ? AND ts < ? ORDER BY ts", arrayOf(from.toString(), to.toString()),
    ).use { it.rows { WorkoutRow(long("ts"), long("end_ts"), int("kind") ?: 0, text("data")) } }

    override fun minutes(from: Long, to: Long): List<MinuteRow> = db.rawQuery(
        "SELECT * FROM minute WHERE ts >= ? AND ts < ? ORDER BY ts", arrayOf(from.toString(), to.toString()),
    ).use {
        it.rows {
            MinuteRow(
                ts = long("ts"), steps = int("steps"), distanceCm = int("distance_cm"), activeCalories = int("active_calories"),
                heartRate = int("heart_rate"), energy = int("energy"), spo2 = int("spo2"), stress = int("stress"),
            )
        }
    }

    override fun wipe() {
        db.beginTransaction()
        try {
            for (table in TABLES) db.delete(table, null, null)
            for (key in listOf(
                BandStore.META_SYNCED_AT, BandStore.META_SYNCED_FILES, BandStore.META_FAILED_FILES,
                BandStore.META_BATTERY, BandStore.META_READ_AT, BandStore.META_FIRMWARE, BandStore.META_MODEL,
            )) {
                db.delete("meta", "key = ?", arrayOf(key))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
