package io.github.xchacha20_poly1305.libghostty.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.github.xchacha20_poly1305.libghostty.R

/** An entry the app adds to the link menu, between Open link and Copy link, for the links [appliesTo] accepts. */
public class GhosttyLinkAction(
    public val label: String,
    public val appliesTo: (url: String) -> Boolean = { true },
    public val onClick: (url: String) -> Unit,
)

/**
 * Shows the prompts a [GhosttyTerminal] raises: unsafe pastes, clipboard reads and link menus. [confirmColor] is
 * for the buttons and menu items that act, and [dismissColor] for Cancel. A color left [Color.Unspecified] keeps
 * Material's default. [linkActions] are the app's own entries of the link menu.
 */
@Composable
public fun GhosttyDialogs(
    state: GhosttyTerminalState,
    confirmColor: Color = Color.Unspecified,
    dismissColor: Color = Color.Unspecified,
    linkActions: List<GhosttyLinkAction> = emptyList(),
) {
    val request = state.dialogRequest ?: return
    when (request) {
        is GhosttyTerminalState.DialogRequest.UnsafePaste -> AlertDialog(
            onDismissRequest = { state.dialogRequest = null },
            title = { Text(stringResource(R.string.ghostty_paste_unsafe_title)) },
            text = { Text(stringResource(R.string.ghostty_paste_unsafe_message)) },
            confirmButton = {
                DialogButton(stringResource(R.string.ghostty_paste), confirmColor) {
                    state.dialogRequest = null
                    request.paste()
                }
            },
            dismissButton = {
                DialogButton(stringResource(R.string.ghostty_cancel), dismissColor) { state.dialogRequest = null }
            },
        )

        is GhosttyTerminalState.DialogRequest.ClipboardRead -> AlertDialog(
            onDismissRequest = {
                state.dialogRequest = null
                request.respond(false)
            },
            title = { Text(stringResource(R.string.ghostty_clipboard_read_title)) },
            text = { Text(stringResource(R.string.ghostty_clipboard_read_message)) },
            confirmButton = {
                DialogButton(stringResource(R.string.ghostty_clipboard_read_allow), confirmColor) {
                    state.dialogRequest = null
                    request.respond(true)
                }
            },
            dismissButton = {
                DialogButton(stringResource(R.string.ghostty_cancel), dismissColor) {
                    state.dialogRequest = null
                    request.respond(false)
                }
            },
        )

        is GhosttyTerminalState.DialogRequest.LinkMenu -> AlertDialog(
            onDismissRequest = { state.dialogRequest = null },
            title = { Text(request.url, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    LinkMenuItem(stringResource(R.string.ghostty_open_link), confirmColor) {
                        state.dialogRequest = null
                        request.openLink()
                    }
                    linkActions.forEach { action ->
                        if (action.appliesTo(request.url)) {
                            LinkMenuItem(action.label, confirmColor) {
                                state.dialogRequest = null
                                action.onClick(request.url)
                            }
                        }
                    }
                    LinkMenuItem(stringResource(R.string.ghostty_copy_link), confirmColor) {
                        state.dialogRequest = null
                        request.copyUrl()
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                DialogButton(stringResource(R.string.ghostty_cancel), dismissColor) { state.dialogRequest = null }
            },
        )
    }
}

@Composable
private fun LinkMenuItem(label: String, color: Color, onClick: () -> Unit) {
    Text(label, Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp), color = color)
}

@Composable
private fun DialogButton(label: String, color: Color, onClick: () -> Unit) {
    TextButton(onClick = onClick, colors = ButtonDefaults.textButtonColors(contentColor = color)) {
        Text(label)
    }
}
