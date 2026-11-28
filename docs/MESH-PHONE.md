# Mesh Phone: a Linux desktop on the phone itself

`meshphone.py` runs **inside Termux** and gives the phone its own Linux desktop that the Mesh app can open like any other
desktop. It is the phone-side sibling of `meshd` (which sets up a computer).

```
Termux ── proot-distro ── Debian / Ubuntu / Fedora (or a container you already have)
                           ├─ a desktop of your choice (XFCE, LXQt, MATE, Openbox)
                           ├─ a TigerVNC server on 127.0.0.1:5901 (password only)
                           └─ sound through Termux's PulseAudio, so it plays from the phone
```

The Mesh app will show it through its own VNC viewer, so the trackpad, keyboard, zoom and pan are the ones you already
have (that part is not built yet, see *What is not built yet*).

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

## What is not built yet

1. A **"This phone" card in the Mesh app** that asks Termux to run `meshphone start` (Termux's `RUN_COMMAND` intent) and
   hands the VNC password over, so nothing is typed.
2. The **VNC viewer inside Mesh**, reusing the trackpad, keyboard, zoom and pan; the desktop resized to the phone's shape
   (VNC can resize the screen on the fly).
3. **Start after a restart** (Termux:Boot) and keeping it alive.
4. The card hides *Input only* and the sound choice: the sound is always the phone's.
