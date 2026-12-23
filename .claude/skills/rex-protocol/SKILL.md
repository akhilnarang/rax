---
name: rex-protocol
description: How Rax talks to a Rex server. Covers the control and data WebSockets, API revisions, the event-driven state store, reconnect and resume, the data handshake and its reject reasons, pane ownership, hosts reached through SSH, QR pairing, and what to do when Rex updates. Use when changing the :rex module, debugging connection or stream problems, or adapting Rax to a new Rex release.
---

# Rex protocol, as Rax uses it

`docs/rex-protocol.md` is the full reference: every message, field and close code, captured from
Rex itself, with worked examples. `docs/rex-schema/` is a copy of what Rex reports about its own
API. This skill covers the decisions Rax makes on top of that, and the traps found the hard way.

## Two kinds of connection

- **Control**: one WebSocket per host on `/api/control`, subprotocol `rex.control.v1`, JSON text.
  The client sends `hello` (API revisions, client kind, name, version and label, and the reconnect
  token if it has one). The server answers `welcome` with the client ID, a new reconnect token, the
  negotiated revision and limits. Requests are `{type: request, id, method, payload}` and get
  `{type: response, id, payload | error, seq}`. Events are `{type: event, seq, payload: {type,
  payload}}`.
- **Data**: one binary WebSocket per open pane on `/api/data`, subprotocol `rex.data.terminal.v1`.
  It needs a ticket from `data.connect` on the control connection. A ticket is single use, valid
  60 s, and only for the same user.

A pane's own methods (`write`, `resize`, `title`, `pwd`, `process`, `program_status`, `format`) are
called as `<creator>.<method>`, where the creator is `com.superlogical.terminal`. Use
`RexClient.callBlock`.

## API revisions

`RexClient` sends `API_REVISION` and `API_MIN_REVISION`. If the server shares no revision with
Rax, it closes with 1008 and a reason that ends in "update the server" or "update the client".
Rax maps that to `Problem.Incompatible`, stops retrying until something changes, and Home tells the
user which side to update. When the welcome reports a server revision above Rax's, the host page
says Rex is newer. Before raising Rax's revision, read the schema diff (see "When Rex updates").

Rax speaks revision 14 and accepts a server down to 11. A method from a newer revision than the
connection's fails with `revision_too_low`, so a feature that needs one checks the welcome first:
`HostState.canDownload` (13) and `HostState.canTunnel` (14). The interface leaves out what the
connected Rex cannot do.

## RexHost is a single-writer store

- Every change to `HostState` goes through one inbox coroutine, in the order the server sent it.
  Do not update the state from anywhere else, or the UI can show a state the server never had.
- The inbox applies messages to a copy of the state and publishes it once per batch of up to 64
  messages, so a burst of events, such as an agent that reports as it works, builds Home once. The
  state it publishes is the state after the batch's last message, so it is still one the server
  had, and states come in order. A batch's alerts go out after its state.
- A message the inbox cannot apply is dropped, and the store goes on. Server data is read with
  casts that give null, and not with accessors that throw, such as `jsonPrimitive`. A session or a
  tab that the server lists twice is kept once, so a list keyed by its ID cannot hold a key twice.
- `gen` goes up when a connection starts and when it ends. Each async read carries the `gen` it
  started under, and a result from an older `gen` is dropped.
- Bootstrap: `session.bootstrap` with `event_scope: all`. Events that arrive before its reply are
  held, then replayed if their `seq` is above the `seq` of the reply, because the reply already
  includes everything up to it. A `desktop_notification` is not held: it changes no state, and the
  reply does not carry it.
- Views: `session.attach` once per session, then `session.view` when `session_view_changed`
  reports a higher revision. Reads of the same session are coalesced. When the server's
  `instance_id` changes, Rex restarted and can reuse session and pane IDs, so the views and pane
  facts Rax kept are dropped.
- Pane facts (title, directory, process, program status) are not in the view. Rax reads them once
  per pane, minimized panes included, then keeps them current from `block_event` events. Each event
  bumps a stamp for that fact, so a read that started before the event cannot overwrite the newer
  value. Title and directory events carry the whole fact, so such a read is dropped. Process and
  status events carry a part, so the read fills in the rest.
- An attach, a view read or a fact read that fails with `timeout`, `conflict` or a server error is
  tried again with backoff while the connection stays up (`withRetries`). `SessionState.attach` records whether the current
  connection attached the session, or failed to for good. A refresh (`RexHost.refresh()`) attaches
  those sessions again, and Home says so under a session whose tabs Rex did not send.
- After a reconnect, every pane's facts are read again, also when the view did not change, because
  events from the time without a connection are lost.
- Alerts: `Alert.Waiting` fires once each time a program starts to wait. A `blocked` program
  status record is the wait Rax already knew of when its ID and `updated_at` match what Rax kept,
  or when Rax saw it wait just before a new report on a connection that had read the pane's
  status. Any other `blocked` record started to wait. `RexHost` keeps the waits it knows of in a
  `WaitMemory`, which the app saves per host (`WaitStore`), so a restart of the app does not alert
  again, and the read after a reconnect alerts for a wait that began while the connection was
  down. Rex sets `updated_at` on every report, so a program that reports the same wait again while
  Rax has no connection alerts again. `Alert.Notification` comes from `desktop_notification`
  (OSC 9 and similar).
- The app's `Alerts` posts a wait while Rax is out of sight or shows another pane, and holds it
  while Rax shows Home or another screen without panes, since Home lists the waits. It posts a
  program's own notification unless its pane is on screen, and takes it away once that pane comes
  on screen or background alerts turn off. A lock screen that hides sensitive content shows only
  each alert's host and "A program needs you" or "A program sent a notification". A notification
  opens its pane through the activity-alias `.OpenPane`, which is not exported, and `MainActivity`
  ignores `OPEN_PANE` from any other component.

## Reconnect and resume

- The control connection retries with backoff, from 500 ms up to 30 s with jitter, and up to
  5 minutes while Rax runs only in the background (`Cadence`).
- After `Incompatible`, HTTP 403, or an SSH problem that waits for the user (see SSH below), the
  client tries again only when the user asks: Retry, Sign in, saving the host, or pull to refresh
  (`start(byUser = true)`). The app coming to the foreground and a network change leave it alone,
  because for SSH each attempt would be one more refused sign-in on the computer. A client that
  was suspended keeps waiting for the user when it starts again.
- `retryNow()` tries again at once and starts the count again: the attempt number, the backoff
  and `failingMs`, the time the client has been without a connection. `Connections` calls it when
  the app comes to the foreground, when the default network changes, and on Retry. On a
  connection that is up it runs `check()` (below). A connection clears an earlier wake, so a
  later drop still waits its backoff.
- A connection counts as working once `RexHost`'s bootstrap succeeds (`markWorking`). Only a drop
  after that starts the count again, so a connection that fails during setup each time shows as
  failing.
- A lost connection or an unreachable attempt often passes within a few seconds on a phone, so
  Home and the terminal show it only once `failingMs` reaches 3 s. A slow attempt, such as a
  10 s connect timeout, shows when it ends. A TLS failure, a refusal, a server that is not Rex,
  or an incompatible one shows at once, because retrying will not fix it. The attempt after a
  `retryNow()` shows as connecting, so Retry changes the screen at once.
- `HostState.loaded` turns true once the sessions' views and their panes' first facts are in, or
  after 2 s. Home waits for it, so rows do not change one by one. It stays true across
  reconnects, so Home keeps a host's sessions while it connects again, until Home shows why the
  host cannot be reached (see `ui-design`).
- A reconnect that sends the reconnect token resumes the same client ID if the server still holds
  it. The server keeps a dropped client for 60 s, and a resumed client gets its panes back.
- `stop()` closes with 1000, which ends the client on the server at once. `suspendConnection()`
  drops the socket without a close frame, so the server keeps the client and the next connect
  resumes it. Rax suspends 30 s after it goes to the background, unless background alerts are on.
- `RexClient.check()`: a connection that is up must answer `server.whoami`, or send any other
  message, within 5 seconds, or it is dropped without a close frame and opened again at once, so
  it resumes. A network that went away without a word leaves a connection that looks open. Rax
  checks when the app comes to the foreground, when the network changes, on Retry, and on pull to
  refresh (`RexHost.refresh()`, which tries again at once when the connection is down). A check
  that is under way is joined, so checks do not pile up.
- The control connection also checks by itself each time it has heard nothing for 25 s, or 120 s
  while Rax runs only in the background, so OkHttp sends no pings on it: OkHttp's ping interval
  cannot change on an open connection. Data connections exist only in the foreground and keep
  OkHttp's pings every 25 s.

## The data stream

1. Wait until the control connection has attached the pane's session, because Rex refuses
   `data.connect` before that. Call `data.connect`, and open `/api/data`. A RESUME waits only for
   the control connection.
2. Send HELLO: `0x01` and the 16-byte ticket.
3. Read WELCOME (`0x81`, reconnect token, resume window, 64-bit nonce) or REJECT (`0x82`, reason).
4. Then come stream bytes: a GHOSTSNP snapshot of the screen, then program output. The snapshot
   carries the whole scrollback and the pixels of any Kitty images, a hundred megabytes and more in
   a busy pane, and Rex has no option to send less. Its screens end at the READY record, so Rax
   shows them then and adds the rest as it arrives (see `pane-pipeline`). Rex compresses the data
   connection when OkHttp offers it, though its docs say otherwise (`docs/rex-protocol.md` 1).

Rex's own messages are mixed into the output as `ESC _ rex1;<nonce>;<json> ESC \` (resizes with
their owner, `child_exited`, and others). The nonce is an unsigned 64-bit number, printed in the
message as unsigned decimal, so format it with `Long.toUnsignedString`. Formatted as a signed
number, Rax missed Rex's messages for half of all nonces, and they reached the emulator as text. A
message with another nonce was printed by a program, and it stays in the output.

RESUME (`0x02`, token, bytes received after WELCOME) continues a dropped stream without a new
snapshot. Rex accepts only the exact count it sent. After a real network loss, bytes in flight are
lost, so expect reason `0x03` and start over with a new ticket and snapshot.

REJECT reasons that matter:

| Reason | Meaning | What Rax does |
|---|---|---|
| `0x01` | Ticket or token unknown, used or expired | New ticket |
| `0x02` | This client already has a data connection to this pane | Retry; see below |
| `0x03` | Stream unavailable, or RESUME counted too few bytes | New ticket and snapshot |
| `0x05` | Malformed HELLO, or RESUME counted too many bytes (this also ends the stream) | New ticket |

`0x02` is the one to understand:

- Rex allows one data connection per client and pane. A data socket that was never closed makes
  every later HELLO for that pane fail. Rax once leaked sockets this way and showed a blank
  terminal on reopen, so `TerminalStream` always ends with `close(1000)` in `finally`. A close with
  1000 also ends the stream on Rex.
- Right after the user leaves a pane and opens it again, the old close can still be in flight.
  Rax retries every 250 ms for this reason before it falls back to backoff.
- The backoff starts over only after a stream stayed up 10 s. A stream that Rex accepts and then
  drops each time, for example with 1013, waits longer each time, up to 10 s, and does not fetch a
  new snapshot every 300 ms.
- After a network change, Rex can believe the old socket is still alive until its keepalive gives
  up (pings every 120 s, 60 s to answer). RESUME is what replaces a dropped data connection, and
  it ends the old one whatever Rex answers (observed with the exact count, too many and too few).
  `RexHost.dataTokens` keeps each pane's last WELCOME token after its stream's flow ends. When a
  HELLO gets `0x02` and a token is saved, `TerminalStream` sends a RESUME with that token and a
  count of 0, which Rex rejects with `0x03`, and then sends a new HELLO.

Rex takes input (`com.superlogical.terminal.write`) as a JSON string, so `PaneInput` drops input
that is not UTF-8, such as a mouse report in the X10 format past column 95.

Close code 4000 means the pane closed. `data.connect` failing with `not_found` or
`session_not_found` also means it is gone. Close code 1013 means Rex no longer has the stream, so
Rax starts over with a new ticket and does not send a RESUME.

## Ownership: who sizes a pane

A pane has one owner, and the owner's size applies. The phone takes the pane while it is on screen
(`session.own_block` with `mode: take`) and releases it when it leaves (`session.disown_block`), so
the desktop gets its own size back.

- Every client's data stream gets a `resize` message at the point of the output where the pane's
  size changes, and one right after each snapshot. The output after it is laid out for that size,
  so Rax's emulator changes size there and nowhere else (see `pane-pipeline`). Changing the
  emulator's size when the phone asks for one, before Rex applied it, leaves rows on screen that
  Rex does not have.
- When the phone releases a pane, the pane goes to the client that claimed it most recently before,
  and that client's size applies. The phone's stream stays open for 30 s, and the emulator follows
  the sizes it reports.
- When the view's revision moves past the revision at which Rax took the pane and the pane's
  `owner` is another client, another device took it. Rax stops sizing it and offers "Use here".
- A release must still reach Rex after the terminal screen is gone, because a client that resumes
  gets its panes back. A lost release would leave the desktop at the phone's size. Rax sends
  ownership changes from the app scope and waits up to 90 s for a connection that has attached the
  session.

## Input

- Keys and text go through the pane's `write` method as a UTF-8 string, one call in flight, with
  whatever was typed meanwhile joined into the next call. A call larger than the welcome's
  `max_message_bytes` would close the connection, so a large paste goes out in parts, in order.
- Writes, sizes and colours wait until the connection has attached the session
  (`HostState.canCall`). Before that, Rex refuses calls that name the session with `conflict`.
- A call that did not go out fails with `not_connected`, and one whose connection dropped before
  the answer with `connection_lost`. Both have `RexException.replyLost`, which the app shows as
  "offline". Only the second, and `timeout`, have `mayHaveArrived`: such a write may have reached
  the pane, so `PaneInput` does not report it as dropped, and it reports an unsent one.
- Rex's own terminal answers terminal queries (DA, DSR and similar), so Rax makes its emulators
  with `repliesToProgram = false`, and they send only what the user types.
- Sizes go through `resize` with columns, rows and cell pixels. Only the newest pending size is
  sent, and it applies only while this client owns the pane.
- Copies from programs (OSC 52) need no Rex call: the sequence stays in the data stream, and the
  emulator puts the text on the phone's clipboard while the pane is on screen. Rex also sends
  `clipboard_written`, which Rax ignores.

## Sending files

`RexHost.upload` (`Upload.kt`) sends files that the pane gets as a paste of their paths, in order.
Per file: `upload_begin` gives a ticket, a `rex.data.bytes.v1` data connection takes the bytes in
messages of at most 64 KiB, and an empty message ends the file. Files sent together share a
`batch`. Rex ends each stream with 1000 once its file has arrived, and the last one after it typed
the paths. Any other close code means nothing was typed and nothing stays on the computer. Closing
a stream before Rex ends it stops the batch, which is how cancelling works. OkHttp keeps unsent
messages in memory and closes the socket past 16 MiB, so the sender waits while more than 1 MiB is
queued. Details are in `docs/rex-protocol.md` 5.10, and `LiveServerTest` covers a batch.

## Receiving files

`RexHost.listDir` and `RexHost.download` (`Download.kt`) read the computer's directories and one
file through a pane: the terminal block's `list_dir`, then `download_begin` and a
`rex.data.bytes.v1` stream that Rex ends with an empty message and close code 1000. Any other end
means a part of the file is missing. A file can grow while Rex reads it, but a download stops with
`size_changed` past half its announced size and 1 MiB more (`downloadLimit`), so a device file or a
server that does not end its bytes cannot fill the phone. Send absolute paths, built from a listing's `path` with
`remoteChild`: Rex cannot always tell a pane's working directory, and then refuses a relative path.
`ByteStream` is the stream's code, shared with uploads and tunnels. Its reader thread waits while
32 messages are unread, so a slow reader slows the socket down. Details are in
`docs/rex-protocol.md` 5.11.

## Tunnels and the proxy

`HostProxy` is an HTTP proxy on the phone's loopback address whose connections leave from the
computer, for the browser behind "Open on host network". Details of the blocks are in
`docs/rex-protocol.md` 5.12. Decisions on top:

- A dial tunnel connects to one fixed host and port, so the proxy makes one tunnel per target a
  request names, in the session the link came from, and one stream per connection of the browser.
  A connection serves one target. It closes idle tunnels past 48, and all of them when the browser
  closes or has been out of sight for 30 s. A new proxy opens when the browser shows again.
- Every app on the phone reaches a loopback port, so the first request of each connection must
  carry the proxy's random password. A SOCKS proxy has no password a WebView can send, which is why
  it is an HTTP proxy. The 407's realm is random too, and the browser gives the password only to a
  challenge with that realm from the proxy's address.
- `CONNECT` carries https and WebSockets as plain bytes. A plain http request is rewritten to the
  form a server takes, without the proxy's headers, `Proxy-Authorization` among them. Each new
  connection to a dev server costs a `data.connect`, a WebSocket and a handshake, so a connection
  carries one request after another (`BrowserInput.relay`), on the same stream. To find where each
  request ends, the proxy reads its body's framing as RFC 9112 writes it: `Content-Length`, or
  `chunked` with its trailer, strict CRLF. The answers pass unchanged.
- A request that names another target ends the connection without an answer, and the browser sends
  it again on a new connection. Chromium keeps its proxy connections per target, so this is rare.
  A request whose end the head does not make clear, an upgrade, one with `Expect`, one in HTTP/1.0
  and one that asks to close are alone on their connection: as the first request, they go to the
  target with `Connection: close`, the bytes after them pass unread, and the answer's head is
  rewritten to `Connection: close`, so the browser sends no request with the password after them;
  later on a connection, they end it as another target does.
- Each connection that has not shown the password has 10 s to send its first head, and past 32 of
  them the oldest closes, so another app cannot hold the proxy's threads. Reading from the browser,
  answering and taking connections run on separate thread pools.
- Rex answers WELCOME before it connects, so a target that refuses shows only as a stream that
  closes with 1001. The proxy then closes the browser's connection without an answer.
- Only its owner may use a tunnel. A control connection that comes back as a new client owns none
  of the old ones, so the proxy takes them out of use and closes each once its last stream ends. A
  tunnel whose stream failed to open is replaced and closed the same way.
- Each proxy labels its tunnels `rax-browser <random>`. On close it waits up to 90 s for a
  connection, a little longer than Rex keeps a dropped client, and closes the tunnels with its
  label, also those whose dial it cancelled. When it starts, it closes tunnels of earlier proxies
  in the session that no client owns, or that this client owns because the connection was down
  when that proxy closed. A proxy that is open in the app keeps its tunnels (`isLeftTunnel`).
- A file that a page offers is fetched by `Transfers.fetch` with an OkHttp client through a proxy
  of its own in the same session, so the download goes on after the browser closes, while the
  browser's proxy is open too. The client gives the password only to the proxy's challenge, and
  reads the page's cookies for each address it asks, also after a redirect.

## Rex's built-in Tailscale

`rex server tailscale on` makes Rex join the tailnet as its own device (`<name>-rex` by default).
It serves HTTPS on port 443 only, with a MagicDNS certificate, so tailnet hosts are
`https://<device>.<tailnet>.ts.net`. By default it admits only the Tailscale user who owns it. On a
LAN, Rex needs `--extra-listen :7297 --allow-anonymous`, and Rax uses plain `ws://`. Rax finds Rex
servers on the tailnet by probing `/api/control` on each peer: a WebSocket endpoint answers HTTP 426.

`rex server tailscale pair` draws a QR code that holds only that `https://` address. Add host →
Scan QR code reads it (ZXing, with inverted codes, since a dark terminal draws the modules light on
dark) and fills in the bare name with Tailscale on. A secure address whose bare name would make
another address, such as `https://rex.example.com` (a bare name off `.ts.net` means `http` on 7297),
stays a full URL. A URL with a name or password before the host is invalid: in
`http://studio.example.com@203.0.113.5`, the name looks like the computer and the connection goes
to the address after the `@`.

## SSH

A host whose address is `ssh://user@host[:port][/socket]` reaches Rex the way `rex -S ssh://...`
does (`docs/rex-protocol.md` 2.2): sign in, run `rex server start --json` to find the socket, then a
forwarded channel to that socket per WebSocket, or `rex __internal dial-stdio` where forwarding is
refused. OpenSSH refuses a forbidden forward and one to a socket that is gone while Rex restarts
alike, so each stream tries the forward first. Decisions on top:

- One SSH connection per host (`SshLink` in `:app`), shared by the control connection and every
  pane's stream. The Go side sends a keepalive every 15 s, or every 120 s, `Cadence.Background`'s
  check interval, while Rax runs only in the background (`SetSSHKeepalive`, which also applies to
  open connections). Keepalives fall on multiples of the interval on the clock, so the connections
  of all hosts send theirs at the same moment. It closes the connection after 3 missed keepalives
  and 10 s after its last stream, and the next stream signs in again. A stream that does not open
  within 10 s ends the connection, because a connection that went away without a word looks open
  until the keepalives notice.
- Kotlin looks up the computer's addresses, and Go dials them 250 ms apart, or the next one at once
  when one fails. The first that connects is used, and the others are cancelled or closed. When all
  fail, the error says refused if any address refused, and otherwise it is the last address's error.
- `RexEndpoint.ssh` is set and the HTTP URL is a placeholder. The host's `OkHttpClient` comes from
  `sshClientBuilder` in `:tailnet`: SSH sockets, a fixed loopback DNS, no proxy and
  `retryOnConnectionFailure(false)`, so a refused sign-in is not tried again at once.
- Every SSH failure is a `Problem.Ssh` (`SshFailure` thrown by the socket) with a reason, and
  `jump` set when the jump host failed, so Home names the computer that failed and why: no such
  name, refused on the port, no answer, the key or password not accepted, no key or password that
  Rax can use (`NoSecret`: none saved, one that cannot be decrypted, as after a backup was restored
  on another phone, or a private key Rax cannot open), a method the server does not allow (it lists
  what it allows), a second step such as a one-time code, a jump host that cannot reach the
  computer or forbids forwarding, and Rex's own message when it did not start.
  Network reasons (`SshFailure.Reason.network`) are retried with backoff and wait 3 s before they
  show, like `Unreachable`. A Rex that did not start and an unknown SSH error are retried with
  backoff too. The others wait for the user: Retry, Sign in, saving the host, or pull to refresh.
  The handshake timeout is 30 s, since signing in and starting Rex come first.
- The host key is accepted the first time and saved in `SshStore` as soon as Rax has signed in,
  also when finding or starting Rex fails afterwards, and the jump host's likewise. A different key
  blocks the host until the user trusts it in the host editor, which shows its SHA-256 fingerprint.
  The handshake asks for a key of the saved type first, so a server with several keys shows the
  same one, and a server that no longer has that type shows another key, which blocks the same
  way. Changing the computer or port in the editor forgets the saved key, and a saved password,
  which the editor then asks for again.
- `SshStore` keeps the secrets in `noBackupFilesDir`, encrypted with a keystore key that cannot
  leave the phone, and the host keys, which are public, in `files/datastore/ssh_host_keys`, which
  backups and device transfer carry with the hosts. A restored host therefore still refuses a
  computer that shows another key, and says that Rax has no password or key for it until the user
  enters one. Host keys saved with the secrets by earlier versions move to the new file once
  (`MoveHostKeys`).
- A jump host (`Host.sshJump`, `user@host[:port]`) is signed in to first, and the computer is
  reached through a `direct-tcpip` channel, so the jump host looks up the computer's name.
  `Host.sshJumpSignIn` null signs in to it the same way as to the computer when that is a key,
  with the computer's key. A password goes only to the computer it was saved for, so with the
  computer on a password the jump host signs in with the password saved under `Host.jumpId`, and
  without one it fails with `NoSecret`. The editor does not offer Same as the computer then, and
  saves `Password` for the jump host. Its own secrets and host key are in `SshStore` under
  `Host.jumpId`. Through Tailscale and the local network permission apply to the jump host, the
  first computer Rax dials.
- What to sign in with is read at each sign-in, so a new password applies at the next one without
  rebuilding the host.
- `SshSignIn.PhoneKey` signs in with the phone's key: the keystore key Rax made (`PhoneKey`), or
  the private key the user imported under Settings → SSH key, which `SshStore` keeps encrypted.
  `AppGraph.sshKey` is its line for `authorized_keys`. When the user imports or removes a key, the
  hosts that use the phone's key are retried as if the user had asked, so a host the old key was
  refused on tries the new one.

## When Rex updates

1. `tools/rex-probe/rex-schema.sh check` compares the installed Rex with `docs/rex-schema/`. Exit 0
   means no change, 1 means methods, events or schemas changed, and 2 means only the version or
   dependencies changed.
2. For exit 1, read the diff and update `:rex`. Then record the new state with
   `rex-schema.sh snapshot`.
3. Look at the libghostty version in `docs/rex-schema/deps.txt`. When it changes, the snapshot
   format can change too. Capture a new test snapshot for `:ghostty` (`ghostty/README.md`) and see
   the `terminal-rendering` skill.
4. Run `LiveServerTest` against the isolated server (see `testing-against-rex`).
