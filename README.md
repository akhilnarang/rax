# Rax

Rax is a beautiful Android client for [Rex](https://www.superlogical.com/rex).

Features:
* A beautiful UI with all the same themes as Rex
* Support for tablets
* Several bundled monospace fonts
* Optional built-in Tailscale node
* SSH support
* Reverse-proxy support (can open the Rex host's `localhost` in a browser)
* Support for sending/receiving files to/from the Rex host
* Support for notifications from CLI programs
* Textbox input to allow for richer text editing

<p>
  <img src="docs/screenshots/home.webp" width="260" alt="Sessions on a computer, with Claude Code waiting for permission at the top">
  <img src="docs/screenshots/terminal.webp" width="260" alt="Claude Code asking for permission in a pane">
  <img src="docs/screenshots/keyboard.webp" width="260" alt="Typing to Codex with the keyboard and the extra key row">
</p>

Rax lets you browse your sessions, open a live terminal, send and get files, open a link from the terminal on your computer's network, and get notified when a program like Claude Code or Codex needs you. It also bundles its own Tailscale node, so it reaches your tailnet without turning on a VPN for your whole phone.

## Install

Download the latest APK from the [Releases page](https://github.com/uditkarode/rax/releases).

Rax requires Android 10 or later. After the first install, the built-in updater handles new releases.

## Credits

Rax is built with:

- [libghostty-cmp](https://github.com/xchacha20-poly1305/libghostty-cmp) and [Ghostty](https://ghostty.org) for the terminal
- [Tailscale](https://github.com/tailscale/tailscale) for tailnet connections
- [ZXing](https://github.com/zxing/zxing) for QR code scanning
- [Simple Icons](https://simpleicons.org), [Lobe Icons](https://github.com/lobehub/lobe-icons), and the respective projects for program logos
- Rex for the color themes, the protocol, the everything

The idea for Rax came from [RexPocket](https://github.com/leizhiyuan/rexpocket). You can read all the open-source licenses in **Settings → Acknowledgements**.
