---
name: tailnet
description: Rax's in-app Tailscale node and how Rax uses it. Covers why the app runs its own tsnet node, how app sockets reach the tailnet, when the node starts, sign-in, finding Rex servers on a tailnet, privacy settings, and the build traps. Use when working on :tailnet, on Tailscale hosts, sign-in, or discovery, or when a tailnet host cannot connect.
---

# The in-app Tailscale node

`tailnet/README.md` documents the module: its Kotlin API, how a tailnet socket is built, the
Android problems (interfaces, DNS, TLS roots, log directory) and their fixes, the build, and the
tests. Read it first. This skill adds the decisions around it.

## Why Rax runs its own node

The product requirement is that the user does not run a VPN on the whole phone to use Rax. So Rax
runs Tailscale's `tsnet` in userspace inside its own process, as its own device on the user's
tailnet, and only Rax's sockets go through it. A `VpnService` is not used, and the phone needs no
Tailscale app.

Consequences:

- Only connections made through `AppGraph.tailnetHttp` (`tailnet.clientBuilder(http)`) reach the
  tailnet. A host saved with the tailnet flag uses that client, and every other host uses the plain
  one. `Connections` picks the client per host.
- The node shows up as its own device in the user's Tailscale admin console, and an admin may have
  to approve it (`TailnetStatus.NeedsApproval`).

## The Tailscale app instead

A user whose phone already runs the Tailscale app can turn on "Use the Tailscale app" on the
Tailscale screen (`Settings.tailscaleApp`). Then:

- Tailnet hosts use the plain client, and their traffic goes through the Tailscale app's VPN like
  any other app's. `Connections.usesNode(host)` is false for them, so they connect without waiting
  for the node, and `Connections` rebuilds a host's `RexHost` when its client changes.
- `TailnetKeeper` no longer counts tailnet hosts as a need, and the Tailscale screen does not hold
  the node, so the node stops 60 seconds later. Its keys stay, so turning the option off again
  needs no new sign-in.
- `hostLink` skips the node's status for these hosts, and an unreachable host says to check that
  Tailscale is connected on the phone.
- The address rules stay the same (`RexEndpoint.parse` with the tailnet flag), and discovery is not
  available, because only the node knows the tailnet's peers.
- Rex's built-in Tailscale admits only the Tailscale user who owns it, unless it was started with
  `--tailscale-allow-tailnet-members`. The user must sign Rax in with the same account.

## Lifecycle

- `TailnetKeeper` (in `AppGraph`) runs the node while a saved host uses the tailnet and
  `Connections` is in use (foreground, or background alerts on), and while something holds it: the
  Tailscale screen while it is on screen, and a sign-in until the node leaves `NeedsLogin`. It
  stops the node 60 seconds after the last need goes, longer than the grace period in
  `Connections`. A sign-in must hold the node: the browser sends Rax to the background, and the
  new node key is only in memory until the login finishes.
- A tailnet host connects only while the node is Running. While the node is down every attempt
  fails at once, and those failures would make the host look unreachable after the node comes up.
  So whenever the node's state changes, `Connections` stops each tailnet host that is not
  connected, and starts it again from its first attempt once the node runs. A connected host is
  left alone, because its connection can outlast a short drop of the node.
- Retry on a tailnet host that uses the node, on Home, in a pane or on the Tailscale screen
  (`AppGraph.retry`), calls `Tailnet.retry()`,
  which restarts the node if it is in `Error`. An error lasts until the backend moves on (a new
  state, a login URL or a finished login), except that a tailnet that requires network flow logs
  stays an error (`loggingRequired`) until the node runs again or signs out.
- A sign-out that cannot reach Tailscale puts the node back with its keys, so it stays signed in,
  and the app says that the sign-out failed. Once the keys are deleted the sign-out has succeeded.
  The login URL after it is requested with a deadline of its own, and when that request fails, as
  any login request can, the node shows an error with Retry, and the next time the node needs a
  login it requests one again.
- Sign-in: when the node needs a login, its status carries the auth URL, and Rax opens it in a
  Custom Tab (`rememberTailnetSignIn`). Keys live in `noBackupFilesDir/tailnet`, so a backup
  restored on another phone does not clone this device.

## Finding Rex on the tailnet

`findRexServers` probes each online peer in two places:

- `https://<peer>/api/control`, where Rex's built-in Tailscale serves (HTTPS on 443 only, with a
  MagicDNS certificate);
- `http://<peer>:7297/api/control`, for a computer that runs Tailscale itself and starts Rex with
  `--extra-listen :7297`.

A control endpoint answers a plain GET with HTTP 426 (Upgrade Required), and that is the test. A
Rex that does not let this Tailscale account in answers 403 with a JSON `{"error": ...}` (server
doc, not probed); it is listed with that reason and opens nothing. Each computer is probed once,
and again after it was offline, and leaving the screen cancels the probes. When computers come
online or go, only the probes of those that went stop. The probes have an OkHttp dispatcher of
their own with at most 16 calls at once, so on a large tailnet they wait for each other and leave
the app's shared dispatcher to the hosts' connections. The name Rax shows drops
a `-rex` suffix or `rex-` prefix, because Rex names its device `<name>-rex` by default.

## Privacy

`TS_NO_LOGS_NO_SUPPORT` is set and `logtail` is disabled, so the node uploads no logs to
Tailscale's log service. Its log goes to logcat only (tag `RaxTailnet`).

A tailnet with network flow logs on needs that upload, so Tailscale stops the node there. Rax keeps
its policy and says so on the Tailscale screen (`TailnetStatus.Error.loggingRequired`, detected by
the backend's message in `go/node.go`).

## The Go library also holds SSH

An app can load only one gomobile library, so the SSH client for `ssh://` hosts is in the same Go
package (`go/ssh.go`), see `rex-protocol`. Its streams reach Kotlin as the same `FdSocket` that
tailnet connections use. A host with both SSH and the tailnet flag dials SSH through the node.

## Build traps

- gomobile's generated main package has no Go build info, so Tailscale would report its version to
  the control server as `x.y.z-ERR-BuildInfo`. `build-go.sh` sets the version stamps with
  `-ldflags -X`.
- Tailscale's `ts_omit_*` build tags were tried to make the library smaller. `tsnet` needs several
  of the omitted features (serve and ACME among them), and the size gain was about 3%, so the build
  uses no omit tags.
- Gradle rebuilds the Go library only when Go sources, `go.mod`, `go.sum` or the script change.
  When it misbehaves, delete `tailnet/libs/` and `tailnet/build/` and build again.
- The gomobile Java classes are called from Go through JNI by name. `consumer-rules.pro` keeps them,
  and R8 must not rename them.
