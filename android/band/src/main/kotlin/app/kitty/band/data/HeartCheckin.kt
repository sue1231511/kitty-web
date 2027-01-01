package app.kitty.band.data

import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/** 由宿主应用在后台接收同步结束事件，不依赖 Activity 或聊天页。 */
interface HeartCheckinHost {
    fun onBandSynced(store: SqliteBandStore)
}

data class HeartCheckin(val cid: String, val kind: String, val time: Long, val bpm: Int)

internal const val MINUTE = 60_000L
internal const val COOLDOWN = 30 * MINUTE

internal fun heartRules(bpm: Int, time: Long, steps: Map<Long, Int?>, asleep: Boolean): List<String> = buildList {
    if (bpm < 10) return@buildList
    if (asleep && bpm >= 100) add("sleep_high")
    val minute = time / MINUTE * MINUTE
    if ((bpm >= 120 || bpm <= 45) && (0..5).all { steps[minute - it * MINUTE] == 0 }) {
        add(if (bpm >= 120) "rest_high" else "rest_low")
    }
}

// 样本随文件一起提交。只记录新值，旧库升级不会把整段历史当成新同步。
internal fun SQLiteDatabase.checkinTables() {
    execSQL("CREATE TABLE IF NOT EXISTS heart_incoming (source TEXT, ts INTEGER, bpm INTEGER, PRIMARY KEY(source,ts))")
    execSQL("CREATE TABLE IF NOT EXISTS heart_checkin (kind TEXT PRIMARY KEY, owner TEXT, cid TEXT, ts INTEGER, bpm INTEGER, triggered INTEGER, sent INTEGER)")
}

internal fun SQLiteDatabase.newRate(source: String, ts: Long, bpm: Int?) {
    if (bpm == null || bpm < 10 || bpm in 46..99) {
        delete("heart_incoming", "source=? AND ts=?", arrayOf(source, ts.toString()))
        return
    }
    execSQL("INSERT OR REPLACE INTO heart_incoming(source,ts,bpm) VALUES(?,?,?)", arrayOf<Any>(source, ts, bpm))
}

/** 文件到达顺序不固定，等整批落库后再关联零步数和睡眠时段。 */
internal fun SQLiteDatabase.collectCheckins(owner: String?, now: Long): List<HeartCheckin> {
    beginTransaction()
    try {
        if (owner == null) {
            delete("heart_checkin", null, null)
        } else {
            delete("heart_checkin", "owner<>?", arrayOf(owner))
            val latest = mutableMapOf<String, Pair<Long, Int>>()
            rawQuery("SELECT ts,bpm FROM heart_incoming ORDER BY ts DESC", null).use { rows ->
                while (rows.moveToNext()) {
                    val ts = rows.getLong(0)
                    val bpm = rows.getInt(1)
                    val minute = ts / MINUTE * MINUTE
                    val steps = mutableMapOf<Long, Int?>()
                    if (bpm >= 120 || bpm <= 45) {
                        rawQuery("SELECT ts,steps FROM minute WHERE ts>=? AND ts<? ORDER BY ts",
                            arrayOf((minute - 5 * MINUTE).toString(), (minute + MINUTE).toString())).use { samples ->
                            while (samples.moveToNext()) {
                                val key = samples.getLong(0) / MINUTE * MINUTE
                                if (key !in steps || steps[key] == 0) steps[key] = if (samples.isNull(1)) null else samples.getInt(1)
                            }
                        }
                    }
                    val asleep = bpm >= 100 && rawQuery("SELECT 1 FROM sleep WHERE ts<=? AND wakeup>? LIMIT 1",
                        arrayOf(ts.toString(), ts.toString())).use { it.moveToFirst() }
                    for (kind in heartRules(bpm, ts, steps, asleep)) latest.putIfAbsent(kind, ts to bpm)
                }
            }
            for ((kind, sample) in latest) {
                val last = rawQuery("SELECT triggered FROM heart_checkin WHERE kind=?", arrayOf(kind))
                    .use { if (it.moveToFirst()) it.getLong(0) else null }
                if (last != null && now - last < COOLDOWN) continue
                execSQL("INSERT OR REPLACE INTO heart_checkin(kind,owner,cid,ts,bpm,triggered,sent) VALUES(?,?,?,?,?,?,0)",
                    arrayOf<Any>(kind, owner, "band-${UUID.randomUUID()}", sample.first, sample.second, now))
            }
        }
        delete("heart_incoming", null, null)
        val pending = buildList {
            rawQuery("SELECT cid,kind,ts,bpm FROM heart_checkin WHERE sent=0 ORDER BY ts", null).use {
                while (it.moveToNext()) add(HeartCheckin(it.getString(0), it.getString(1), it.getLong(2), it.getInt(3)))
            }
        }
        setTransactionSuccessful()
        return pending
    } finally { endTransaction() }
}
