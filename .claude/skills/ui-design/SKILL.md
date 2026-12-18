---
name: ui-design
description: The design rules for Rax's interface and the reasons behind them. Covers the owner's standard for what may appear on screen, wording, how colour is used, where colours and type come from, the shared components, and the structure of Home and the terminal screen. Use before adding or changing any screen, row, button, label or message.
---

# UI design

## The standard

The owner wants Rax to feel as carefully made as a good iPhone app: clear hierarchy, few
surprises, everything where the thumb expects it. That means the thinking behind iOS apps, not
their look. Liquid glass and copied iOS chrome are out.

### Nothing without a reason

Every element on screen needs a reason to be there, at that place, all the time. The owner calls
the rest slop. Common forms:

- Buttons that are always visible but rarely used. Put them in a menu or a sheet.
- Subtitles that explain what a row or setting does. The label must be clear on its own, and if it
  is not, rename it.
- Status text for a normal state ("Connected", "All good"). Show state only when it needs the
  user's attention or answers a question they have.
- Headers, counts, dividers and empty sections that carry no information.
- Two controls for one action.

Before adding anything, ask what the user loses if it is gone. If the answer is nothing, leave it
out.

### Wording

- Plain words in normal sentence order, the way a person says it. Not marketing, not academic.
- Short. A message says what happened and, if the user can do something, what to do.
- Errors name the cause in the user's terms ("Can't reach Rex at this address"), not the
  exception.
- One name for one thing everywhere: host, session, tab, pane.
- All text is in `strings.xml`. Rax is English only.

## Colour

- Colours come from the active Rex theme (`RaxColors`, built from Rex's interface colours), so the
  app matches the user's terminal and Rex's own windows. The user picks one light and one dark
  theme, and the appearance setting (system, light or dark) decides which one is active.
- The accent is for actions only: buttons, links, selection and the cursor. Use `link` for accent
  text and icons. It switches to a readable colour when the theme's accent is too faint, and so do
  `warning` and `danger`.
- Sheets and dialogs have the page's colour, so cards and fields on them stand out as much as on
  the page.
- Coloured dots before a host's name mean connectivity and nothing else (`StatusDot`: filled when
  the computer is online, a ring when it is not). The one other dot is the accent dot on the
  settings button for an update.
- A program that waits for the user is shown with the `warning` colour on its own row or tab, on
  the tab count and arrow of its session on Home while the session is folded, and on the arrow of
  the terminal screen's tab switcher while it is in another tab.
- `danger` is only for actions that remove something.

## Type

Google Sans Flex for the interface, through the `RaxType` scale (large title, headline, body,
subhead, footnote and so on). Do not set sizes by hand. The terminal font is separate and chosen by
the user. Outside the terminal it is used only for text the user would type into a terminal, such
as the commands on the welcome screen.

## Components

`ui/components` has the shared pieces: `LargeTitleScreen`, `Group` with `NavRow`, `ToggleRow`,
`ActionRow` and `CheckRow`, `SectionHeader`, `Footnote`, `PrimaryButton`, `SegmentedControl`,
`RaxSlider`, `ProgramGlyph`, `IconAction`, `StatusDot` and `RaxSheet`. Build new screens from them, so
spacing, touch targets and colours stay the same everywhere. Icons are Material Symbols vector
drawables in `res/drawable`. Delete an icon when its last use goes.

Program logos (`ic_program_*`) come from Simple Icons (CC0), and from Lobe Icons (MIT) for AI
tools that Simple Icons lacks, such as Kiro. `tools/program-icons.py` converts both. Boundary and
Waypoint come from HashiCorp's Flight icons (MPL 2.0). A logo none of these has is traced to one
colour from the project's own logo file (jj, yazi, Heroku, k9s), or drawn for Rax (Crush, kakoune,
nano). Programs that have no logo but do one clear thing, such as `sleep`, `caffeinate`, `top`,
`man` and log viewers, get a Material Symbol or a drawn symbol. Rex.app has its own logo set, which
serves as the reference for which programs get a logo, the names each one matches and how each
looks, but those files belong to Superlogical and are not copied. Its logo names are in
`Contents/Resources/SuperBlockIcons_SuperBlockIcons.bundle`, which `xcrun assetutil --info` lists.
`programIcon` in `HomeMapping.kt` picks a logo from the agent's ID, then the foreground process's
names and script path, then the processes that started it, up to the shell the command was typed
in, so `git log` shows git's logo and not its pager's. A program without a logo gets the terminal
icon if it is a shell, else its first letter.

As in Rex, each logo sits on its own coloured tile, 1.3 times as wide as it is tall. The tile is
mostly the brand's colour from Simple Icons or Lobe Icons, with the logo in white, or near black on
a tile too light for white. Shells are green on dark grey, and logos with no brand colour are light
grey on dark grey (`ProgramLogoColors.kt`). Tiles keep their colours in every theme, so each logo
stays visible in light and dark ones. Like Rex's, each tile has a soft light from the top, a thin
light rim inside the edge and a faint dark line around it (`drawTile` in `ProgramGlyph.kt`).

A tab with more than one pane shows a stack of tiles, as Rex's vertical tabs do: the pane the tab
opens in front, and up to two of its other panes behind it. Each tile behind is five sixths the
size of the one in front of it, and its top shows a sixth of that tile's height above it. The
stack is centred where a single tile would be, so a row keeps its height. When a tab's tiles
change, as when another pane comes to the front, each tile moves to its new place in 180 ms while
the old stack fades into the new one. The terminal's top bar does the same when it changes to
another tab. A row on Home that gets another tab shows that tab's tiles at once.

A bottom sheet is a `RaxSheet`. It keeps the screen behind it dimmed while the user drags it, and
the dim fades only when the sheet leaves. Material's own sheet drops its dim as soon as a drag
passes the point where letting go would close it. A sheet stays below the status bar. Material's
own sheet goes under it and pads its content by the part of the status bar it covers, so a tall
sheet changes height while it moves, and a drag on its rows makes it jump back. A tapped row lets
the sheet slide away first, and then its action or dialog follows.

## Home

Hosts, then their sessions, then one row per tab: the program running in it, its directory, and
whether it waits for the user. Before each host's name, a dot shows that it is online, a small
spinner that it is connecting, and a ring that it cannot be reached. Only a host that cannot be
reached gets a line of text under its name, which says why in full, with Retry, Sign in or Allow
when the user can act. While a sign-in that Home started is under way, a spinner takes the place
of Sign in.

A host that was online keeps its sessions while it connects again, as after a drop or after Rax
was in the background, so the rows stay in place. A tap on a tab then opens it, and the terminal
screen says that it connects. The sessions go once the host shows why it cannot be reached,
because a list from before then can be far out of date. Before a host's sessions first arrive,
placeholders built from the rows of a session's name and two of its tabs stand in for them, at the
heights those rows have at the user's font size, so nothing moves when the sessions arrive. A
session whose tabs Rex has not sent yet shows two placeholder tabs the same way, and one whose
tabs Rex refused to send says so.

The "Needs you" section appears only when there are at least two sessions; with one session, the
waiting tab's own row is enough, and while that session is folded, its tab count and arrow are in
the warning colour.

A tab whose program reports that it is at work shows `WorkingDots` in the place of its chevron:
three dots that light up one after another, as in Rex's tab list. The dots say that it works, so
the line under the title keeps the program and its directory, or shows what the program says about
its work. A program that waits shows no dots, because the warning colour already marks its row.

A tap on a session's name folds its tabs away or unfolds them. The tabs shrink and grow from the
name, the arrow turns, and the rows below follow the edge, all in the same 200 ms (`foldSpec`), so
the motion starts and ends in one piece. While a session folds, those rows have their own move
animation off (`Folds` in `HomeScreen.kt`), because it would trail behind the edge. At other
times every item of the list, host names and "Needs you" included, moves to a new place in that
200 ms, so a host's name moves in step with its sessions.
A long press on the name opens the session's menu: New tab, Rename session, Copy session link,
Move session up and down, and End session. Moving changes the order on the computer, which is the
same for every device.

Pulling Home down refreshes it, with Android's circle below the top bar (`LargeTitleScreen`'s
`onRefresh`). See `rex-protocol` for what a refresh does.

When a newer preview is out, a small accent dot sits on the settings button, and Settings starts
with a row to install it, which shows the download's progress and says when it failed.

## Adding a host

The editor starts with a choice between Rex and SSH. Rex has Scan QR code, for the code
`rex server tailscale pair` shows, and one address field. Once Android no longer shows its prompt
for the camera, the scanner does not ask by itself: its message says to allow the camera in
Android's settings, and only its Open settings button opens them. SSH has a field each for the
computer, the port (empty means 22) and the user; pasting `user@host`, or an `ssh://` address into
either mode, fills them all. An `ssh://` address that names Rex's socket also shows a Socket row,
because Rax then connects to that socket in place of Rex's own. The user can clear it but not type
into it. Then a choice of how to sign in: SSH key, which is the phone's key (shown with a copy
button and where to put it), another private key pasted for this host, or a password. A passphrase
field appears only for a key that needs one. A pasted private key shows as dots, like a password,
until its eye button shows it, so it does not end up in a screenshot, and while it shows the
window is kept out of screenshots and the recent apps' thumbnails. Saved secrets are never shown
again, and an empty field keeps them, except a saved password once the computer or its port
changes: the field asks for it again, so a password goes only to the computer it was typed for.
Through a jump host, under Connection, adds the jump host's fields under a Jump host header, with
errors that name the jump host, and how to sign in to it. That starts as Same as the computer
while the computer signs in with a key. With the computer on a password, Same is not offered, and
the jump host signs in with a password of its own unless the user picks a key. When an SSH host
key changes, Home says whose with Review, which opens the editor at the new key's fingerprint and
Trust. Trust's row goes as soon as it is tapped, and comes back only if the computer then shows
yet another key.

## The SSH key

Settings has SSH key, the phone's key: the one every SSH host signs in with unless it has another
key or a password, so a key is set once and not per host. The screen shows its line for
`authorized_keys` with a copy button, then its type, where it is stored and its fingerprint, and
Share public key. Use your own key opens a screen that takes a private key in place of the key Rax
made, with the same fields as the host editor, and asks before Close or back discards a pasted key.
Remove your key goes back to Rax's key.

Trusted computers lists the host key Rax saved for each computer and jump host, as a fingerprint
to compare with the computer's own. A tap on one asks before Rax forgets it.

## Feedback

- A tap shows its result at once. An action that waits for Rex or for Tailscale shows that it
  is under way, such as a spinner in place of the menu that started it, and a second tap does
  not start it again.
- An error on a form shows once the user leaves the field or asks to save, and not while they
  type.
- A text field takes taps on its whole row, label and padding included.

## The terminal screen

- The top bar has back, the tab's program, title and session (tap it to switch tabs), and a menu
  for pane, tab and session actions. A tab in the menu opens the pane that waits, if one does, as
  its row on Home does. The actions close when their tab closes or the keys move to another pane,
  so they act only on the pane they opened for, and they do not come back by themselves.
- Below the terminal there is a pane switcher (only when the tab has more than one pane) and a dock
  with the keys a pane needs most without a keyboard: keyboard, Esc, up, down, Return, and more
  keys. More keys opens two even rows of keys in place of the dock, until it is closed or paste is
  tapped. Like the keyboard, it covers the bottom of the terminal without a dim.
- With the keyboard open for the terminal, a key row above it gives Esc, Tab, Ctrl, Alt and arrows.
  Ctrl and Alt apply to the next key on a tap and stay on after a double tap. Arrows act on the
  press and repeat while held. Holding Tab sends Shift+Tab. A keyboard that types into a dialog,
  such as rename's, brings no key row.
- Each key of the key row, the dock, More keys and the text box takes touches 48 dp tall and in the
  gaps around it (`Key`'s `touch`), so a tap between two keys reaches one of them. The bars keep
  their look: their padding is smaller by what the touch areas add. On a narrow phone the key row's
  eight keys are narrower than 48 dp, because they share its width.
- In a short window, such as a phone in landscape, the pane switcher sits next to the dock, and the
  top bar moves out of sight while the keyboard is open, so the terminal keeps some rows.
- The keyboard covers the bottom of the terminal and does not resize the pane. The rows move up
  with the keyboard so the last line and the cursor stay in sight. A resize makes the program
  redraw, and the screen flickers each time the keyboard opens or closes.
- The terminal area is never blank without a reason on screen. It shows loading, the terminal,
  reconnecting over the last screen, or a message with one action. See `pane-pipeline`.
- Over the last screen, a message and its action sit in a small card at the top of the terminal,
  and the screen can still be read, scrolled and selected. The keys are off, a tap opens no
  keyboard, and the keyboard closes. Without a screen, the message sits in the middle, and the keys
  are off too.
- The terminal takes keys raw, without autocorrect, suggestions or voice input, because a
  keyboard that edits its own copy of the text drifts from what the terminal shows. "Type in a
  text box" in the actions sheet opens a field with all of the keyboard's help, in place of the
  key row and the dock, until it is closed. Send pastes the text into the pane, then presses
  Return and clears the field. Send works only while the pane is live, so text does not wait for a
  connection that can drop it. If the user cancels a paste that asks first, or the pane stopped
  taking keys while it asked, the text stays, and the message over the pane says why. Closing the
  field gives the keys back to the terminal. The view model holds the field and its text
  (`TextBoxState`), so they stay while the keys move to another pane and when the window changes
  between the narrow and the wide layout. Back closes the field, the text stays for the next time,
  and the tab stays open.
- A new tab and a split start in the directory of the pane they come from, as in Rex.
- Closing a session's last tab, or the last pane of its last tab, ends the session, as on the
  desktop, and the confirmation says so.
- Files go to the computer from Send files in the actions sheet, from images the keyboard inserts,
  and from Paste while the clipboard holds a file. The pane gets their paths, as a file dropped on
  a desktop terminal does. While they go out, a pill at the bottom of the terminal shows the
  progress and a button that stops it.
- Get files in the actions sheet opens the computer's folders, starting where the pane's program
  is. Folders come first, and hidden entries last in a quieter colour, so they can be picked
  without a setting to show them. A tap on a file saves it to the phone's Downloads, with the same
  pill, and a toast says when it is saved, or why it is not: the file is gone, Rex may not read it,
  the phone has too little space, or the computer can't be reached. A folder that does not load says why in place of its entries:
  the computer can't be reached, with Retry, and the folder loads by itself once it is back; the
  pane closed; or the folder can't be opened, with Retry. The header then names that folder.
- Transfers run in the app's scope (`Transfers` in `AppGraph`), one after another, so they go on
  when the terminal screen closes, and the toast that says how one ended shows wherever the user
  is. Every terminal screen and the browser show the pill of the transfer under way. Its button
  stops that transfer and those that wait. The circle spins without a fill while the size is
  unknown, or when more bytes came than the size Rex gave, as for a file that grows while Rex
  reads it.
- A long press on a web link offers Open on host network next to Open link. It opens the page in
  Rax's own browser, whose requests leave from the computer, so `localhost` and names that only the
  computer's network knows load. The browser has the address, Reload and Close, and nothing else.
  A page that does not load is replaced by one line that names the address and the computer, with
  Retry. A certificate the phone does not trust asks before the page opens, because development
  servers often have one that only the computer trusts. A site's own sign-in, such as a router's,
  asks for a user and a password in a dialog. Only a challenge with the proxy's realm from the
  proxy's address gets the proxy's password. A file field opens the document picker. A link to a
  file that the page offers for saving, or that the WebView cannot show, saves it to the phone's
  Downloads like a file from Get files, with the pill and the toast. The file keeps the name its
  server gives, and the request carries the page's cookies. A file that the page makes itself, at
  a `blob:` or `data:` address, cannot be saved, and a toast says so.
- Each host's pages have their own cookies, storage, cache and service workers, so one computer's
  `localhost` does not get what another's stored (`BrowserData`). A WebView with profiles keeps a
  profile per host, and removing a host deletes its profile. An older WebView has one set of data
  for the app, and it is cleared when the browser opens for another host than the one before.
- Out of sight, the page's scripts and timers pause. After 30 s out of sight the proxy closes,
  which ends the page's connections and tunnels, and a new one opens when the browser shows again.
  The scripts start again once it is in place.
- Both are left out when the connected Rex is too old for them, and Open on host network also when
  the phone's WebView takes no proxy from an app.

## A wide screen

In a window at least 600dp wide and 480dp tall, such as a tablet, an open tab shows next to Home's
list, as in Rex's own apps.

- The list has one line per tab: its tile, its title and its directory. The open tab's row has a
  plate and the menu for pane, tab and session actions, so the tab has no top bar.
- Every pane of the tab shows at once, in Rex's layout, each in a rounded block in the terminal's
  colour on `RaxColors.backdrop`. The pane touched last gets the keys, and the others are fainter,
  as in Rex's windows. A floating pane has a shadow.
- There is no dock, so the panes reach down to the navigation bar. The key row comes with the
  keyboard. The text box stays open with its text while the keys move to another pane, also to a
  pane whose terminal has not drawn yet, and Send waits for that pane.
- A button at the top of the list hides it. A small bar over the first pane then has the button
  that shows it again, the tab's name with the tab switcher, and the menu.
- In a window narrower than 840dp the list opens over the tab, on a dim, and closes when a tab is
  picked.
- Another tab from the list takes the place of the open one, and the list stays as it is.
