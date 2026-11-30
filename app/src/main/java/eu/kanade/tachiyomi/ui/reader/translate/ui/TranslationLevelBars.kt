package eu.kanade.tachiyomi.ui.reader.translate.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.tachiyomi.ui.reader.translate.TranslationPreferences
import eu.kanade.tachiyomi.ui.reader.translate.flow.BatchLevel
import eu.kanade.tachiyomi.ui.reader.translate.flow.SpeedLevel
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.roundToInt

// KMK -->
private val BarAccent = Color(0xFFE91E8C)
private val BarTrack = Color(0xFF5E2A78)
private val BarText = Color(0xFFD1B3E0)

/** The three-position bar that sets how much text is gathered before it is sent to the engine. */
@Composable
fun BatchLevelBar(modifier: Modifier = Modifier) {
    val prefs = remember { Injekt.get<TranslationPreferences>() }
    val id by prefs.batchLevel().collectAsState()
    val level = BatchLevel.fromId(id)
    val labels = listOf(
        stringResource(KMR.strings.translate_batch_small),
        stringResource(KMR.strings.translate_batch_medium),
        stringResource(KMR.strings.translate_batch_large),
    )
    val hint = when (level) {
        BatchLevel.SMALL -> stringResource(KMR.strings.translate_batch_hint_small)
        BatchLevel.MEDIUM -> stringResource(KMR.strings.translate_batch_hint_medium)
        BatchLevel.LARGE -> stringResource(KMR.strings.translate_batch_hint_large)
    }
    ThreeStepBar(
        modifier = modifier,
        title = stringResource(KMR.strings.translate_batch_title),
        labels = labels,
        selected = level.ordinal,
        onSelect = { prefs.batchLevel().set(BatchLevel.entries[it].id) },
        description = stringResource(KMR.strings.translate_batch_desc, level.maxItems, level.maxChars, level.maxPages),
        hint = hint,
    )
}

/** The three-position bar that sets how fast requests are made, independent of the amount of text. */
@Composable
fun SpeedLevelBar(modifier: Modifier = Modifier) {
    val prefs = remember { Injekt.get<TranslationPreferences>() }
    val id by prefs.speedLevel().collectAsState()
    val level = SpeedLevel.fromId(id)
    val labels = listOf(
        stringResource(KMR.strings.translate_speed_slow),
        stringResource(KMR.strings.translate_speed_medium),
        stringResource(KMR.strings.translate_speed_fast),
    )
    val hint = when (level) {
        SpeedLevel.SLOW -> stringResource(KMR.strings.translate_speed_hint_slow)
        SpeedLevel.MEDIUM -> stringResource(KMR.strings.translate_speed_hint_medium)
        SpeedLevel.FAST -> stringResource(KMR.strings.translate_speed_hint_fast)
    }
    ThreeStepBar(
        modifier = modifier,
        title = stringResource(KMR.strings.translate_speed_title),
        labels = labels,
        selected = level.ordinal,
        onSelect = { prefs.speedLevel().set(SpeedLevel.entries[it].id) },
        description = stringResource(
            KMR.strings.translate_speed_desc,
            level.maxConcurrent,
            level.minIntervalMs.toInt(),
            level.prefetchPages,
        ),
        hint = hint,
    )
}

@Composable
private fun ThreeStepBar(
    title: String,
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    description: String,
    hint: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, color = Color.White, fontSize = 14.sp)
        Slider(
            value = selected.toFloat(),
            onValueChange = { onSelect(it.roundToInt().coerceIn(0, labels.lastIndex)) },
            valueRange = 0f..labels.lastIndex.toFloat(),
            steps = labels.size - 2,
            colors = SliderDefaults.colors(
                thumbColor = BarAccent,
                activeTrackColor = BarAccent,
                inactiveTrackColor = BarTrack,
                activeTickColor = Color.White,
                inactiveTickColor = Color.White,
            ),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEachIndexed { i, label ->
                Text(label, color = if (i == selected) Color.White else BarText, fontSize = 12.sp)
            }
        }
        Text(description, color = BarText, fontSize = 12.sp)
        Text(hint, color = Color(0xFF9E9E9E), fontSize = 11.sp)
    }
}
// KMK <--
