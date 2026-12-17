package de.uditkaro.rax.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.data.Settings
import de.uditkaro.rax.terminal.TerminalFonts
import de.uditkaro.rax.terminal.TerminalFonts.ImportResult
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.CheckRow
import de.uditkaro.rax.ui.components.Footnote
import de.uditkaro.rax.ui.components.Group
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.LargeTitleScreen
import de.uditkaro.rax.ui.components.RaxSlider
import de.uditkaro.rax.ui.components.RowBase
import de.uditkaro.rax.ui.components.SectionHeader
import de.uditkaro.rax.activeTheme
import de.uditkaro.rax.ui.terminal.TerminalPreview
import de.uditkaro.rax.ui.terminal.rememberTerminalFont
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FontScreen(graph: AppGraph, onBack: () -> Unit) {
    val settings by graph.settings.collectAsStateWithLifecycle()
    val catalog by graph.themes.collectAsStateWithLifecycle()
    val imported by graph.fonts.importedChoices.collectAsStateWithLifecycle()
    val s = settings ?: return
    val themes = catalog ?: return
    val theme = activeTheme(s, themes)
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    val r = LocalContext.current.resources

    // The slider moves the preview live and writes the size when the finger lifts.
    var size by remember(s.fontSize) { mutableFloatStateOf(s.fontSize) }
    val terminalFont = rememberTerminalFont(graph, s.fontId)

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            val result = try {
                graph.fonts.import(uris)
            } finally {
                importing = false
            }
            when (result) {
                is ImportResult.Added -> {
                    problem = null
                    val added = graph.fonts.importedChoices.value.firstOrNull { it.name == result.names.firstOrNull() }
                    if (added != null) graph.updateSettings { setFont(added.id) }
                }
                is ImportResult.Failed -> problem = when (result.reason) {
                    ImportResult.Reason.NotAFont -> r.getString(R.string.font_error_not_font)
                    ImportResult.Reason.NotMonospaced -> r.getString(R.string.font_error_proportional)
                    ImportResult.Reason.Unreadable -> r.getString(R.string.font_error_unreadable)
                    ImportResult.Reason.TooLarge ->
                        r.getString(R.string.font_error_too_large, (TerminalFonts.MAX_FILE_BYTES / (1024 * 1024)).toInt())
                    ImportResult.Reason.NotSaved -> r.getString(R.string.font_error_not_saved)
                }
            }
        }
    }

    LargeTitleScreen(stringResource(R.string.font_title), onBack) {
        item(key = "preview") {
            // The preview keeps the height of the largest size, so the slider below it stays under the finger.
            val tallest = with(LocalDensity.current) { (Settings.FONT_SIZES.endInclusive * PREVIEW_LINE_HEIGHT * 3).sp.toDp() }
            Box(
                Modifier
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(androidx.compose.ui.graphics.Color(theme.terminal.background))
                    .border(1.dp, Rax.colors.stroke, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .heightIn(min = tallest),
            ) {
                // The system's monospace font holds the preview's place while the font loads.
                TerminalPreview(terminalFont ?: FontFamily.Monospace, size, theme.terminal)
            }
        }
        item(key = "size") {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("A", Modifier.clearAndSetSemantics {}, style = RaxType.footnote, color = Rax.colors.textSecondary)
                val sizeLabel = stringResource(R.string.font_size)
                RaxSlider(
                    value = size,
                    onValueChange = { size = it.roundToInt().toFloat() },
                    valueRange = Settings.FONT_SIZES,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp)
                        .semantics {
                            contentDescription = sizeLabel
                            stateDescription = size.roundToInt().toString()
                        },
                    steps = (Settings.FONT_SIZES.endInclusive - Settings.FONT_SIZES.start).toInt() - 1,
                    onValueChangeFinished = { graph.updateSettings { setFontSize(size) } },
                )
                Text("A", Modifier.clearAndSetSemantics {}, style = RaxType.title, color = Rax.colors.textSecondary)
                Text(
                    size.roundToInt().toString(),
                    Modifier.width(36.dp).padding(start = 12.dp).clearAndSetSemantics {},
                    style = RaxType.bodyStrong,
                    color = Rax.colors.text,
                )
            }
        }
        item(key = "bundled") {
            SectionHeader(stringResource(R.string.font_bundled))
            Group {
                graph.fonts.bundledChoices.forEach { font ->
                    row { FontRow(graph, font, font.id == s.fontId) { graph.updateSettings { setFont(font.id) } } }
                }
            }
        }
        item(key = "imported") {
            SectionHeader(stringResource(R.string.font_imported))
            Group {
                imported.forEach { font ->
                    row {
                        FontRow(
                            graph, font, font.id == s.fontId,
                            onRemove = {
                                scope.launch {
                                    if (!graph.fonts.remove(font.id)) problem = r.getString(R.string.font_error_not_removed)
                                    else if (s.fontId == font.id) graph.updateSettings { setFont(Settings.DEFAULT_FONT) }
                                }
                            },
                        ) { graph.updateSettings { setFont(font.id) } }
                    }
                }
                row {
                    // A spinner while a file is read, which for a large collection takes a moment, and no second pick.
                    RowBase(onClick = { if (!importing) pick.launch(arrayOf("*/*")) }) {
                        Text(stringResource(R.string.font_add), Modifier.weight(1f), style = RaxType.body, color = Rax.colors.link)
                        if (importing) CircularProgressIndicator(Modifier.size(20.dp), color = Rax.colors.textSecondary, strokeWidth = 2.dp)
                    }
                }
            }
            problem?.let { Footnote(it) }
            Footnote(stringResource(R.string.font_add_footnote))
        }
    }
}

@Composable
private fun FontRow(
    graph: AppGraph,
    font: TerminalFonts.Choice,
    selected: Boolean,
    onRemove: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val version by graph.fonts.version.collectAsStateWithLifecycle()
    val typeface by produceState(graph.fonts.cachedPreview(font.id), font.id, version) {
        value = withContext(Dispatchers.IO) { graph.fonts.preview(font.id) }
    }
    val family = remember(typeface) { typeface?.let { FontFamily(it) } }
    var menu by remember { mutableStateOf(false) }
    Box {
        CheckRow(
            title = font.name,
            selected = selected,
            onClick = onClick,
            titleStyle = RaxType.body.copy(fontFamily = family ?: RaxType.body.fontFamily, fontSize = 16.sp),
            trailing = {
                if (onRemove != null) {
                    IconAction(R.drawable.ic_more_horiz, stringResource(R.string.font_more, font.name), { menu = true }, tint = Rax.colors.textSecondary)
                }
            },
        )
        if (onRemove != null) {
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.font_remove), color = Rax.colors.danger) },
                    onClick = {
                        menu = false
                        onRemove()
                    },
                )
            }
        }
    }
}

/** A terminal row's height as a multiple of the font size, a little more than most fonts need. */
private const val PREVIEW_LINE_HEIGHT = 1.4f
