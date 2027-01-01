package app.kitty.band

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.kitty.band.data.BandStore
import app.kitty.band.tool.BandQuery
import app.kitty.band.tool.HISTORY_TOPICS
import app.kitty.band.tool.localHealth
import app.kitty.ui.DeviceStyle
import app.kitty.ui.Kitty
import app.kitty.ui.KittyButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.TimeZone

@Composable
internal fun BandHealth(store: BandStore, revision: Long) {
    val c = Kitty.colors
    val s = DeviceStyle
    val today = LocalDate.now()
    var selected by remember { mutableStateOf<LocalDate?>(null) }
    val date = selected ?: today
    var selection by remember { mutableStateOf("sleep") }
    val topic = selection
    val records by key(date, topic, store) {
        produceState<String?>(null, revision) {
            value = try {
                withContext(Dispatchers.IO) {
                    val zone = TimeZone.getDefault()
                    fun start(day: LocalDate) = day.atStartOfDay(zone.toZoneId()).toInstant().toEpochMilli()
                    localHealth(store, BandQuery(topic, start(date), start(date.plusDays(1)), 1), zone)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "读取健康记录失败"
            }
        }
    }
    HorizontalDivider(thickness = s.line, color = c.line)
    Column(Modifier.fillMaxWidth().padding(vertical = s.sectionGap), verticalArrangement = Arrangement.spacedBy(s.gap)) {
        Text("健康数据", color = c.ink, style = s.heading)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            KittyButton("前一天", { selected = date.minusDays(1) })
            Text(if (date == today) "今天 · ${date.monthValue}月${date.dayOfMonth}日" else date.toString(),
                style = s.name, color = c.ink)
            KittyButton("后一天", { selected = date.plusDays(1).takeIf { it < today } }, enabled = date < today)
        }
        HISTORY_TOPICS.entries.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                for ((what, name) in row) {
                    KittyButton(name, { selection = what }, Modifier.weight(1f), primary = topic == what)
                }
            }
        }
        Column(Modifier.fillMaxWidth().background(c.surface, BandStyle.fieldShape).padding(s.gap),
            verticalArrangement = Arrangement.spacedBy(s.smallGap)) {
            for (line in (records ?: "正在读取…").lines()) {
                val heading = line.startsWith('【')
                Text(line, style = if (heading) s.heading else s.hint, color = if (heading) c.ink else c.ink2)
            }
        }
    }
}
