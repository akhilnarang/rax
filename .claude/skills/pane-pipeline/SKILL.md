---
name: pane-pipeline
description: How an open pane goes from Rex's data stream to the screen and back. Covers TerminalViewModel threading, snapshot restore and its fallback, input, ownership timing, pane switching, and the loading, live, reconnecting and failed states. Use when working on the terminal screen or when a terminal is blank, stuck, shows the wrong pane, or fights the desktop over size.
---

# From data stream to screen

The chain is `TerminalStream` (`:rex`) → `OpenPane` → `GhosttyTerminalSession` (the
`:ghostty` emulator) → the `GhosttyTerminal` composable, which draws it. The key bar sends keys
through the composable's `GhosttyTerminalState`. One `TerminalViewModel` belongs to one terminal
screen and holds an `OpenPane` for each pane the screen has open (see "Switching panes"). A phone
shows one pane at a time and can switch panes. A wide screen shows every pane of the tab at once (see "A wide screen").

## Threads

- The stream is collected on `terminalThread`, a single-thread view of `Dispatchers.Default`.
  Snapshot decoding, creating the emulator and `feedOutput` all happen there, in stream order. Do
  not feed an emulator from any other thread.
- `_session` is swapped on the main thread, and the old session is closed after the swap. If the
  coroutine is cancelled before the swap, because the user picked another pane, the new session is
  closed instead, so no native emulator leaks.
- Ownership state (`PaneOwnership`) changes on the main thread only.
- OkHttp's reader thread stops reading the data socket while 16 MiB of output wait unread, so a
  terminal that falls far behind slows the socket down. That thread also reads the pongs that keep
  the socket open, so a smaller limit would let a slow restore close the socket.

## Starting a stream

1. `Event.Loading(bytes)` arrives while the start of the snapshot downloads. `StreamParser` keeps
   the snapshot only up to its READY record, which comes once the screens are in. A pane with long
   scrollback or Kitty images can send a hundred megabytes and more, nearly all of it after READY.
2. `Event.Started(snapshot)`: `GhosttyTerminalSession.restoreReady` decodes the part up to READY,
   and the emulator shows the screen. The rest of the snapshot follows in `Event.History` parts,
   which `feedHistory` adds as scrollback, newest first, up to `RESTORED_SCROLLBACK_BYTES` (16 MiB)
   in `OpenPane`. The parser never keeps those parts, so neither the heap nor native memory holds
   the whole snapshot. Meanwhile the pane is `PaneView.LoadingHistory`: live and taking keys, with
   "Loading scrollback…" and the size so far in a card at the top. The pane's output comes after
   the snapshot in the stream, so what the user types shows once the scrollback is in. The
   emulator must keep its width until then, because Ghostty drops history pages made for another
   width, and it does: its size changes only where the stream says, after the snapshot. A
   snapshot without READY before FINISH comes whole and goes to `restore`. A head larger than
   128 MiB, or a snapshot whose version Rax cannot read, is skipped to its end without being kept,
   and none of its bytes reach the emulator. `Started` then comes at its end, with no snapshot.
   `restoreReady` returns null when `:ghostty` cannot read Rex's snapshot format (see
   `terminal-rendering`). Rax then asks Rex for the pane's `size` and for the screen as escape
   sequences: the pane's `format` method with `format: vt` and the `extra_*` flags except the
   palette, which comes from the phone's theme.
   A long screen comes in parts, read with `blob_read`. Rax reads the size again after the
   screen, and reads the screen again if the pane was resized in between. Rax makes the emulator
   at Rex's size, so the rows and the cursor land where they were, and feeds it the screen before
   it shows. Output that arrived before Rex drew the screen is already in it, so Rax drops it.
   The size call times a round trip, and Rex's drawing reaches the phone's clock about one round
   trip after the `format` call goes out. The reply itself comes later when the screen is long.
   A read whose answer was lost, or that came before a new connection attached the session, goes
   out again once Rex takes calls. If Rex refuses to send the screen, the status becomes `Failed`
   and the stream ends, so the pane shows "Couldn't open this pane" with Retry, and not a blank
   emulator. The same happens for a grid larger than 2048 columns or 1024 rows, or a screen larger
   than 128 MiB, so a faulty server cannot make the phone hold a huge emulator. A size larger than
   that grid in the stream (`Event.Resize`) is ignored.
3. Status becomes Live. Every later `Started` (a stream that could not resume) builds a new
   emulator from the new snapshot.

## Input and size

- Typing waits up to 15 s for the connection. Input that waited longer, or that Rex refused, is
  dropped, and Rax says so in a toast. A write whose answer was lost can have reached the pane,
  so it does not count as dropped.
- The emulator's transport sends typing through `PaneInput.send`. Rax makes its emulators with
  `repliesToProgram = false`, so they send only what the user types: Rex's own terminal answers
  terminal queries, and it sends the size (mode 2048) and colour scheme (mode 2031) reports
  itself. The phone sends no focus reports, and it denies clipboard reads without asking.
- A pane has one size, which Rex applies at one point of the pane's output and reports there in the
  data stream (`Event.Resize`, see `rex-protocol`). The emulator has that size and no other: Rax
  makes it at the size the snapshot has, and changes it with `resizeFromTransport` where the stream
  says, whoever gave the pane the size. Output laid out for one size and drawn at another leaves
  rows of the old layout on screen, which a program that redraws in place never clears.
- The view's size is a wish. `GhosttyTerminalSession` is made with `sizeFromTransport`, so a size
  from the view goes to the transport only (`sendResize`). Rax sends it to Rex, and if the pane is
  visible and not owned elsewhere, it asks to own the pane. The view also sizes each session that
  attaches to it, so a new emulator tells Rex the phone's size even when the grid stays the same.
  While the emulator's grid differs from the view's, as when another device owns the pane, the
  view draws the emulator's grid.
- The keyboard, with the key bar or the text box above it, covers the bottom of the terminal and
  changes no size, so the program sees no resize and does not redraw when the keyboard opens or
  closes. More keys covers it the same way. `TerminalScreen` keeps the dock's space under the bar
  and gives the terminal the covered height as `contentPadding`. In `SCROLL_UNDER` mode the rows
  move up until the last row with content is above the padding, but no further than keeps the
  visible cursor in sight. In a short window, while the keyboard is open, the whole screen first
  moves up by the top bar's height. The key bar and the moved rows come only while the keyboard
  types into the terminal, that is while the terminal has focus and its window does too. A
  dialog's text field, such as rename's, takes the window's focus.
- The last grid a phone sent to Rex is kept for the whole process, with what it was worked out
  for (`GridKey`): the window's size, the screen's density and font scale, and the terminal font
  and its size. While those are the same, a new emulator sends that grid as its wish before it
  shows, and stays hidden until the stream gives it that size, or for one second
  (`SIZE_WAIT_MS`). So a pane opens at the phone's size with the rows where Rex has them, the
  screen before stays until then after a reconnect, and rewrapping a long scrollback happens off
  the main thread, also for the first pane a screen opens. After a rotation, a font change or a
  new window size, the emulator shows at Rex's size and the view sends the phone's, so the program
  does not get an old size first. The screen sets the key with `SideEffect`, before the layout
  where the terminal works out its grid. On a wide screen each pane has its own size.
- Rax sends the active terminal colours and whether the theme is light or dark with `set_theme`
  when a pane opens, on each new data connection, and when the theme changes. Like the size, Rex
  applies them while the phone owns the pane, and answers programs that ask for the background
  colour or the colour scheme with them. Programs such as Codex and Neovim ask once at start, so
  one started before the phone owned the pane keeps the colours it got then.

## Ownership timing

- `PaneOwnership.want(blockId)` adds a pane the phone should own and starts its loop in the app scope,
  once. The loop runs until the phone owns the wanted panes and no others: it releases first, then takes, waiting up to 90 s each
  time for a connection that has attached the session (`HostState.canCall`). It runs in the app scope so a release still goes out after the screen
  is gone. A take or release whose answer was lost (the connection dropped, or Rex did not answer
  in time) goes out again, because Rex may or may not have run it.
- The view revision is read before a take. A later view where the pane's `owner` is another client
  means another device took it, and the pane shows `ElsewhereOwned`. That is a flag apart from the
  stream status, so a reconnecting stream does not clear it. Only Use here or another pane does.
- A control connection that comes back as a new client owns no panes, so Rax forgets the panes it
  owned and takes each again when its new stream starts.
- On `ON_START` the screen calls `onVisible` (take, if Live), and on `ON_STOP` it calls `onHidden`
  (release). A stream that resumes takes the pane again if the screen is visible. After 30 s out of
  sight, the stream ends, so the phone does not download output nobody sees. `onVisible` starts it
  again, and the last screen shows as Reconnecting until the
  new snapshot arrives. A pane the screen opens while it is out of sight, such as one the wide
  layout gains from a split on the desktop, or the next pane after the shown one closed, opens its
  stream only when the screen shows. `onCleared`
  releases, cancels the stream (which closes the socket with 1000), and closes the emulator.
- `show`, `onVisible`, `onHidden` and `onCleared` tell `AppGraph.panesOnScreen` which panes the user
  sees, or that there is none, so the alerts can skip those panes. A screen that leaves after the
  next screen has shown its panes does not clear them.
- Retry on the same pane keeps it owned, so its size does not go to the desktop and back. Keys that
  the old `PaneInput` still has, such as the rest of a paste, go out before keys typed after it.

## What the terminal area shows

`PaneView` is derived from the stream status, whether a screen exists, the host's `Link` (the same
`hostLink` function Home uses), the snapshot bytes so far, and a stall timer. The rule is that the
area is never blank without a reason on screen:

- A host problem comes first: `Failed` with Home's message, such as "Can't reach Rex at this
  address", and Retry when retrying can help. A Tailscale sign-in or local network permission
  problem gets Home's message with Sign in or Allow.
- The host is still connecting: `Loading` ("Connecting to <host>…"), or `Reconnecting` over the
  last screen if there is one.
- The host is online: `Live` once the stream has started. With no screen yet it shows `Loading`,
  with the size so far once it passes 512 KB. `PaneView.Loading` holds that size as the text the
  screen shows, so the view changes only when the text does, and not with each message of the
  snapshot. With a screen it shows `Reconnecting`.
- If nothing arrives for 20 s while the host is online, the state is `Failed` ("Couldn't open this
  pane" or "Lost the connection to this pane") with Retry. The 20 s start when a live
  stream drops, and time spent waiting for the host itself does not count. The stream keeps
  trying underneath and turns Live by itself if it recovers.
- Retry reconnects the host (and starts the tailnet node for tailnet hosts) and restarts each
  stream that is not live.
- `ElsewhereOwned`, `Closed` and `Unavailable` are messages with one action: Use here, Back, Back.
- Over the last screen, a message is a card at the top, and the screen under it still scrolls and
  selects. The emulator's input goes nowhere until the view is `Live` or `Reconnecting` again, so
  a tap or a scroll in a program that reads the mouse does not reach the pane.

The screen also shows `Loading` while the terminal font loads, because a session can be ready
before its font.

`Loading` shows its spinner and text only after 400 ms, so a pane that opens quickly, as a pane
switch usually does, shows a blank terminal for a moment and no spinner that flashes by.

## Switching panes

A screen keeps up to 4 panes open (`openPanes`): the ones it shows, then the panes shown last. A
pane that is open but not shown keeps its emulator and its live stream, so switching back to it
shows it at once, with no new snapshot, as Rex.app's own windows do. Only the shown panes take a
snapshot, so the pane the user looks at gets the bandwidth. The stream of a pane that is not shown
resumes after a dropped connection, but it ends when it still loads its screen or scrollback, or
when Rex cannot resume it (`TerminalStream.Event.Stopped`). The pane then keeps its last screen, and
a new stream opens when it shows. Only the shown panes count for the alerts. A pane the user switched
away from stays owned for 5 s (`PaneOwnership.releaseSoon`), and is released then: a release and a
take each change its columns, and its emulator rewraps the whole scrollback each time, so a quick
switch back changes no size. Screens that leave or go out of sight release at once. A pane that is
not shown and was released keeps Rex's size until it shows and the view sends the phone's. A new
snapshot is also needed after the screen closes, and after it was out of sight for 30 s, when every
open pane's stream ends.

The terminal area draws only the shown pane, so the old pane's screen never shows while the new
one loads. When the shown pane closes (status `Closed`), the ViewModel moves to
another pane of the tab, or to another tab. It picks from the view it has, without the closed
pane, because the view can still list that pane for a moment.

A tab picked in the top bar's menu, or opened without a pane, shows the pane that `tabPane` in
`HomeMapping.kt` picks: the pane that waits, if one does, else the tab's main pane. Home's rows use
the same rule.

Split and New tab run through `openPane`, one at a time. A spinner takes the place of the actions
menu until Rex answers, and the screen then shows the new pane.

A notification for a pane of a session that has a screen already switches that screen to the
pane, so it keeps its emulator, and brings it back on top if another screen covers it. Any other
notification opens the pane on top of the screen that is open, so Back returns to that screen as
it was. On a wide screen, Home's list shows next to it.

## A wide screen

In a window at least 600dp wide and 480dp tall, `WideTerminalScreen` shows every terminal pane of
the tab at once. `tabPanes` and `tabBoxes` in `PaneLayout.kt` turn the tab's view into a box per
pane: the tiled layout, then the floating layers at their bounds, without minimized ones. A zoomed
pane of the tiled layer fills it, and a zoomed floating pane shows alone, as in Rex's windows.

- The ViewModel opens an `OpenPane` for each pane of the layout, and keeps panes shown before open
  only up to the limit of 4. Each has its own stream, emulator and size, and the phone owns the shown ones.
- The pane touched last gets the keys (`focus`). When that pane leaves the layout but stays in the
  tab, as while another pane is zoomed, the keys go to a pane that shows. A pane the tab does not
  list yet, such as one a split made a moment ago, opens without a place (`TabPanes.unplaced`), and
  the tab's other panes stay open as they are until the layout has it, which is about one round
  trip later, because `RexHost` reads the view after `session_view_changed`. So a split does not
  close and reopen the other panes, which would release them to the desktop and take them back.
  A pane of a tab the screen has no layout for yet, such as a new tab, shows alone.
- The key bar comes only with the keyboard. Each pane's rows move up under the keyboard as on a
  phone. While the keyboard covers the pane that gets the keys, all panes move up until that pane
  is clear of it or reaches the top.

## `:ghostty` rules

- A session can be shown by one `GhosttyTerminal` at a time. Attaching it to a second one throws
  "session is already attached to another host".
- `close()` frees the native terminal later, on the main thread, after a rewrap under way.
- When the terminal gets another column count, the scrollback rewraps on a background thread.
  Until it is done, the view keeps its last frame. Keys, pastes, mouse reports, scrolls and copies
  wait in a queue and go in order once it is done, and the main thread stays free. A long press
  or a selection drag meanwhile does nothing, since the cells of the last frame move.
  `withTerminal` and the calls that return the terminal's text still wait.
- A session made with `sizeFromTransport` gives its view no new frame for up to half a second
  after it attaches, until its terminal has the view's grid, from the start or from the
  transport, so a frame at another size does not flash.
- `TerminalPreview` in the settings makes its own sessions, apart from any pane.
