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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.github.xchacha20_poly1305.libghostty.R

/**
 * Shows the prompts a [GhosttyTerminal] raises: unsafe pastes, clipboard reads and link menus. [confirmColor] is
 * for the buttons and menu items that act, and [dismissColor] for Cancel. A color left [Color.Unspecified] keeps
 * Material's default.
 */
@Composable
public fun GhosttyDialogs(
    state: GhosttyTerminalState,
    confirmColor: Color = Color.Unspecified,
    dismissColor: Color = Color.Unspecified,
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
            title = { Text(request.url) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.ghostty_open_link),
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                state.dialogRequest = null
                                request.openLink()
                            }
                            .padding(vertical = 12.dp),
                        color = confirmColor,
                    )
                    Text(
                        stringResource(R.string.ghostty_copy_link),
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                state.dialogRequest = null
                                request.copyUrl()
                            }
                            .padding(vertical = 12.dp),
                        color = confirmColor,
                    )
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
private fun DialogButton(label: String, color: Color, onClick: () -> Unit) {
    TextButton(onClick = onClick, colors = ButtonDefaults.textButtonColors(contentColor = color)) {
        Text(label)
    }
}
