package de.uditkaro.rax.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.RemoteDir
import de.uditkaro.rax.rex.RemoteEntry
import de.uditkaro.rax.rex.RexException
import de.uditkaro.rax.rex.listDir
import de.uditkaro.rax.rex.remoteChild
import de.uditkaro.rax.rex.remoteParent
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.Footnote
import de.uditkaro.rax.ui.components.Hairline
import de.uditkaro.rax.ui.components.IconAction
import de.uditkaro.rax.ui.components.Metrics
import de.uditkaro.rax.ui.components.RaxIcon
import de.uditkaro.rax.ui.components.RaxSheet
import de.uditkaro.rax.ui.components.RowBase
import de.uditkaro.rax.ui.components.rememberRaxSheetState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The folders and files of the computer that runs the pane [blockId], starting where the pane's program is.
 * A folder opens, and a file goes to the phone's Downloads.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesSheet(vm: TerminalViewModel, blockId: String, onDismiss: () -> Unit) {
    val c = Rax.colors
    val rex = vm.live?.rex ?: return
    val sheet = rememberRaxSheetState()
    val scope = rememberCoroutineScope()

    // The folder to show. An empty path is the folder of the pane's program.
    var wanted by remember { mutableStateOf("") }
    // The last folder that loaded. It stays while the next one loads, and goes when that one fails.
    var dir by remember { mutableStateOf<RemoteDir?>(null) }
    // The home folder of the pane's program, from the last folder that loaded.
    var home by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<FolderProblem?>(null) }
    // Retry loads the wanted folder again.
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(wanted, attempt) {
        loading = true
        problem = null
        while (true) {
            try {
                val listed = try {
                    rex.listDir(vm.sessionId, blockId, wanted)
                } catch (e: RexException) {
                    // Rex cannot always tell where the pane's program is.
                    if (wanted.isNotEmpty() || e.replyLost) throw e
                    rex.listDir(vm.sessionId, blockId, "~")
                }
                dir = listed
                home = listed.home
                break
            } catch (e: RexException) {
                dir = null
                problem = folderProblem(e)
                if (problem != FolderProblem.Offline) break
                // The folder loads again once the computer is back.
                loading = false
                rex.state.map { it.canCall(vm.sessionId) }.distinctUntilChanged().dropWhile { it }.first { it }
                loading = true
                problem = null
            }
        }
        loading = false
    }

    var closing by remember { mutableStateOf(false) }
    fun receive(path: String) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheet.hide()
            } catch (e: CancellationException) {
                // A drag stopped the sheet on its way out.
                closing = false
                throw e
            }
            onDismiss()
            vm.receive(path)
        }
    }

    RaxSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        val shown = dir
        Column(Modifier.fillMaxHeight().navigationBarsPadding().padding(bottom = 16.dp)) {
            // The folder that shows, or the one that did not load, which Retry loads again.
            val path = shown?.path ?: wanted.takeIf { it.startsWith('/') || '\\' in it }
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = Metrics.screenPadding + 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val parent = path?.let(::remoteParent)
                IconAction(R.drawable.ic_arrow_upward, stringResource(R.string.files_up), { parent?.let { wanted = it } }, enabled = parent != null)
                Text(
                    path?.let { displayPath(it, shown?.home ?: home) }.orEmpty(),
                    Modifier.weight(1f).padding(horizontal = 4.dp),
                    style = RaxType.headline,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), color = c.textSecondary, strokeWidth = 2.dp)
            }
            val retry = stringResource(R.string.link_retry)
            when (problem) {
                FolderProblem.Offline -> Note(stringResource(R.string.action_failed_offline), retry) { attempt++ }
                FolderProblem.PaneClosed -> Note(stringResource(R.string.terminal_closed))
                FolderProblem.Failed -> Note(stringResource(R.string.files_unreadable), retry) { attempt++ }
                null -> {}
            }
            when {
                problem != null || shown == null -> {}
                !shown.readable -> Note(stringResource(R.string.files_unreadable))
                shown.entries.isEmpty() -> Note(stringResource(R.string.files_empty))
                else -> {
                    val entries = remember(shown) {
                        shown.entries.sortedWith(compareBy<RemoteEntry>({ it.isFile }, { it.name.startsWith('.') }, { it.name.lowercase() }))
                    }
                    LazyColumn(
                        Modifier
                            .padding(horizontal = Metrics.screenPadding)
                            .padding(top = 8.dp)
                            .weight(1f, fill = false)
                            .clip(Metrics.groupShape)
                            .background(c.card),
                    ) {
                        itemsIndexed(entries, key = { _, e -> e.name }) { i, entry ->
                            if (i > 0) Hairline(Modifier.padding(start = 52.dp))
                            EntryRow(entry) {
                                val path = remoteChild(shown.path, entry.name)
                                if (entry.isFile) receive(path) else wanted = path
                            }
                        }
                    }
                    if (shown.truncated) Footnote(stringResource(R.string.files_truncated))
                }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: RemoteEntry, onClick: () -> Unit) {
    val c = Rax.colors
    RowBase(onClick) {
        RaxIcon(if (entry.isFile) R.drawable.ic_draft else R.drawable.ic_folder, null, tint = c.textSecondary, size = 22.dp)
        Text(
            entry.name,
            Modifier.weight(1f),
            style = RaxType.body,
            // Hidden files are there to pick, and stand back from the rest.
            color = if (entry.name.startsWith('.')) c.textSecondary else c.text,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        if (!entry.isFile) RaxIcon(R.drawable.ic_chevron_right, null, tint = c.textTertiary, size = 20.dp)
    }
}

/** A line in place of the folder's entries, with one [action] when the user can do something. */
@Composable
private fun Note(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val c = Rax.colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Metrics.screenPadding, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, style = RaxType.body, color = c.textSecondary, textAlign = TextAlign.Center)
        if (action != null) TextButton(onClick = onAction) { Text(action, color = c.link) }
    }
}

/** Why a folder did not load. */
internal enum class FolderProblem { Offline, PaneClosed, Failed }

internal fun folderProblem(e: RexException): FolderProblem = when {
    e.replyLost -> FolderProblem.Offline
    // A missing folder comes in the reply, so these name the pane or its session.
    e.code == "not_found" || e.code == "session_not_found" -> FolderProblem.PaneClosed
    else -> FolderProblem.Failed
}

/** [path], with `~` for [home], the home folder of the pane's program. */
private fun displayPath(path: String, home: String): String {
    val inHome = home.length > 1 && (path == home || path.startsWith("$home/") || path.startsWith("$home\\"))
    return if (inHome) "~" + path.removePrefix(home) else path
}
