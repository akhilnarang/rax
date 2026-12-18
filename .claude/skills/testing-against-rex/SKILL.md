---
name: testing-against-rex
description: How to test Rax against a real Rex without touching the user's own Rex server. Covers the isolated test server, the test SSH servers, the live protocol test, the probe scripts, running the app on an emulator (host address, Android 17 local network permission, adb on this Mac), driving the UI from scripts, and reproducing network problems. Use before running anything that talks to Rex or before testing the app on an emulator.
---

# Testing against Rex

## Safety first

The user's own Rex server (socket `~/Library/Application Support/rex/server.sock`) runs their live
work, including the terminal an agent runs in. Against it, only read-only calls are allowed. Do not
stop, restart or reconfigure it, and do not create, close, rename or type into any session, tab or
pane on it. The `rex` CLI talks to it by default, and so does any script that does not get an
explicit address. Everything below uses the isolated server.

## The isolated server

`tools/rex-probe/isolated-server.sh` runs the installed Rex binary as a second server:

- `start` runs it in the foreground, so run it in the background. It has its own socket, state and
  config in `/tmp/rax-rex-probe`, starts with no sessions, and listens for anonymous TCP clients on
  `127.0.0.1:7297`.
- `stop` stops it, and `cli ...` runs the `rex` CLI against it, for example
  `isolated-server.sh cli session new demo -- /bin/zsh -c 'cat sample.txt; exec /bin/zsh -f'`.
- The script unsets `REX_SERVER`, `REX_SESSION` and the other `REX_*` variables, because an agent
  running inside Rex inherits them, and they would point the CLI at the user's server.
- Before you send a signal to a Rex process, check its command line. The isolated server's command
  line contains `/tmp/rax-rex-probe`.

## Protocol tests

- `RAX_REX_URL=http://127.0.0.1:7297 ./gradlew :rex:test` also runs `LiveServerTest`, the protocol
  client against the isolated server. Without the variable, that test is skipped.
- `tools/rex-probe/*.py` are small Python probes (handshake, resume, ownership, input, mouse,
  paste, snapshots). They need the `websockets` package in a virtual environment. `rexwire.py` holds
  the shared framing code.

## SSH

`tools/rex-probe/test-sshd.sh start` runs two throwaway OpenSSH servers on 127.0.0.1 (2222 forwards
sockets, 2223 refuses, for the `dial-stdio` fallback), with their own host and client keys in
`/tmp/rax-sshd`. Their commands find the `rex` CLI on the PATH and reach the isolated server through
`REX_SERVER`, so start that first. The Mac's own Remote Login stays off, and the user's Rex is not
reached. `test-sshd.sh env` prints the variables the Go live tests in `tailnet/go` need.

On the emulator, add `ssh://<your user>@10.0.2.2:2222`, then append the key the host editor shows to
`/tmp/rax-sshd/authorized_keys`. To test a changed host key, point `HostKey` in `sshd_2222.conf` at a
new key and send the server `SIGHUP`. A password needs a server that checks one, which these do not,
so the Go tests cover passwords with an SSH server in the test.

## Running the app on an emulator

- The emulator reaches the Mac at `10.0.2.2`, so the test host's address is `10.0.2.2:7297`.
- Android 17 (API 37) makes local network access a runtime permission
  (`ACCESS_LOCAL_NETWORK`, in the Nearby devices group). Without it, connections to LAN addresses
  time out, and they are not refused. Rax asks for it the first time a LAN host is saved.
- On this Mac, adb needs `ADB_LIBUSB=1 ADB_MDNS=0` in its environment, or the adb server fails to
  start.
- Rax's minimum is Android 10. The AVD `Rax_API_29` (Google APIs, arm64) is that version. The
  emulator gives old images a graphics path they cannot use, and their display service crashes in a
  loop, so start it with `-gpu swiftshader_indirect -feature -GuestAngle`.
- The AVD `Rax_Tablet_API_37` is a tablet on Android 17. Start it with `-no-window -gpu host`.
  Started without them, its system server crashed in a loop and it did not finish booting.
- Install the debug build (`de.uditkaro.rax.debug`). It sits next to a release build, with its own
  data.
- To drive the UI from a script, dump the view tree with `adb shell uiautomator dump`, find a node
  by its text or content description, and tap the centre of its bounds with `adb shell input tap`.
  Take screenshots with `adb exec-out screencap -p`.
- The emulator's back camera can be its virtual room (`-camera-back virtualscene`), with an image on
  a wall with `-virtualscene-poster wall=<png>`. Moving in the room needs the emulator window, so a
  script cannot point the camera at the poster. The QR decoding has unit tests on made-up frames.
- To check fonts, print a line of TUI symbols (⏺ ⎿ ⏵ ⏸ ✻ ⎇, braille, box drawing, blocks) in a
  session and look at it in each font.

## Reproducing network problems

- No network: `adb shell cmd connectivity airplane-mode enable`, and `disable` afterwards.
- A slow network: `adb emu network delay <ms>`.
- A server that stops answering, with its sockets left open: `kill -STOP` on the isolated
  server's process, then `kill -CONT`. Check the process first, as described above.
- A pane opened again right after it was left: go back and open it again within a second, which
  makes Rex reject the new data connection with reason `0x02` for a moment.
- A force quit: `adb shell am force-stop de.uditkaro.rax.debug`, then open the same pane again.

## README screenshots

- Start the isolated server with `HOME` set to a demo directory under `/private/tmp`, with a
  `.zshrc` that sets a plain prompt. Directories then show as `~/code/...`, and no real paths or
  names appear. Set `REX_BIN` too, because the script finds Rex through `$HOME`.
- Rex starts a pane's shell as a login shell, which reads the user's own startup files. Start each
  pane with `--shell=none -- env HOME=<demo home> /bin/zsh`, or with its program in place of zsh,
  so the pane has the demo prompt.
- A program makes its tab wait for the user by printing OSC 7501 with `state=blocked` (see
  `docs/rex-protocol.md`).
- Real agents in a pane need care, because they act on the computer and on Rex. Start them with
  `env HOME=$HOME_OF_USER REX_SERVER=unix:///<probe dir>/rex.sock`, so they find their login and
  any `rex` command they run reaches the isolated server. Run Codex with `--no-daemon`: by
  default its commands run in a shared daemon with that daemon's environment, which can point at
  the user's own Rex. Claude Code with `--setting-sources project --permission-mode default` skips
  the user's hooks and stops at permission prompts. After the run, check that `rex ls` against
  the user's server shows the same labels as before.
- Start an agent in a pane that is on screen in Rax, so the program gets the theme's colours when
  it asks for them. An alias for the agent in the demo `.zshrc` keeps the typed command short. An
  agent can rename its session, so check the labels before the screenshot.
- For a clean status bar, use SystemUI demo mode: `settings put global sysui_demo_allowed 1`, then
  `am broadcast -a com.android.systemui.demo -e command <cmd>` with `enter`, `clock -e hhmm 0941`,
  `notifications -e visible false` and `network -e mobile hide`. The emulator's "no screen lock"
  notification still shows a shield, so snooze it with `cmd notification snooze`.
- Encode with `cwebp -resize 720 0 -q 90 -m 6 -sharp_yuv`. Terminal text stays sharp, and each file
  is about 25 to 90 KB. Tablet screenshots are 1600 wide.
