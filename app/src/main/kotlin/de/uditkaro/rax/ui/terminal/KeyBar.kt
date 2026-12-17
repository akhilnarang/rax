package de.uditkaro.rax.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import de.uditkaro.rax.R
import de.uditkaro.rax.theme.Rax
import de.uditkaro.rax.theme.RaxType
import de.uditkaro.rax.ui.components.RaxIcon
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyExtraKeysState.StickyState
import io.github.xchacha20_poly1305.libghostty.compose.GhosttyTerminalState
import io.github.xchacha20_poly1305.libghostty.compose.rememberGhosttyExtraKeysState

/**
 * A tap on Ctrl or Alt applies it to the next key, and a double tap keeps it on. Arrows repeat
 * while held. Holding Tab sends Shift+Tab. Ctrl and Alt apply only while the bar shows, and turn
 * off when it goes.
 */
@Composable
fun KeyBar(terminal: GhosttyTerminalState, enabled: Boolean, onHideKeyboard: () -> Unit, modifier: Modifier = Modifier) {
    val c = Rax.colors
    val extraKeys = rememberGhosttyExtraKeysState()
    DisposableEffect(terminal, extraKeys) {
        terminal.stickyModifiers = extraKeys
        onDispose { if (terminal.stickyModifiers === extraKeys) terminal.stickyModifiers = null }
    }
    val ctrl by extraKeys.ctrl.collectAsState()
    val alt by extraKeys.alt.collectAsState()
    // Each key's touch area reaches 48 dp tall and into the gaps around it, so the bar keeps its look and a tap
    // between two keys goes to one of them. The bar's padding is smaller by what the touch areas add.
    Row(
        modifier.fillMaxWidth().background(c.sheet).padding(start = EDGE - KEY_GAP / 2, end = EDGE - TOUCH_INSET, top = EDGE - TOUCH_INSET, bottom = EDGE - TOUCH_INSET),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The keys share the width, so all of them fit on a narrow phone.
        BoxWithConstraints(Modifier.weight(1f)) {
            val caps = capStyle(listOfNotNull(TermKey.Esc.cap, "ctrl", "alt", TermKey.Tab.cap), maxWidth, keysPerRow = 8, KEY_HEIGHT)
            val touch = PaddingValues(horizontal = KEY_GAP / 2, vertical = TOUCH_INSET)
            Row {
                val key = Modifier.weight(1f)
                Key(TermKey.Esc.cap, key, label = stringResource(R.string.key_esc), enabled = enabled, padding = CAP_PADDING, touch = touch, capStyle = caps, onTap = { terminal.press(TermKey.Esc) })
                Key("ctrl", key, label = stringResource(R.string.key_ctrl), state = ctrl, enabled = enabled, padding = CAP_PADDING, touch = touch, capStyle = caps, onTap = { extraKeys.toggleCtrl() })
                Key("alt", key, label = stringResource(R.string.key_alt), state = alt, enabled = enabled, padding = CAP_PADDING, touch = touch, capStyle = caps, onTap = { extraKeys.toggleAlt() })
                Key(
                    TermKey.Tab.cap, key, label = stringResource(R.string.key_tab), enabled = enabled, padding = CAP_PADDING, touch = touch, capStyle = caps,
                    onHold = { terminal.press(TermKey.ShiftTab) }, onTap = { terminal.press(TermKey.Tab) },
                )
                for (arrow in listOf(TermKey.Left, TermKey.Up, TermKey.Down, TermKey.Right)) {
                    Key(
                        modifier = key, icon = arrow.icon, label = stringResource(arrow.description), repeat = true, enabled = enabled, padding = CAP_PADDING,
                        touch = touch, onTap = { terminal.press(arrow) },
                    )
                }
            }
        }
        Key(icon = R.drawable.ic_keyboard_hide, label = stringResource(R.string.key_hide_keyboard), onTap = onHideKeyboard, plain = true, touch = PaddingValues(TOUCH_INSET))
    }
}

/**
 * One key. [onHold] fires instead of [onTap] after a long press. With [repeat], [onTap] fires on
 * the press and repeats while the key is held, the way a hardware key does. The key is drawn [height] tall, and
 * [width] wide or at least 44 dp, and [touch] is room around it that takes its touches too. [modifier] applies to
 * the key with that room.
 */
@Composable
fun Key(
    text: String? = null,
    modifier: Modifier = Modifier,
    icon: Int? = null,
    label: String? = text,
    state: StickyState = StickyState.INACTIVE,
    repeat: Boolean = false,
    plain: Boolean = false,
    accent: Boolean = false,
    enabled: Boolean = true,
    width: Dp? = null,
    height: Dp = KEY_HEIGHT,
    padding: Dp = 12.dp,
    touch: PaddingValues = PaddingValues(0.dp),
    capStyle: TextStyle = RaxType.subhead,
    onHold: (() -> Unit)? = null,
    onTap: () -> Unit,
) {
    val c = Rax.colors
    val haptics = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val filled = accent || state != StickyState.INACTIVE
    val background = when {
        accent || state == StickyState.LOCKED -> c.accent
        state == StickyState.ARMED -> c.accentContainer
        pressed -> c.control
        plain -> Color.Transparent
        else -> c.card
    }.let {
        when {
            filled && !enabled -> it.copy(alpha = it.alpha * 0.38f)
            filled && pressed -> it.copy(alpha = it.alpha * 0.7f)
            else -> it
        }
    }
    val content = when {
        accent || state == StickyState.LOCKED -> c.onAccent
        state == StickyState.ARMED -> c.onAccentContainer
        else -> c.text
    }.let { if (enabled) it else it.copy(alpha = 0.38f) }
    val armed = stringResource(R.string.key_armed)
    val locked = stringResource(R.string.key_locked)
    Box(
        modifier
            .semantics {
                role = Role.Button
                label?.let { contentDescription = it }
                when (state) {
                    StickyState.ARMED -> stateDescription = armed
                    StickyState.LOCKED -> stateDescription = locked
                    StickyState.INACTIVE -> Unit
                }
                if (enabled) onClick { tap(); true } else disabled()
            }
            .then(if (enabled) Modifier.pointerInput(repeat) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    // The key can turn off under the finger, which ends this gesture early.
                    try {
                        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                        val h = hold
                        if (repeat && h == null) {
                            tap()
                            var wait = LONG_PRESS_MS
                            while (withTimeoutOrNull(wait) { waitForRelease() } == null) {
                                tap()
                                wait = REPEAT_MS
                            }
                        } else {
                            val first = withTimeoutOrNull(LONG_PRESS_MS) { waitForRelease() }
                            when {
                                first == Release.Up -> tap()
                                first == Release.Cancelled -> Unit
                                h != null -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    h()
                                    waitForRelease()
                                }
                                else -> if (waitForRelease() == Release.Up) tap()
                            }
                        }
                    } finally {
                        pressed = false
                    }
                }
            } else Modifier)
            .padding(touch)
            .height(height)
            .then(if (width != null) Modifier.width(width) else Modifier.widthIn(min = 44.dp))
            .clip(if (accent) CircleShape else RoundedCornerShape(10.dp))
            .background(background)
            .padding(horizontal = padding),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            RaxIcon(icon, null, tint = content, size = 22.dp)
        } else if (text != null) {
            Text(text, style = capStyle, color = content, maxLines = 1, softWrap = false)
        }
    }
}

private enum class Release { Up, Cancelled }

private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.waitForRelease(): Release =
    if (waitForUpOrCancellation() != null) Release.Up else Release.Cancelled

private const val LONG_PRESS_MS = 420L
private const val REPEAT_MS = 60L

private val KEY_HEIGHT = 40.dp
private val KEY_GAP = 4.dp

/** Between a bar of keys and the keys drawn at its edges. */
private val EDGE = 6.dp

/** How far the touch area of a key [KEY_HEIGHT] tall reaches above and below it, to make it 48 dp. */
private val TOUCH_INSET = 4.dp

/** The room at each side of a cap on a key that shares a bar's width. */
private val CAP_PADDING = 4.dp

/**
 * The style for the caps of one bar: the usual one at the largest size, up to its own, at which each of
 * [caps] fits its key, where [keysPerRow] keys of [keyHeight] share [rowWidth], each with half of [KEY_GAP] on each
 * side. A large font size setting makes the caps grow until the widest fills its key, and all of them stay one size.
 */
@Composable
private fun capStyle(caps: List<String>, rowWidth: Dp, keysPerRow: Int, keyHeight: Dp): TextStyle {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val keyWidth = rowWidth / keysPerRow - KEY_GAP - CAP_PADDING * 2
    return remember(caps, keyWidth, keyHeight, density, measurer) {
        val width = with(density) { keyWidth.toPx() }
        val height = with(density) { keyHeight.toPx() }
        var style = RaxType.subhead
        // Glyphs do not scale exactly with the size, so a scaled style is measured again.
        repeat(3) {
            val sizes = caps.map { measurer.measure(it, style, softWrap = false, maxLines = 1).size }
            val fit = minOf(width / sizes.maxOf { it.width }, height / sizes.maxOf { it.height })
            if (fit >= 1f) return@remember style
            style = style.copy(fontSize = style.fontSize * fit, lineHeight = style.lineHeight * fit)
        }
        style
    }
}

/** The keys a pane needs most without the keyboard: answering a prompt, moving through a menu. */
@Composable
fun Dock(
    terminal: GhosttyTerminalState,
    enabled: Boolean,
    onKeyboard: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Rax.colors
    // The keys' touch areas reach into the gaps between them.
    val touch = PaddingValues(horizontal = KEY_GAP / 2)
    Row(
        modifier
            .clip(RoundedCornerShape(30.dp))
            .background(c.card)
            .padding(horizontal = EDGE - KEY_GAP / 2, vertical = EDGE),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Key(icon = R.drawable.ic_keyboard, label = stringResource(R.string.key_show_keyboard), plain = true, enabled = enabled, height = 48.dp, touch = touch, onTap = onKeyboard)
        Key(TermKey.Esc.cap, label = stringResource(R.string.key_esc), plain = true, enabled = enabled, height = 48.dp, touch = touch, onTap = { terminal.press(TermKey.Esc) })
        Key(icon = R.drawable.ic_keyboard_arrow_up, label = stringResource(R.string.key_up), plain = true, repeat = true, enabled = enabled, height = 48.dp, touch = touch, onTap = { terminal.press(TermKey.Up) })
        Key(icon = R.drawable.ic_keyboard_arrow_down, label = stringResource(R.string.key_down), plain = true, repeat = true, enabled = enabled, height = 48.dp, touch = touch, onTap = { terminal.press(TermKey.Down) })
        Key(
            icon = R.drawable.ic_keyboard_return,
            label = stringResource(R.string.key_enter),
            accent = true,
            enabled = enabled,
            width = 48.dp,
            height = 48.dp,
            touch = touch,
            onTap = { terminal.press(TermKey.Enter) },
        )
        Key(icon = R.drawable.ic_keyboard_command_key, label = stringResource(R.string.key_more), plain = true, enabled = enabled, height = 48.dp, touch = touch, onTap = onMore)
    }
}

/**
 * The keys that do not fit on the dock, in its place until [onClose]. It covers the bottom of the
 * terminal the way the keyboard does, without a dim, and the rows move up so the last line and the
 * cursor stay in sight. Paste closes it, and the other keys leave it open.
 */
@Composable
fun MoreKeys(terminal: GhosttyTerminalState, enabled: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val c = Rax.colors
    // As in the key bar, each key's touch area reaches into the gaps around it.
    Row(
        modifier.fillMaxWidth().background(c.sheet).padding(start = EDGE - KEY_GAP / 2, end = EDGE - TOUCH_INSET, top = EDGE - KEY_GAP / 2, bottom = EDGE - KEY_GAP / 2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Seven keys a row, related keys next to each other: Tab and the Ctrl keys, then moving along the line and
        // the page, and paste.
        val first = listOf(TermKey.Tab, TermKey.ShiftTab, TermKey.CtrlC, TermKey.CtrlD, TermKey.CtrlZ, TermKey.CtrlL, TermKey.CtrlR)
        val second = listOf(TermKey.Left, TermKey.Right, TermKey.Home, TermKey.End, TermKey.PageUp, TermKey.PageDown)
        val paste = stringResource(R.string.key_paste)
        BoxWithConstraints(Modifier.weight(1f)) {
            val height = 48.dp
            val caps = capStyle((first + second).mapNotNull { it.cap } + paste, maxWidth, keysPerRow = first.size, height)
            val touch = PaddingValues(KEY_GAP / 2)
            val keyOf: @Composable RowScope.(TermKey) -> Unit = { key ->
                Key(
                    text = key.cap,
                    modifier = Modifier.weight(1f),
                    icon = key.icon,
                    label = stringResource(key.description),
                    repeat = key == TermKey.Left || key == TermKey.Right,
                    enabled = enabled,
                    height = height,
                    padding = CAP_PADDING,
                    touch = touch,
                    capStyle = caps,
                    onTap = { terminal.press(key) },
                )
            }
            Column {
                Row { for (k in first) keyOf(k) }
                Row {
                    for (k in second) keyOf(k)
                    Key(paste, Modifier.weight(1f), enabled = enabled, height = height, padding = CAP_PADDING, touch = touch, capStyle = caps, onTap = {
                        onClose()
                        terminal.paste()
                    })
                }
            }
        }
        Key(icon = R.drawable.ic_close, label = stringResource(R.string.more_keys_close), plain = true, touch = PaddingValues(TOUCH_INSET), onTap = onClose)
    }
}
