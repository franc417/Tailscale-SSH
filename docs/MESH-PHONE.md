# Mesh Phone: a Linux desktop on the phone itself

`meshphone.py` runs **inside Termux** and gives the phone its own Linux desktop that the Mesh app can open like any other
desktop. It is the phone-side sibling of `meshd` (which sets up a computer).

```
Termux ── proot-distro ── Debian / Ubuntu / Fedora (or a container you already have)
                           ├─ a desktop of your choice (XFCE, LXQt, MATE, Openbox)
                           ├─ a TigerVNC server on 127.0.0.1:5901 (password only)
                           └─ sound through Termux's PulseAudio, so it plays from the phone
```

The Mesh app shows it through its own VNC viewer, so the trackpad, keyboard, zoom and pan are the ones it already has (see
*In the Mesh app* below).

## Install and set up (once)

In Termux:

```
pkg install -y python git
git clone https://github.com/franc417/Tailscale-SSH
cd Tailscale-SSH
python3 meshphone.py setup
```

`setup` makes a `meshphone` command, then walks through:

1. **Termux tools**: `proot-distro` and `pulseaudio`, if missing.
2. **Distribution**: any distribution you already have in proot-distro is offered first (whatever it is called, as long as
   it uses apt, pacman or dnf; both proot-distro 5's `containers/<name>` and the older layout are understood). To install
   a new one: Debian (recommended), Ubuntu or Fedora. An existing container is never installed again.
3. **Looking for a desktop** inside the distribution. This is the decision:
   - **A desktop is found** → *use it*, or *delete it and install another*. Deleting asks first and removes only the
     packages Mesh would install for that desktop (your files and settings in the home folder stay).
   - **None is found** → a numbered choice of XFCE (default), LXQt, MATE or Openbox.
   - KDE Plasma, GNOME, Cinnamon and LXDE are recognised when already there and can be used, but are not offered for
     install (they need systemd and a GPU, which proot does not have), and are never deleted automatically.
4. **Installing** the desktop plus the VNC server (the long part, several hundred MB), a user called `mesh`, a random
   8-character VNC password, and the start script.
5. **Trying it**: starts the desktop, waits until it answers on `127.0.0.1:5901`, stops it again.

Without a terminal (scripts, the app later) nothing is guessed: pass `--gui xfce|lxqt|mate|openbox|keep`, `--replace` to
delete what is there, and `--yes`.

## Commands

| command | what it does |
| --- | --- |
| `meshphone` / `meshphone status` | what is installed and running, with the same Tailscale line as `meshd` (`--json` for the app) |
| `meshphone setup` | the one-time setup above; safe to run again (keeps the distro and the password) |
| `meshphone gui` | only the desktop decision again: use it, or delete it and install another |
| `meshphone start` | start the desktop in the background and wait until it answers (`--size 1920x864`, `--dpi 140`) |
| `meshphone connect` | what the Mesh app calls: starts it if needed and prints `key=value` lines (`ready`, `host`, `port`, `secret`, `size`, `gui`) |
| `meshphone apps` | install programs in the distribution: `apps firefox`, `chromium` (Debian, not Ubuntu), `libreoffice`, `vlc`, `gimp`, `geany`, `terminal`; no names = a menu; `--list` |
| `meshphone share` | show the desktop on another computer through Remote Desktop: `share stop`, `share status`, `--lan`, `--install`, `--lines` |
| `meshphone doctor` | why programs crash on a phone, and what to switch off in Android |
| `meshphone stop` | stop it |
| `meshphone secret` | the VNC password the Mesh app needs (`--json`, `--new` to change it) |
| `meshphone logs` | what the VNC server and the desktop printed |
| `meshphone shell` | a terminal inside the distribution (`--root` for the admin user) |

`meshphone setup --dry-run` prints every command without running it. `--size WxH` sets the desktop's shape (default
1600x720); pick your phone screen's shape to get no black bars.

## Tailscale line

`meshphone status` shows `● Tailscale  connected  <name> · <account>` like `meshd`. On a phone the Tailscale **app** is what is
connected, and Termux cannot ask an app for its account, so the line shows the phone's own Tailscale address (100.x.y.z)
instead, and the account name only when a `tailscale` command exists in Termux. The desktop on this phone itself does not
need Tailscale (it only talks over 127.0.0.1); the line is there because Mesh reaches your computers through it.

## The desktop itself

- **Menus and apps:** the Applications / Places / System menu at the top and the clock appear. (On Ubuntu, MATE's panel was set to
  a layout that needs an applet that is not installed, so the top panel stayed empty and no apps could be reached. `meshphone start`
  now rewrites its start script every time and, once, resets that layout to MATE's plain one.)
- **Browser, terminal, office:** `meshphone apps` (above), or the **Install apps** button on the card. **Google Chrome** is on the
  list (Google has published an official 64-bit ARM Linux build since mid 2026; Debian and Ubuntu), so are Firefox, Chromium
  (Debian, Fedora, Arch) and LibreOffice. Firefox is set up light for a phone: one tab process, no sandbox, software drawing. The
  Terminal is under Applications → System Tools.
- **Background:** right-click the desktop → *Change Desktop Background*.
- **Speed:** window effects (the compositor) are switched off, which is the biggest saving for a desktop the CPU has to draw.
  In Mesh the **Quality** button sets the desktop's size (Fast 1280 / Balanced 1600 / Sharp 2000 / Native = every pixel of the
  screen), and has a Compression switch (ZRLE on = far fewer bytes, off = raw pixels). The pointer is drawn by Mesh itself so it
  follows the finger with no delay, and the bar shows `updates/s`, `KB/s` and the drawing time, so a slow desktop can be told from
  a slow phone.

## Show it on another computer: Remote Desktop

The card's **Share to a laptop (Remote Desktop)** button (or `meshphone share`) starts a Remote Desktop (RDP) server in the phone's
Linux. Windows has the client built in (press Windows+R, type `mstsc`), macOS has the Windows App, Linux has Remmina: nothing to
install on the other computer. The dialog shows the address (`100.x.y.z:3390`), the user (`mesh`) and the password.

- The desktop it shows is **its own session** and takes the size of the window you open it in (so it fits the laptop's screen at
  its own pixels); it is not a copy of the phone's screen. Use *Cast this screen* for an exact copy of the phone's screen.
- It listens on the phone's **Tailscale address only**, so the laptop needs Tailscale signed in to the same account. *Allow this
  Wi-Fi too* (`meshphone share --lan`) lets anyone on the same network who knows the password in: stop sharing when done.
- First time it installs the server (`xrdp`, a few minutes, in Termux). Debian, Ubuntu and Fedora; not Arch (not in its packages).
- Do not use the phone's own desktop and the Remote Desktop one for the same program at once (both are the same Linux user).
- Tested here: the generated setup against a real xrdp + a FreeRDP client (login, the MATE desktop with working menus). Not yet run
  inside proot on a phone, and the speed there is up to the phone's CPU: it draws every pixel, whichever way it is shown.

## Cast this screen

The **Cast this screen** button opens Android's own casting (Miracast / Smart View). On a Windows laptop add the *Wireless Display*
optional feature once (Settings → System → Projecting to this PC). Nothing in Mesh encodes the picture for this.

## Programs that crash ("Gah. Your tab just crashed.")

Android 12 and later ends a program's helper processes when the phone as a whole has more than about 32, and a desktop has dozens.
Turn it off once: Developer options → *Disable child process restrictions* (the card's "A program keeps crashing?" opens it), and set
Termux's battery use to unrestricted. `meshphone doctor` says what it finds and how to see why one program stopped.

## Security

The VNC server listens on **127.0.0.1 only** and requires the password, because every app on a phone can reach loopback.
The password is in `~/.config/meshphone/vnc.secret` (mode 600) in Termux and is given to the distro on stdin, never as a
command-line argument. The sound server accepts anonymous connections from 127.0.0.1 only.

## Android will fight you (Termux in the background)

A desktop that keeps running while you use other apps needs Android to leave Termux alone: set Termux's battery use to
*unrestricted*, allow it to autostart (on Xiaomi/HyperOS this is a separate switch), and turn off the developer option
that limits child processes (or run the `adb` command Termux's wiki documents for it). `meshphone start` also takes
Termux's wake lock. None of this is verified on a specific phone yet.

## Tested

- Unit tests (`tests/test_meshphone.py`): probing, the desktop decision (found/none/replace/flags/no terminal), package
  scripts, the whole setup flow against a fake machine, start/stop/status/secret.
- The generated `session.sh` is run for real when `Xtigervnc`, `xterm` and `dbus-launch` are installed (they were when
  this was written; the test skips itself without them): it starts, answers the VNC handshake, and ends and cleans up
  when the VNC server is stopped.
- Checked on Ubuntu: the Debian-family package names exist, `vncpasswd -f` reads stdin, `Xtigervnc -localhost` binds
  loopback only and offers only password authentication.
- **Not yet run on a phone.** `proot-distro` behaviour, Arch and Fedora package names, and the Android limits above are
  from documentation and need a real run: paste the output of `meshphone setup` and `meshphone logs` if anything fails.

## In the Mesh app: the "This phone" card

The top card of the Mesh app opens the desktop of this phone: landscape, full screen, with the same trackpad (Trackpad, Touch
and Auto pointer modes), floating keyboard, pinch zoom, Pan, Select and Fit/Fill/Zoom as a computer's desktop. What happens:

1. Mesh checks that **Termux** is installed and that Mesh may **run commands in Termux** (Android asks once).
2. It asks Termux to run `meshphone connect`: that starts the desktop if it is not running and answers with the address and the
   password (so nothing is typed). If `meshphone` is older, Mesh first runs `git pull` in the Termux clone and asks again.
3. If nothing is set up yet, a button opens Termux and runs the one-time setup there (`pkg install`, clone, `meshphone setup`),
   where you pick the Linux and the desktop. Come back to Mesh when it says it works.
4. Mesh connects with its own VNC client to `127.0.0.1:5901`, and asks the desktop to take **the shape of your phone's screen**
   (for example 1600x720), so nothing is letterboxed.
5. **Stop desktop** in the top bar stops it (battery); Close leaves it running so opening again is instant.

The sound is not Mesh's job: PulseAudio in Termux plays it from the phone, so this card has no sound choice and no *Input only*.

If Termux refuses the command, the screen says so and gives the one line to paste into Termux (`allow-external-apps=true`), after
which Termux must be closed and opened again.

The VNC client (`android/mesh-core/.../vnc`) is plain Kotlin: RFB 3.3/3.7/3.8, password login, Raw and CopyRect pictures (cheap on
127.0.0.1), the desktop-resize messages, keyboard and pointer. It is tested against a scripted server and, in CI and here, against
a real TigerVNC (`Xtigervnc`): login, colours in the right channels, a resize, a wrong password.

## What is not built yet

1. **Starting after a restart** without opening Mesh first (Termux:Boot); today the first tap on *Open desktop* starts it.
2. Faster pictures (ZRLE) if Raw turns out too heavy for a busy desktop on the phone's CPU.
3. Clipboard between Android and the desktop (the client already receives it).
4. A native chooser for the distro and the desktop inside Mesh (today they are asked in Termux's setup).
5. **None of the Mesh app part has run on a phone yet**: it compiles and its protocol is tested, but the screen, the permission
   flow and Termux's answer have only been checked in CI. Tell me what you see.
