# :ghostty

The terminal emulator and its Compose UI. It is
[libghostty-cmp](https://github.com/xchacha20-poly1305/libghostty-cmp) 0.4.1 (commit `26749f1`,
MIT, see `LICENSE`), Kotlin bindings for Ghostty's libghostty-vt, with these changes:

- Android only, in one module. The core and Compose libraries are merged, the desktop and web
  targets are removed, the `expect`/`actual` pairs are plain Android code, and the strings are
  Android resources in English.
- `GhosttyTerminalSession.restore` restores a session from a GHOSTSNP snapshot with Ghostty's
  `snapshot.Decoder` (`Session.restore` in `native/src/Session.zig`). `restoreReady` takes the
  snapshot up to its READY record, so the screen shows before the scrollback, and `feedHistory`
  adds the scrollback as it arrives, one history page at a time. The snapshot comes in parts and
  is joined in native memory, never in one Java array. `Options.restoredScrollbackBytes` replaces
  the snapshot's scrollback limit, and the newest history stays.
- The scrollback is kept compressed. Each write runs one step of Ghostty's incremental
  compression while the terminal reports work for it (`Session.compressHistory`), because the
  bridge has no idle timer like Ghostty's renderer.
- `GhosttyTerminalState.sendKey` takes modifiers and the key's text, for keys such as Shift+Tab
  and Ctrl+C.
- `GhosttyTerminalState.onReceiveContent` takes the files the keyboard inserts (images, GIFs,
  stickers) and the file that Paste finds on the clipboard (`GhosttyClipboard.getFile`).
- In `GhosttyContentPaddingMode.SCROLL_UNDER`, the rows move up no further than keeps the visible
  cursor in sight, and a new `contentPadding` applies in the frame it changes in.
- Each terminal update is drawn in the display frame that reads it. Before the first update the
  terminal draws nothing, so the app's background shows.
- A resize from `GhosttyTerminal` that changes the column count rewraps the scrollback on a
  background thread (`GhosttyTerminalSession.resizeInBackground`). The last frame stays on screen
  until it is done, and the transport gets the size after the terminal has it.
- While a rewrap holds the terminal, keys, pastes, mouse reports, scrolls and copies wait in a
  queue (`GhosttyTerminalSession.withTerminalInOrder`) and run in order once it is done, so the
  main thread stays free. A long press or a selection drag on the last frame does nothing, since
  its cells move. Pointer input reads the mouse and alternate screen modes from the last frame.
- With `GhosttyTerminalSession.Options.sizeFromTransport`, the program's side decides the
  terminal's size, as when another program sizes the same terminal. A size from `GhosttyTerminal`
  then goes to the transport only, and the terminal changes size through
  `GhosttyTerminalSession.resizeFromTransport`, which the transport's owner calls at the point of
  the output where the size applies.
- `GhosttyJumpToBottomButton` shows while `GhosttyTerminalState.followsBottom` is false, also
  after a small scroll that only moves the newest rows back under the bottom padding.
- A touch scroll or fling through the scrollback follows the finger by pixels: the viewport moves
  by whole rows, and the grid's layer by the rest. The render state also has the row above and the
  row below the viewport, when they exist (Ghostty's overscan, `native/src/snapshot.zig`), so the
  rows that come into view at the edges are drawn, and a long press on a row that shows in part
  selects that row. A scroll that goes to the program, on the alternate screen or with mouse
  reporting, still moves by whole rows.
- Pinch zoom scales the drawing with the distance between the fingers, within
  `GhosttyTerminalState.fontSizeRangeSp`, and sets the nearest whole sp size when they lift.
- While the finger of a selection drag (a long press, a selection handle, or a mouse) is in the
  band along the top or bottom edge, the terminal scrolls by itself each frame, faster the deeper
  in the band the finger is.
- `GhosttyTerminalState.pasteText` takes `onPasted`, which runs once the paste went out,
  `focusTerminal` is public, and `GhosttyDialogs` takes the colours of its buttons.
- Text a keyboard commits that is longer than one character and holds a C0 control character or
  DEL, such as a clip it inserts, goes through the paste path like Paste does.
- `GhosttyTerminal.encodePaste` takes `fromClipboard`, which only Paste sets. A program that set
  mode 5522 gets a Kitty paste event only for such a paste, and only from a session that answers
  clipboard reads (`repliesToProgram`). Other pastes send the text.
- Paste reads a text file on the clipboard on a background thread, up to 1 MiB
  (`GhosttyClipboard.readTextFile`).
- Kitty images load on a background thread (`KittyImageCache`). An image that the frame places is
  not evicted for another one, and one that does not fit next to the other placed ones is not
  drawn.
- The grid's layer draws again only when the grid changes (`GhosttyRenderState.gridChanged`). A
  move or blink of the cursor draws only the overlay.
- The bell vibrates at most once in 300 ms, and only while the terminal's lifecycle is started.
- `build-native.sh` builds the native part, in place of the upstream Gradle plugin, for arm64-v8a
  and x86_64 at API level 29, with `ReleaseFast`.
- The unit tests run on the JVM against a build of the JNI library for the computer that runs
  them.

## Build

The build needs Zig at `minimum_zig_version` in `native/build.zig.zon`. Gradle runs
`build-native.sh` in these tasks:

- `ghosttySource` checks out Ghostty at the commit in `GHOSTTY_COMMIT` into
  `build/ghostty-source` and applies `patches/*.patch`.
- `ghosttyJni` builds `libghostty_jni.so` for the app, and `ghosttyKotlin` generates `GhosttyKey`
  and `GhosttyMods` from Ghostty's input types.
- `ghosttyHostJni` builds the library for the unit tests.

## Update Ghostty

1. Put the new commit in `GHOSTTY_COMMIT` and make sure that the patches still apply.
2. Run `./gradlew :ghostty:testDebugUnitTest`. `GhosttySnapshotTest` restores
   `src/test/resources/rex-snapshot.ghostsnp` and `rex-snapshot-history.ghostsnp`, snapshots that
   Rex sent. The second has four history pages, so it restores in steps.
3. When Rex's libghostty changes (`docs/rex-schema/deps.txt`), capture new snapshots: run
   `src/test/resources/rex-snapshot.sh` and `rex-snapshot-history.sh` in sessions on the isolated
   server, save each pane's stream with `tools/rex-probe/stream.py`, and keep the bytes up to the
   end that `tools/rex-probe/ghostsnp.py` prints.

## Take upstream changes

Upstream's `library/src/{commonMain,androidMain}` and `library-compose/src/{commonMain,androidMain}`
are `src/main/kotlin` here, `native` is `native`, and `patches/ghostty` is `patches`.
