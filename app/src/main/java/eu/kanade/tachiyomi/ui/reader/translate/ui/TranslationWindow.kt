package eu.kanade.tachiyomi.ui.reader.translate.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.reader.translate.OcrEngineMode
import eu.kanade.tachiyomi.ui.reader.translate.PageTranslationService
import eu.kanade.tachiyomi.ui.reader.translate.StyleTemplate
import eu.kanade.tachiyomi.ui.reader.translate.TextStylePreferences
import eu.kanade.tachiyomi.ui.reader.translate.TranslationEngine
import eu.kanade.tachiyomi.ui.reader.translate.TranslationLanguages
import eu.kanade.tachiyomi.ui.reader.translate.TranslationPreferences
import eu.kanade.tachiyomi.ui.reader.translate.ai.AiProfileStore
import eu.kanade.tachiyomi.ui.reader.translate.font.FontStore
import eu.kanade.tachiyomi.ui.reader.translate.free.FreeEngines
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.roundToInt

// KMK -->
private val Purple = Color(0xFF9C27B0)
private val Pink = Color(0xFFE91E8C)
private val PanelColor = Color(0xF2101010)
private val GradientBrush = Brush.horizontalGradient(listOf(Pink, Color(0xFF7B1FA2)))

/**
 * Floating translation window of the reader. It stays small, never blocks the page, collapses to a
 * draggable icon on a tap on the page and hides while scrolling (see [TranslationWindowState]).
 */
@Composable
fun TranslationWindow() {
    val prefs = remember { Injekt.get<TranslationPreferences>() }
    val enabledWindow by prefs.popupEnabled().collectAsState()
    val translating by prefs.enabled().collectAsState()
    // The panel can always be opened from the reader's translate icon; the floating icon needs both switches.
    val showIcon = enabledWindow && translating

    val expanded by TranslationWindowState.expanded.collectAsState()
    val hidden by TranslationWindowState.hidden.collectAsState()
    val target by prefs.targetLanguage().collectAsState()
    var screen by remember { mutableStateOf<Screen?>(null) }

    val direction = if (target == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current
    androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides direction) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            when {
                expanded -> {
                    TranslationPanel(onOpenScreen = { screen = it })
                    DisposableEffect(Unit) {
                        TranslationWindowState.bounds = null
                        onDispose { }
                    }
                }
                hidden || !showIcon -> DisposableEffect(Unit) {
                    TranslationWindowState.bounds = null
                    onDispose { }
                }
                else -> {
                    val sizePx = with(density) { 52.dp.toPx() }
                    val maxX = with(density) { maxWidth.toPx() } - sizePx
                    val maxY = with(density) { maxHeight.toPx() } - sizePx
                    var x by remember { mutableFloatStateOf(prefs.popupIconX().get().coerceIn(0f, 1f) * maxX) }
                    var y by remember { mutableFloatStateOf(prefs.popupIconY().get().coerceIn(0f, 1f) * maxY) }
                    Box(
                        modifier = Modifier
                            .absoluteOffset { IntOffset(x.roundToInt(), y.roundToInt()) }
                            .size(52.dp)
                            .onGloballyPositioned {
                                val b = it.boundsInWindow()
                                TranslationWindowState.bounds = android.graphics.RectF(b.left, b.top, b.right, b.bottom)
                            }
                            .clip(CircleShape)
                            .background(GradientBrush)
                            .border(2.dp, Color.Black.copy(alpha = 0.6f), CircleShape)
                            .pointerInput(maxX, maxY) {
                                detectTapGestures(onTap = { TranslationWindowState.expanded.value = true })
                            }
                            .pointerInput(maxX, maxY) {
                                detectDragGestures(
                                    onDragEnd = {
                                        if (maxX > 0f) prefs.popupIconX().set((x / maxX).coerceIn(0f, 1f))
                                        if (maxY > 0f) prefs.popupIconY().set((y / maxY).coerceIn(0f, 1f))
                                    },
                                ) { change, drag ->
                                    change.consume()
                                    x = (x + drag.x).coerceIn(0f, maxX)
                                    y = (y + drag.y).coerceIn(0f, maxY)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Translate, contentDescription = null, tint = Color.White)
                    }
                }
            }
        }
    }

    screen?.let { shown ->
        Dialog(
            onDismissRequest = { screen = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(modifier = Modifier.fillMaxSize()) {
                androidx.compose.runtime.CompositionLocalProvider(LocalScreenClose provides { screen = null }) {
                    Navigator(shown)
                }
            }
        }
    }
}

/**
 * The translation controls. It is a modal dialog in the middle of the screen: while it is open the reader
 * and its menus are behind it, and a tap outside or the back gesture closes it.
 */
@Composable
private fun TranslationPanel(onOpenScreen: (Screen) -> Unit) {
    val prefs = remember { Injekt.get<TranslationPreferences>() }
    val style = remember { Injekt.get<TextStylePreferences>() }
    val store = remember { Injekt.get<AiProfileStore>() }
    val fonts = remember { Injekt.get<FontStore>() }
    val enabled by prefs.enabled().collectAsState()
    val template by prefs.styleTemplate().collectAsState()
    val source by prefs.sourceLanguage().collectAsState()
    val target by prefs.targetLanguage().collectAsState()
    val engine by prefs.engine().collectAsState()
    val ocrEngine by prefs.ocrEngine().collectAsState()
    val defaultFont by style.defaultFontId().collectAsState()
    val profiles by store.profilesFlow().collectAsState(store.profiles())
    val defaultId by store.defaultIdFlow().collectAsState("")
    val fontList by fonts.fontsFlow().collectAsState(fonts.fonts())
    val status by PageTranslationService.status.collectAsState()
    val recent by PageTranslationService.recent.collectAsState()
    val active = profiles.firstOrNull { it.id == defaultId } ?: profiles.firstOrNull()
    val autoLabel = stringResource(KMR.strings.pref_page_translation_auto)
    fun languageName(code: String) =
        if (code == TranslationLanguages.AUTO) autoLabel else TranslationLanguages.nameOf(code)

    Dialog(
        onDismissRequest = { TranslationWindowState.expanded.value = false },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val maxPanelHeight = LocalConfiguration.current.screenHeightDp.dp * 0.82f
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = maxPanelHeight)
                .clip(RoundedCornerShape(24.dp))
                .background(PanelColor)
                .border(2.dp, Purple, RoundedCornerShape(24.dp))
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(KMR.strings.translate_window_title),
                    color = Color.White,
                    fontSize = 18.sp,
                    modifier = Modifier.weight(1f),
                )
                GradientButton(stringResource(KMR.strings.translate_window_collapse)) {
                    TranslationWindowState.expanded.value = false
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.weight(1f)) {
                    Chooser(
                        label = stringResource(KMR.strings.translate_window_from),
                        current = languageName(source),
                        options = listOf(TranslationLanguages.AUTO to autoLabel) + TranslationLanguages.all,
                        onPick = { prefs.sourceLanguage().set(it) },
                    )
                }
                GradientButton("⇄") {
                    if (source != TranslationLanguages.AUTO) {
                        prefs.sourceLanguage().set(target)
                        prefs.targetLanguage().set(source)
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    Chooser(
                        label = stringResource(KMR.strings.translate_window_to),
                        current = languageName(target),
                        options = TranslationLanguages.all,
                        onPick = { prefs.targetLanguage().set(it) },
                    )
                }
            }

            val ocrNames = listOf(
                OcrEngineMode.AUTO.id to stringResource(KMR.strings.translate_ocr_auto),
                OcrEngineMode.PADDLE.id to stringResource(KMR.strings.translate_ocr_paddle),
                OcrEngineMode.MLKIT.id to stringResource(KMR.strings.translate_ocr_mlkit),
            )
            Chooser(
                label = stringResource(KMR.strings.translate_ocr_engine),
                current = ocrNames.firstOrNull { it.first == ocrEngine }?.second
                    ?: ocrNames.first().second,
                options = ocrNames,
                onPick = { prefs.ocrEngine().set(it) },
            )

            val engineNames = mapOf(
                TranslationEngine.AI.id to stringResource(KMR.strings.translate_engine_ai),
                TranslationEngine.ONLINE.id to stringResource(KMR.strings.translate_engine_online),
            )
            Chooser(
                label = stringResource(KMR.strings.translate_window_engine),
                current = engineNames[engine].orEmpty(),
                options = engineNames.toList(),
                onPick = { prefs.engine().set(it) },
            )

            val online = engine == TranslationEngine.ONLINE.id
            if (online) FreeEngineControls()
            val statusText = when {
                !online && active == null -> stringResource(KMR.strings.translate_window_no_provider)
                !online && active != null && !store.hasKey(active.id) -> stringResource(KMR.strings.ai_model_no_key)
                else -> when (val s = status) {
                    is PageTranslationService.Status.Working ->
                        stringResource(KMR.strings.translate_window_status_working)
                    is PageTranslationService.Status.Done -> stringResource(KMR.strings.translate_window_status_done)
                    is PageTranslationService.Status.Failed ->
                        stringResource(KMR.strings.translate_window_status_failed, s.message)
                    else -> stringResource(KMR.strings.translate_window_status_idle)
                }
            }
            Text(statusText, color = Color(0xFFD1B3E0), fontSize = 13.sp)

            if (!online && profiles.isNotEmpty()) {
                Chooser(
                    label = stringResource(KMR.strings.ai_model_provider),
                    current = active?.name.orEmpty(),
                    options = profiles.map { it.id to it.name },
                    onPick = { store.setDefault(it) },
                )
                active?.let { profile ->
                    val models = listOf(
                        profile.effectiveModel,
                        profile.providerKind.defaultModel,
                        profile.effectiveVisionModel,
                    ).filter { it.isNotBlank() }.distinct()
                    Chooser(
                        label = stringResource(KMR.strings.ai_model_model_id),
                        current = profile.effectiveModel,
                        options = models.map { it to it },
                        onPick = { store.save(profile.copy(model = it)) },
                    )
                }
            }

            BatchLevelBar()
            SpeedLevelBar()

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (enabled) {
                    GradientButton(stringResource(KMR.strings.pref_page_translation_retranslate)) {
                        prefs.requestRetranslate()
                    }
                    GradientButton(stringResource(KMR.strings.translate_window_show_original)) {
                        prefs.enabled().set(false)
                    }
                } else {
                    GradientButton(stringResource(KMR.strings.translate_window_start)) {
                        prefs.enabled().set(true)
                    }
                }
            }

            val templateNames = mapOf(
                StyleTemplate.PROFESSIONAL.id to stringResource(KMR.strings.page_translation_style_professional),
                StyleTemplate.NATURAL.id to stringResource(KMR.strings.page_translation_style_natural),
                StyleTemplate.LITERAL.id to stringResource(KMR.strings.page_translation_style_literal),
                StyleTemplate.NOVEL.id to stringResource(KMR.strings.page_translation_style_novel),
                StyleTemplate.MANHWA.id to stringResource(KMR.strings.page_translation_style_manhwa),
                StyleTemplate.YOUTH.id to stringResource(KMR.strings.page_translation_style_youth),
                StyleTemplate.CUSTOM.id to stringResource(KMR.strings.page_translation_style_custom),
            )
            Chooser(
                label = stringResource(KMR.strings.pref_page_translation_style),
                current = templateNames[template].orEmpty(),
                options = templateNames.toList(),
                onPick = { prefs.styleTemplate().set(it) },
            )
            val systemFont = stringResource(KMR.strings.fonts_system)
            Chooser(
                label = stringResource(KMR.strings.fonts_default),
                current = fontList.firstOrNull { it.id == defaultFont }?.name ?: systemFont,
                options = listOf("" to systemFont) + fontList.map { it.id to it.name },
                onPick = { style.defaultFontId().set(it) },
            )

            recent?.let { page ->
                Text(
                    stringResource(KMR.strings.translate_window_original) + " → " +
                        stringResource(KMR.strings.translate_window_translated) +
                        if (page.usedVision) " · " + stringResource(KMR.strings.translate_window_vision_used) else "",
                    color = Color(0xFFD1B3E0),
                    fontSize = 12.sp,
                )
                page.items.take(MAX_LISTED).forEach { (original, translated) ->
                    Column {
                        Text(original, color = Color(0xFF9E9E9E), fontSize = 12.sp)
                        Text(translated, color = Color.White, fontSize = 14.sp)
                    }
                }
            } ?: Text(
                stringResource(KMR.strings.translate_window_nothing),
                color = Color(0xFF9E9E9E),
                fontSize = 12.sp,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GradientButton(stringResource(KMR.strings.translate_window_api_settings)) {
                    onOpenScreen(AiModelScreen())
                }
                GradientButton(stringResource(KMR.strings.translate_window_font_settings)) {
                    onOpenScreen(FontManagerScreen())
                }
            }
        }
    }
}

private const val MAX_LISTED = 30

/** The free engine to use and whether the other free engines may take over when it fails. */
@Composable
private fun FreeEngineControls() {
    val prefs = remember { Injekt.get<TranslationPreferences>() }
    val engines = remember { Injekt.get<FreeEngines>().all }
    val chosen by prefs.freeEngine().collectAsState()
    val fallback by prefs.freeFallback().collectAsState()
    Chooser(
        label = stringResource(KMR.strings.translate_free_engine),
        current = engines.firstOrNull { it.id == chosen }?.displayName ?: chosen,
        options = engines.map { it.id to it.displayName },
        onPick = { prefs.freeEngine().set(it) },
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(KMR.strings.translate_free_fallback),
            color = Color.White,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = fallback, onCheckedChange = { prefs.freeFallback().set(it) })
    }
}

@Composable
private fun GradientButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(GradientBrush)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 13.sp)
    }
}

@Composable
private fun Chooser(label: String, current: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, Purple, RoundedCornerShape(12.dp))
                .clickable { open = true }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // The marks keep "Label: value" in reading order when the window is right-to-left.
            Text("\u202A$label: $current\u202C", color = Color.White, fontSize = 13.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        open = false
                        onPick(id)
                    },
                )
            }
        }
    }
}
// KMK <--
