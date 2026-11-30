#!/usr/bin/env python3
"""meshphone - Mesh Phone: a Linux desktop on this phone, for the Mesh app. Runs inside Termux.

    meshphone setup       one-time: Linux distro + a desktop of your choice + VNC server + sound, all inside Termux
    meshphone gui         look at the desktop(s) in the distro: use the one found, delete it and install another, or pick one
    meshphone start       start the desktop in the background (the Mesh app will talk to 127.0.0.1:5901)
    meshphone connect     for the Mesh app: start it if needed, print how to reach it (key=value lines)
    meshphone share       share the desktop with a laptop through Remote Desktop (Windows: Windows+R, mstsc); share stop ends it
    meshphone apps        install programs: a browser (Firefox, Chromium), LibreOffice, VLC, GIMP, an editor ...
    meshphone stop        stop it
    meshphone status      what is installed and what is running (--json for the app)
    meshphone secret      the one-time password the Mesh app needs for the desktop (--json, --new)
    meshphone logs        what the desktop printed
    meshphone shell       a terminal inside the distro (--root for the admin user)

Standard library only. The Linux side runs as an ordinary user (`mesh`) inside proot-distro; nothing needs root on the phone.
The desktop is a TigerVNC server that listens on 127.0.0.1 only and wants the password that `meshphone secret` prints.
"""

import argparse
import json
import os
import re
import secrets
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import time
from dataclasses import dataclass, field
from typing import Callable, Dict, List, Optional, Tuple

APP = "meshphone"
TITLE = "Mesh Phone"
VERSION = "0.1"
USER = "mesh"                       # the ordinary user the desktop runs as inside the distro
DISPLAY_NUM = 1
PORT = 5900 + DISPLAY_NUM           # VNC port; the Mesh app connects to 127.0.0.1:PORT
DEFAULT_SIZE = "1600x720"
DEFAULT_DPI = 120
RECOMMENDED_GUI = "xfce"
SECRET_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"   # no look-alikes (VNC only uses the first 8)
SECRET_LENGTH = 8


class Fail(Exception):
    """Something the person has to fix or answer; printed as one line, exit code 1."""


# ---------------------------------------------------------------- what can be installed

@dataclass(frozen=True)
class Distro:
    alias: str          # the container's name in proot-distro
    title: str
    pm: str = ""        # apt | pacman | dnf; empty = learned by looking inside
    note: str = ""


# What setup can install by name. A container you already have works whatever it is called, as long as it uses apt, pacman or dnf
# (an Arch Linux ARM container made another way is fine; Docker's own Arch image is not built for phones, so it is not offered).
DISTROS: List[Distro] = [
    Distro("debian", "Debian", "apt", "recommended: the most tried for desktops on a phone"),
    Distro("ubuntu", "Ubuntu", "apt", "same packages as Debian, a little bigger"),
    Distro("fedora", "Fedora", "dnf", "fewer people have tried it in proot"),
]


@dataclass(frozen=True)
class Gui:
    key: str
    title: str
    note: str
    session: str                              # the command that starts this desktop
    bins: Tuple[str, ...]                     # the desktop counts as installed when one of these is on PATH
    packages: Dict[str, Tuple[str, ...]] = field(default_factory=dict)   # per package manager; empty = we do not install or remove it


GUIS: List[Gui] = [
    Gui("xfce", "XFCE", "recommended: light, complete, easy on a phone", "startxfce4", ("startxfce4", "xfce4-session"), {
        "apt": ("xfce4", "xfce4-terminal"),
        "pacman": ("xfce4", "xfce4-terminal"),
        "dnf": ("xfce4-session", "xfwm4", "xfce4-panel", "xfdesktop", "xfce4-settings", "xfce4-terminal", "Thunar"),
    }),
    Gui("lxqt", "LXQt", "the lightest full desktop", "startlxqt", ("startlxqt", "lxqt-session"), {
        "apt": ("lxqt-core", "openbox", "qterminal", "pcmanfm-qt"),
        "pacman": ("lxqt", "openbox"),
        "dnf": ("lxqt-session", "lxqt-panel", "lxqt-config", "lxqt-runner", "pcmanfm-qt", "qterminal", "openbox"),
    }),
    Gui("mate", "MATE", "classic and familiar, a little heavier", "mate-session", ("mate-session",), {
        "apt": ("mate-desktop-environment-core", "mate-terminal"),
        "pacman": ("mate",),
    }),
    Gui("openbox", "Openbox", "only windows and a panel: the lightest, no settings app", "openbox-session", ("openbox-session",), {
        "apt": ("openbox", "tint2", "xterm", "pcmanfm"),
        "pacman": ("openbox", "tint2", "xterm", "pcmanfm"),
        "dnf": ("openbox", "tint2", "xterm", "pcmanfm"),
    }),
    # Known so a desktop that is already there is recognised and can be used, but too heavy for proot (they want systemd and a GPU) to offer.
    Gui("kde", "KDE Plasma", "found only: needs systemd and a GPU, so it is not offered", "startplasma-x11", ("startplasma-x11",)),
    Gui("gnome", "GNOME", "found only: needs systemd and a GPU, so it is not offered", "gnome-session", ("gnome-session",)),
    Gui("cinnamon", "Cinnamon", "found only: not offered", "cinnamon-session", ("cinnamon-session",)),
    Gui("lxde", "LXDE", "found only: not offered", "startlxde", ("startlxde",)),
]
GUI_BY_KEY = {g.key: g for g in GUIS}

BASE_PACKAGES: Dict[str, Tuple[str, ...]] = {
    "apt": ("tigervnc-standalone-server", "tigervnc-common", "tigervnc-tools", "dbus-x11", "pulseaudio-utils",
            "x11-xserver-utils", "xauth", "fonts-dejavu-core"),
    "pacman": ("tigervnc", "dbus", "libpulse", "xorg-xauth", "xorg-xrandr", "ttf-dejavu"),
    "dnf": ("tigervnc-server", "dbus-x11", "pulseaudio-utils", "xorg-x11-xauth", "xrandr", "dejavu-sans-fonts"),
}
PM_NAMES = {"apt-get": "apt", "pacman": "pacman", "dnf": "dnf"}


def offered(pm: str) -> List[Gui]:
    return [g for g in GUIS if g.packages.get(pm)]


# ---------------------------------------------------------------- look: black and white like the app

_ANSI = re.compile(r"\x1b\[[0-9;]*m")


def visible_len(text: str) -> int:
    return len(_ANSI.sub("", text))


class Style:
    def __init__(self, color: bool) -> None:
        self.color = color

    def _w(self, code: str, text: str) -> str:
        return f"\x1b[{code}m{text}\x1b[0m" if self.color else text

    def bold(self, text: str) -> str:
        return self._w("1", text)

    def dim(self, text: str) -> str:
        return self._w("2", text)

    def ok(self, text: str) -> str:
        return self._w("38;5;114", text)

    def bad(self, text: str) -> str:
        return self._w("38;5;210", text)


def use_color(stream=None, environ=os.environ) -> bool:
    stream = stream or sys.stdout
    return bool(getattr(stream, "isatty", lambda: False)()) and "NO_COLOR" not in environ and environ.get("TERM") != "dumb"


def box(lines: List[str], style: Style, width: int = 0) -> str:
    inner = max([visible_len(line) for line in lines] + [width - 4, 0])
    out = [style.dim("╭" + "─" * (inner + 2) + "╮")]
    for line in lines:
        out.append(style.dim("│") + " " + line + " " * (inner - visible_len(line)) + " " + style.dim("│"))
    out.append(style.dim("╰" + "─" * (inner + 2) + "╯"))
    return "\n".join(out)


# ---------------------------------------------------------------- the machine, in one place so tests can replace it

@dataclass
class Result:
    returncode: int = 0
    stdout: str = ""


def _short(arg: str) -> str:
    """A long script argument, cut to its first line for the dry-run printout."""
    return arg if len(arg) <= 120 and "\n" not in arg else arg.splitlines()[0][:100] + " ..."


class Sh:
    """Runs commands. `dry` prints them instead (every command then 'succeeds' with no output)."""

    def __init__(self, dry: bool = False, out: Callable[[str], None] = print) -> None:
        self.dry = dry
        self.out = out

    def run(self, args: List[str], input: Optional[str] = None, capture: bool = False) -> Result:
        if self.dry:
            self.out("  [dry run] " + " ".join(shlex.quote(_short(a)) for a in args))
            return Result(0, "")
        try:
            proc = subprocess.run(args, input=input, text=True, stdout=subprocess.PIPE if capture else None,
                                  stderr=subprocess.STDOUT if capture else None)
        except FileNotFoundError:
            return Result(127, f"{args[0]}: not found")
        return Result(proc.returncode, proc.stdout or "")

    def spawn(self, args: List[str], log_path: str) -> int:
        """Start a command that outlives us (its own session, output to a log) and return its pid."""
        if self.dry:
            self.out("  [dry run] (in the background) " + " ".join(shlex.quote(a) for a in args))
            return 0
        os.makedirs(os.path.dirname(log_path), exist_ok=True)
        with open(log_path, "ab") as log:
            proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        return proc.pid

    def which(self, name: str) -> Optional[str]:
        return shutil.which(name)


def rfb_banner(host: str, port: int, timeout: float = 1.5) -> str:
    """What a VNC server says first ('RFB 003.008'), or '' when nothing answers there."""
    try:
        with socket.create_connection((host, port), timeout=timeout) as s:
            s.settimeout(timeout)
            data = s.recv(12)
    except OSError:
        return ""
    text = data.decode("ascii", "replace").strip()
    return text if text.startswith("RFB ") else ""


def pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


@dataclass
class Paths:
    prefix: str     # Termux $PREFIX
    home: str       # Termux $HOME

    @classmethod
    def from_env(cls, environ=os.environ) -> "Paths":
        home = environ.get("HOME") or os.path.expanduser("~")
        return cls(environ.get("PREFIX") or "/data/data/com.termux/files/usr", home)

    @property
    def conf_dir(self) -> str:
        return os.path.join(self.home, ".config", APP)

    @property
    def state_file(self) -> str:
        return os.path.join(self.conf_dir, "state.json")

    @property
    def secret_file(self) -> str:
        return os.path.join(self.conf_dir, "vnc.secret")

    @property
    def start_log(self) -> str:
        return os.path.join(self.conf_dir, "start.log")

    @property
    def outer_pid_file(self) -> str:
        return os.path.join(self.conf_dir, "session-outer.pid")

    @property
    def distro_root(self) -> str:
        return os.path.join(self.prefix, "var", "lib", "proot-distro")

    def rootfs(self, alias: str) -> str:
        """proot-distro 5 keeps containers/<name>/rootfs; older versions installed-rootfs/<name>. The one that exists, else the new place."""
        new = os.path.join(self.distro_root, "containers", alias, "rootfs")
        old = os.path.join(self.distro_root, "installed-rootfs", alias)
        return old if not os.path.isdir(new) and os.path.isdir(old) else new

    def user_dir(self, alias: str, user: str = USER) -> str:
        """The folder the desktop keeps its files in, seen from Termux (it is just a folder inside the distro's root)."""
        return os.path.join(self.rootfs(alias), "home", user, ".meshphone")

    def launcher(self) -> str:
        return os.path.join(self.prefix, "bin", APP)


# ---------------------------------------------------------------- answering questions

class Asker:
    """Numbered menus and yes/no questions. Without a terminal it never guesses: --yes takes the default, otherwise it says what flag to pass."""

    def __init__(self, interactive: bool, assume_yes: bool = False, read: Callable[[str], str] = input,
                 write: Callable[[str], None] = print, style: Optional[Style] = None) -> None:
        self.interactive = interactive
        self.assume_yes = assume_yes
        self.read = read
        self.write = write
        self.style = style or Style(False)

    def choose(self, title: str, options: List[Tuple[str, str]], default: int = 0, hint: str = "") -> int:
        if not self.interactive:
            if self.assume_yes:
                return default
            raise Fail(f"{title} needs an answer: run {APP} in a terminal" + (f" or pass {hint}" if hint else ""))
        self.write("")
        self.write(" " + self.style.bold(title))
        for i, (label, note) in enumerate(options, 1):
            tag = self.style.dim("  (default)") if i - 1 == default else ""
            self.write(f"   {i}) {label}" + (self.style.dim("  " + note) if note else "") + tag)
        while True:
            try:
                answer = self.read(f" Choose 1-{len(options)} [{default + 1}]: ").strip()
            except EOFError:
                raise Fail("no answer given")
            if not answer:
                return default
            if answer.isdigit() and 1 <= int(answer) <= len(options):
                return int(answer) - 1
            self.write(self.style.bad("   Type one of the numbers."))

    def choose_many(self, title: str, options: List[Tuple[str, str]], hint: str = "") -> List[int]:
        """Several of the options: the numbers are typed separated by spaces; nothing typed = none."""
        if not self.interactive:
            raise Fail(f"{title} needs an answer: run {APP} in a terminal" + (f" or pass {hint}" if hint else ""))
        self.write("")
        self.write(" " + self.style.bold(title))
        for i, (label, note) in enumerate(options, 1):
            self.write(f"   {i}) {label}" + (self.style.dim("  " + note) if note else ""))
        while True:
            try:
                answer = self.read(f" Numbers separated by spaces, or Enter for none: ").strip()
            except EOFError:
                raise Fail("no answer given")
            if not answer:
                return []
            parts = answer.replace(",", " ").split()
            if all(p.isdigit() and 1 <= int(p) <= len(options) for p in parts):
                return sorted({int(p) - 1 for p in parts})
            self.write(self.style.bad(f"   Type numbers from 1 to {len(options)}."))

    def confirm(self, question: str, default: bool = False, hint: str = "") -> bool:
        """For things that cannot be undone: --yes counts as an answer, a missing terminal does not."""
        if self.assume_yes:
            return True
        if not self.interactive:
            raise Fail(f"{question} needs an answer: run {APP} in a terminal" + (f" or pass {hint}" if hint else ""))
        suffix = "[Y/n]" if default else "[y/N]"
        try:
            answer = self.read(f" {question} {suffix} ").strip().lower()
        except EOFError:
            raise Fail("no answer given")
        if not answer:
            return default
        return answer in ("y", "yes")


# ---------------------------------------------------------------- looking inside the distro

def probe_script() -> str:
    """Plain sh that prints key=value lines: which package manager, which desktops, which VNC pieces."""
    lines = [
        'has() { command -v "$1" >/dev/null 2>&1; }',
        'if [ -r /etc/os-release ]; then . /etc/os-release; echo "os=${ID:-unknown}"; fi',
        'for pm in apt-get pacman dnf; do has "$pm" && echo "pm=$pm"; done',
    ]
    for g in GUIS:
        cond = " || ".join(f"has {shlex.quote(b)}" for b in g.bins)
        lines.append(f"if {cond}; then echo gui={g.key}; fi")
    lines += [
        'if has Xtigervnc; then echo xvnc=Xtigervnc; elif has Xvnc; then echo xvnc=Xvnc; fi',
        'if has vncpasswd || has tigervncpasswd; then echo vncpasswd=1; fi',
        'has dbus-launch && echo dbus=1',
        'has xrdp && has xrdp-sesman && echo xrdp=1',
        f'if id {USER} >/dev/null 2>&1; then echo user=1; fi',
        'true',
    ]
    return "\n".join(lines)


@dataclass
class Probe:
    os_id: str = ""
    pms: List[str] = field(default_factory=list)
    guis: List[str] = field(default_factory=list)
    xvnc: str = ""
    vncpasswd: bool = False
    dbus: bool = False
    xrdp: bool = False
    user: bool = False

    @property
    def pm(self) -> str:
        return self.pms[0] if self.pms else ""

    def found_guis(self) -> List[str]:
        """Desktops present, in our table order. Openbox alone is usually just what another desktop depends on, so it only counts when it is the only one."""
        found = [g.key for g in GUIS if g.key in self.guis]
        if "openbox" in found and len(found) > 1:
            found.remove("openbox")
        return found

    @property
    def base_ready(self) -> bool:
        return bool(self.xvnc) and self.vncpasswd and self.dbus


def parse_probe(text: str) -> Probe:
    p = Probe()
    for line in text.splitlines():
        key, _, value = line.strip().partition("=")
        value = value.strip()
        if key == "os":
            p.os_id = value
        elif key == "pm" and value in PM_NAMES:
            p.pms.append(PM_NAMES[value])
        elif key == "gui" and value in GUI_BY_KEY:
            p.guis.append(value)
        elif key == "xvnc":
            p.xvnc = value
        elif key == "vncpasswd":
            p.vncpasswd = value == "1"
        elif key == "dbus":
            p.dbus = value == "1"
        elif key == "xrdp":
            p.xrdp = value == "1"
        elif key == "user":
            p.user = value == "1"
    return p


# ---------------------------------------------------------------- choosing: which distro, which desktop

def parse_size(text: str) -> str:
    m = re.fullmatch(r"(\d{3,5})x(\d{3,5})", text.strip().lower())
    if not m or not (320 <= int(m.group(1)) <= 8192 and 200 <= int(m.group(2)) <= 8192):
        raise Fail(f"'{text}' is not a screen size; write it like {DEFAULT_SIZE}")
    return f"{int(m.group(1))}x{int(m.group(2))}"


def known_distro(alias: str) -> Distro:
    return next((d for d in DISTROS if d.alias == alias), Distro(alias, alias, "", "already installed"))


def pick_distro(wanted: Optional[str], state: dict, installed: List[str], asker: Asker) -> Distro:
    by_alias = {d.alias: d for d in DISTROS}
    if wanted:
        if wanted in installed:
            return known_distro(wanted)
        if wanted in by_alias:
            return by_alias[wanted]
        raise Fail(f"'{wanted}' is not installed and cannot be installed by that name; installable: " + ", ".join(by_alias)
                   + ("; installed: " + ", ".join(installed) if installed else ""))
    last = state.get("distro")
    if last and last in installed:
        return known_distro(last)
    if installed:
        options = [(f"Use {name}", "already installed") for name in installed] + [("Install another distribution", "")]
        i = asker.choose("A Linux distribution is already installed:", options, 0, "--distro NAME")
        if i < len(installed):
            return known_distro(installed[i])
    options = [(d.title, d.note) for d in DISTROS]
    return DISTROS[asker.choose("Which Linux distribution?", options, 0, "--distro " + "|".join(by_alias))]


@dataclass
class GuiPlan:
    use: str                                  # the desktop the session will start
    install: bool = False                     # it has to be installed first
    remove: List[str] = field(default_factory=list)   # desktops to delete first
    leave: List[str] = field(default_factory=list)    # found, but we cannot remove them automatically


def plan_gui(found: List[str], pm: str, gui_flag: Optional[str], replace: bool, asker: Asker) -> GuiPlan:
    """The decision the person asked for: use what is there, or delete it and install another; nothing there = choose one."""
    can_offer = offered(pm)
    if not can_offer:
        raise Fail(f"no desktop can be installed through '{pm}' yet")
    removable = [k for k in found if GUI_BY_KEY[k].packages.get(pm)]
    leave = [k for k in found if k not in removable]

    def pick_new(prompt: str) -> str:
        i = asker.choose(prompt, [(g.title, g.note) for g in can_offer],
                         next((n for n, g in enumerate(can_offer) if g.key == RECOMMENDED_GUI), 0),
                         "--gui " + "|".join(g.key for g in can_offer))
        return can_offer[i].key

    if gui_flag:
        if gui_flag == "keep":
            if not found:
                raise Fail("--gui keep: no desktop was found in the distribution")
            return GuiPlan(use=found[0])
        if gui_flag not in {g.key for g in can_offer}:
            raise Fail(f"--gui {gui_flag}: choose one of " + ", ".join(g.key for g in can_offer) + " or keep")
        if gui_flag in found:
            return GuiPlan(use=gui_flag)
        return GuiPlan(use=gui_flag, install=True, remove=removable if replace else [], leave=leave if replace else [])

    if not found:
        return GuiPlan(use=pick_new("No desktop is installed yet. Which one do you want?"), install=True)

    if not replace:
        names = [GUI_BY_KEY[k].title for k in found]
        options = [(f"Use {GUI_BY_KEY[k].title}", "already installed") for k in found]
        options.append((f"Delete {' and '.join(names)} and install another", ""))
        i = asker.choose("A desktop is already installed: " + ", ".join(names), options, 0,
                         "--gui keep, or --replace to delete it and install another")
        if i < len(found):
            return GuiPlan(use=found[i])
    return GuiPlan(use=pick_new("Which desktop do you want instead?"), install=True, remove=removable, leave=leave)


# ---------------------------------------------------------------- package manager commands (run inside the distro, as root)

def _pacman_prefix() -> str:
    return 'O=""; pacman --help 2>&1 | grep -q -- --disable-sandbox && O=--disable-sandbox; '


def pm_install_script(pm: str, packages: List[str]) -> str:
    pkgs = " ".join(shlex.quote(p) for p in packages)
    if pm == "apt":
        return f"export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y {pkgs}"
    if pm == "pacman":
        return _pacman_prefix() + f"pacman $O -Syu --noconfirm --needed {pkgs}"
    if pm == "dnf":
        return f"dnf install -y {pkgs}"
    raise Fail(f"package manager '{pm}' is not supported")


def pm_remove_script(pm: str, packages: List[str]) -> str:
    pkgs = " ".join(shlex.quote(p) for p in packages)
    if pm == "apt":
        return f"export DEBIAN_FRONTEND=noninteractive; apt-get purge -y {pkgs} && apt-get autoremove -y --purge"
    if pm == "pacman":
        return _pacman_prefix() + f"pacman $O -Rns --noconfirm {pkgs}"
    if pm == "dnf":
        return f"dnf remove -y {pkgs}"
    raise Fail(f"package manager '{pm}' is not supported")


def create_user_script() -> str:
    return f"id {USER} >/dev/null 2>&1 || useradd -m -s /bin/bash {USER}"


def write_session_script_command() -> str:
    """Reads the start script on stdin and stores it in the desktop user's home."""
    return 'mkdir -p "$HOME/.meshphone" && cat > "$HOME/.meshphone/session.sh" && chmod 755 "$HOME/.meshphone/session.sh"'


def set_password_script() -> str:
    """Reads the password on stdin, so it never shows up in a process list."""
    return ('mkdir -p "$HOME/.vnc" && P=$(command -v vncpasswd || command -v tigervncpasswd) && [ -n "$P" ] '
            '&& "$P" -f > "$HOME/.vnc/passwd" && chmod 600 "$HOME/.vnc/passwd"')


# Run inside the desktop's own session bus right before the desktop starts. The picture is drawn by the phone's CPU, so window effects
# (shadows, fading, a compositor) only double the work: they are off.
PRESTART: Dict[str, str] = {
    "mate": """# Ubuntu points MATE at a panel layout that needs applets which are not installed: the panel then stays empty and there is no
# Applications menu. Once, forget that layout; always use MATE's own plain one (menus, clock, window list).
if [ ! -f "$DIR/panel-v2" ]; then
  gsettings reset-recursively org.mate.panel 2>/dev/null
  touch "$DIR/panel-v2"
fi
gsettings set org.mate.panel default-layout default 2>/dev/null
gsettings set org.mate.Marco.general compositing-manager false 2>/dev/null
""",
    "xfce": """XFWM="$HOME/.config/xfce4/xfconf/xfce-perchannel-xml"
if [ ! -f "$XFWM/xfwm4.xml" ]; then
  mkdir -p "$XFWM"
  cat > "$XFWM/xfwm4.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
  </property>
</channel>
XML
fi
""",
}


def session_script(size: str = DEFAULT_SIZE, dpi: int = DEFAULT_DPI, session: str = "startxfce4", gui: str = "") -> str:
    """Runs inside the distro as the desktop user, in the foreground: VNC server, then the desktop; when the desktop ends the VNC server goes too."""
    prestart = PRESTART.get(gui, "")
    return f"""#!/bin/sh
# Mesh Phone desktop session. Written by meshphone; changes here are overwritten.
DIR="$HOME/.meshphone"
NUM={DISPLAY_NUM}
PORT=$((5900 + NUM))
SIZE="${{MESH_SIZE:-{size}}}"
DPI="${{MESH_DPI:-{dpi}}}"
SESSION="${{MESH_SESSION:-{session}}}"
if [ "$1" = desktop ]; then
  # Second half, started by the first one inside a fresh D-Bus session: settings first, then the desktop itself.
  export LIBGL_ALWAYS_SOFTWARE=1 NO_AT_BRIDGE=1 MOZ_FAKE_NO_SANDBOX=1 MOZ_DISABLE_CONTENT_SANDBOX=1 MOZ_DISABLE_GMP_SANDBOX=1 MOZ_DISABLE_RDD_SANDBOX=1 MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1 MOZ_DISABLE_UTILITY_SANDBOX=1
{prestart}  exec $SESSION
fi
XVNC=$(command -v Xtigervnc || command -v Xvnc)
[ -n "$XVNC" ] || {{ echo "no VNC server is installed in this distribution" >&2; exit 2; }}
mkdir -p "$DIR"
cleanup() {{
  [ -f "$DIR/xvnc.pid" ] && kill "$(cat "$DIR/xvnc.pid")" 2>/dev/null
  rm -f "$DIR/xvnc.pid" "$DIR/session.pid" "/tmp/.X$NUM-lock" "/tmp/.X11-unix/X$NUM"
}}
trap cleanup EXIT INT TERM
rm -f "/tmp/.X$NUM-lock" "/tmp/.X11-unix/X$NUM"
export XDG_RUNTIME_DIR="${{XDG_RUNTIME_DIR:-/tmp/runtime-$(id -u)}}"
mkdir -p "$XDG_RUNTIME_DIR" && chmod 700 "$XDG_RUNTIME_DIR"
export LANG="${{LANG:-C.UTF-8}}" PULSE_SERVER=127.0.0.1
"$XVNC" ":$NUM" -geometry "$SIZE" -depth 24 -dpi "$DPI" -rfbport "$PORT" -localhost \\
  -SecurityTypes VncAuth -PasswordFile "$HOME/.vnc/passwd" -AlwaysShared >"$DIR/xvnc.log" 2>&1 &
echo $! > "$DIR/xvnc.pid"
i=0
while [ ! -S "/tmp/.X11-unix/X$NUM" ] && [ "$i" -lt 100 ]; do sleep 0.1; i=$((i + 1)); done
export DISPLAY=":$NUM"
echo $$ > "$DIR/session.pid"
dbus-launch --exit-with-session sh "$0" desktop >"$DIR/session.log" 2>&1
"""


# ---------------------------------------------------------------- state, secret, files

def load_state(paths: Paths) -> dict:
    try:
        with open(paths.state_file, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def save_state(paths: Paths, state: dict) -> None:
    os.makedirs(paths.conf_dir, exist_ok=True)
    tmp = paths.state_file + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2, sort_keys=True)
    os.replace(tmp, paths.state_file)


def new_secret() -> str:
    return "".join(secrets.choice(SECRET_ALPHABET) for _ in range(SECRET_LENGTH))


def read_secret(paths: Paths) -> str:
    try:
        with open(paths.secret_file, "r", encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return ""


def write_secret(paths: Paths, secret: str) -> None:
    os.makedirs(paths.conf_dir, exist_ok=True)
    fd = os.open(paths.secret_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(secret + "\n")


def read_pid(path: str) -> int:
    try:
        with open(path, "r", encoding="utf-8") as f:
            return int(f.read().strip() or 0)
    except (OSError, ValueError):
        return 0


# ---------------------------------------------------------------- everything the commands need, in one object

@dataclass
class Deps:
    sh: object
    paths: Paths
    asker: Asker
    style: Style = field(default_factory=lambda: Style(False))
    out: Callable[[str], None] = print
    sleep: Callable[[float], None] = time.sleep
    banner: Callable[[str, int, float], str] = rfb_banner
    alive: Callable[[int], bool] = pid_alive
    kill: Callable[[int, int], None] = os.kill
    environ: dict = field(default_factory=lambda: dict(os.environ))
    read_file: Callable[[str], str] = lambda path: open(path, encoding="utf-8").read()

    def step(self, text: str) -> None:
        self.out("")
        self.out(" " + self.style.bold("● " + text))

    def say(self, text: str) -> None:
        self.out("   " + text)

    @property
    def dry(self) -> bool:
        return bool(getattr(self.sh, "dry", False))


def in_distro(d: Deps, alias: str, script: str, user: Optional[str] = None, capture: bool = False,
              input: Optional[str] = None) -> Result:
    args = ["proot-distro", "login", alias] + (["--user", user] if user else []) + ["--", "sh", "-c", script]
    return d.sh.run(args, input=input, capture=capture)


def is_termux(environ: dict) -> bool:
    return "com.termux" in environ.get("PREFIX", "") or "TERMUX_VERSION" in environ


def installed_distros(paths: Paths) -> List[str]:
    """Every container that has a root filesystem, under whatever name it was given (both proot-distro layouts)."""
    names: List[str] = []
    for folder, sub in (("containers", "rootfs"), ("installed-rootfs", "")):
        base = os.path.join(paths.distro_root, folder)
        try:
            entries = sorted(os.listdir(base))
        except OSError:
            continue
        for name in entries:
            if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", name) and os.path.isdir(os.path.join(base, name, sub)) and name not in names:
                names.append(name)
    return names


# ---------------------------------------------------------------- start / stop / status

def sound_running(d: Deps) -> bool:
    return d.sh.run(["pulseaudio", "--check"]).returncode == 0


def start_sound(d: Deps) -> bool:
    if sound_running(d):
        return True
    d.sh.run(["pulseaudio", "--start", "--exit-idle-time=-1",
              "--load=module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1"])
    return sound_running(d)


def start_desktop(d: Deps, state: dict, size: Optional[str] = None, dpi: Optional[int] = None, wait: float = 45.0) -> bool:
    if not state.get("distro"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    alias, user = state["distro"], state.get("user", USER)
    if d.banner("127.0.0.1", PORT, 1.0):
        d.say("The desktop is already running.")
        return True
    if not d.dry and not os.path.isdir(d.paths.rootfs(alias)):
        raise Fail(f"the {alias} distribution is gone: run  {APP} setup")
    if not start_sound(d):
        d.say(d.style.dim("Sound could not be started (pulseaudio); the desktop will be silent."))
    if d.sh.which("termux-wake-lock"):
        d.sh.run(["termux-wake-lock"])
    size = size or state.get("size", DEFAULT_SIZE)
    dpi = dpi or state.get("dpi", DEFAULT_DPI)
    gui = GUI_BY_KEY.get(state.get("gui", ""))
    res = in_distro(d, alias, write_session_script_command(), user=user, capture=True,
                    input=session_script(size, dpi, state.get("session") or (gui.session if gui else "startxfce4"), state.get("gui", "")))
    if res.returncode != 0:
        raise Fail("could not write the start script inside the distro: " + (res.stdout.strip()[:200] or "proot-distro failed"))
    script = "/home/%s/.meshphone/session.sh" % user
    args = ["proot-distro", "login", alias, "--user", user, "--", "env", f"MESH_SIZE={size}", f"MESH_DPI={dpi}",
            f"MESH_SESSION={state.get('session', 'startxfce4')}", "sh", script]
    pid = d.sh.spawn(args, d.paths.start_log)
    if d.dry:
        return True
    os.makedirs(d.paths.conf_dir, exist_ok=True)
    with open(d.paths.outer_pid_file, "w", encoding="utf-8") as f:
        f.write(str(pid))
    waited = 0.0
    while waited < wait:
        if d.banner("127.0.0.1", PORT, 1.0):
            return True
        if not d.alive(pid):
            break
        d.sleep(1.0)
        waited += 1.0
    return False


def stop_desktop(d: Deps, state: dict) -> bool:
    """Ends the VNC server first (the desktop then ends by itself), then anything still there. True when nothing answers any more."""
    alias, user = state.get("distro", ""), state.get("user", USER)
    folder = d.paths.user_dir(alias, user) if alias else ""
    xvnc = read_pid(os.path.join(folder, "xvnc.pid")) if folder else 0
    session = read_pid(os.path.join(folder, "session.pid")) if folder else 0
    outer = read_pid(d.paths.outer_pid_file)

    def send(pid: int, sig: int) -> None:
        if pid and d.alive(pid):
            try:
                d.kill(pid, sig)
            except OSError:
                pass

    send(xvnc, signal.SIGTERM)
    for _ in range(8):
        if not any(d.alive(p) for p in (xvnc, session, outer) if p):
            break
        d.sleep(0.5)
    for pid in (session, outer):
        send(pid, signal.SIGTERM)
    d.sleep(0.2)
    for pid in (xvnc, session, outer):
        send(pid, signal.SIGKILL)
    for path in (d.paths.outer_pid_file,):
        try:
            os.remove(path)
        except OSError:
            pass
    return not d.banner("127.0.0.1", PORT, 1.0)


def _short_name(dns_name: str) -> str:
    return dns_name.split(".")[0] if dns_name else ""


def is_tailnet_ip(ip: str) -> bool:
    """Tailscale's addresses: 100.64.0.0/10."""
    m = re.fullmatch(r"100\.(\d{1,3})\.\d{1,3}\.\d{1,3}", ip.strip())
    return bool(m) and 64 <= int(m.group(1)) <= 127


def parse_fib_trie(text: str) -> List[str]:
    """The IPv4 addresses this phone itself has, from /proc/net/fib_trie (a '/32 host LOCAL' line follows each one)."""
    found: List[str] = []
    lines = text.splitlines()
    for i, line in enumerate(lines[:-1]):
        m = re.search(r"\|--\s+(\d+\.\d+\.\d+\.\d+)\s*$", line)
        if m and "/32 host LOCAL" in lines[i + 1] and m.group(1) not in found:
            found.append(m.group(1))
    return found


def parse_ip_addr(text: str) -> List[str]:
    """IPv4 addresses from `ip -4 addr` or `ifconfig` output."""
    return re.findall(r"inet (?:addr:)?(\d+\.\d+\.\d+\.\d+)", text)


def tailscale_summary(sh, read_file: Callable[[str], str] = lambda p: open(p, encoding="utf-8").read()) -> dict:
    """{"state": connected | off | unknown | missing, "ip", "name", "login", "how"}.

    On a computer meshd asks the `tailscale` command. A phone has the Tailscale app instead, which Termux cannot ask, so without the command
    this looks for the phone's own Tailscale address (100.x.y.z): enough to say whether the phone is on the tailnet, not whose account it is.
    """
    if sh.which("tailscale"):
        res = sh.run(["tailscale", "status", "--json"], capture=True)
        try:
            data = json.loads(res.stdout) if res.returncode == 0 else None
        except ValueError:
            data = None
        if isinstance(data, dict):
            me = data.get("Self") or {}
            login = ((data.get("User") or {}).get(str(me.get("UserID"))) or {}).get("LoginName") or ""
            ips = [i for i in (me.get("TailscaleIPs") or []) if ":" not in str(i)]
            state = data.get("BackendState") or "error"
            return {"state": "connected" if state == "Running" else "off", "ip": ips[0] if ips else "", "login": str(login),
                    "name": _short_name(str(me.get("DNSName") or me.get("HostName") or "")), "how": "tailscale command"}
    addresses: List[str] = []
    readable = False
    for args in (["ip", "-4", "-o", "addr"], ["ifconfig"]):
        if sh.which(args[0]):
            res = sh.run(args, capture=True)
            if res.returncode == 0 and res.stdout.strip():
                readable = True
                addresses += parse_ip_addr(res.stdout)
                break
    if not addresses:
        try:
            addresses = parse_fib_trie(read_file("/proc/net/fib_trie"))
            readable = readable or bool(addresses)
        except OSError:
            pass
    tail = next((a for a in addresses if is_tailnet_ip(a)), "")
    if tail:
        return {"state": "connected", "ip": tail, "login": "", "name": "", "how": "address on this phone"}
    return {"state": "off" if readable else "unknown", "ip": "", "login": "", "name": "", "how": "address on this phone"}


@dataclass
class Row:
    name: str
    level: str      # ok | bad | wait
    word: str
    detail: str = ""


def tailscale_row(ts: dict) -> Row:
    """Same line as meshd's. The phone's account is only known when the tailscale command is there; otherwise it is the phone's address."""
    if ts["state"] == "connected":
        who = " · ".join(x for x in (ts["name"] or ts["ip"], ts["login"]) if x)
        return Row("Tailscale", "ok", "connected", who or "on the tailnet")
    if ts["state"] == "off":
        return Row("Tailscale", "wait", "off", "open the Tailscale app on the phone and connect (the desktop on this phone does not need it)")
    return Row("Tailscale", "wait", "not seen", "Termux cannot see the Tailscale app here; connect it in the app (the desktop on this phone does not need it)")


def gather_rows(d: Deps, state: dict) -> List[Row]:
    rows: List[Row] = []
    which = d.sh.which
    missing = [p for p in ("proot-distro", "pulseaudio") if not which(p)]
    rows.append(Row("Termux tools", "ok" if not missing else "bad", "installed" if not missing else "missing",
                    "proot-distro, pulseaudio" if not missing else "missing: " + ", ".join(missing)))
    rows.append(tailscale_row(tailscale_summary(d.sh, d.read_file)))
    alias = state.get("distro", "")
    if not alias:
        rows.append(Row("Distribution", "wait", "not set up", f"run  {APP} setup"))
        return rows
    present = os.path.isdir(d.paths.rootfs(alias))
    rows.append(Row("Distribution", "ok" if present else "bad", alias if present else "gone", "" if present else f"run  {APP} setup"))
    gui = GUI_BY_KEY.get(state.get("gui", ""))
    rows.append(Row("Desktop", "ok" if gui else "wait", gui.title if gui else "none", state.get("session", "") if gui else f"run  {APP} gui"))
    snd = sound_running(d)
    rows.append(Row("Sound", "ok" if snd else "wait", "running" if snd else "stopped", "plays from the phone" if snd else f"starts with  {APP} start"))
    banner = d.banner("127.0.0.1", PORT, 1.0)
    rows.append(Row("Desktop session", "ok" if banner else "wait", "running" if banner else "stopped",
                    f"127.0.0.1:{PORT}  {state.get('size', DEFAULT_SIZE)}" if banner else f"start it with  {APP} start"))
    return rows


def render_status(rows: List[Row], style: Style) -> str:
    marks = {"ok": style.ok("●"), "bad": style.bad("●"), "wait": style.dim("○")}
    lines = [box([style.bold(TITLE) + style.dim(f"  ·  {APP} {VERSION}"), style.dim("a Linux desktop on this phone, for the Mesh app")], style, 56), ""]
    for row in rows:
        word = {"ok": style.ok, "bad": style.bad, "wait": style.dim}[row.level](f"{row.word:<11}")
        lines.append(f" {marks[row.level]} {style.bold(f'{row.name:<16}')}{word} {style.dim(row.detail)}")
    return "\n".join(lines)


# ---------------------------------------------------------------- sharing to a laptop: Remote Desktop (RDP), which Windows has built in

RDP_PORT = 3390          # not 3389: that one is Windows' own, and a phone cannot use ports below 1024 anyway
RDP_PACKAGES: Dict[str, Tuple[str, ...]] = {"apt": ("xrdp", "xorgxrdp", "dbus-x11"), "dnf": ("xrdp", "xorgxrdp", "dbus-x11")}
RDP_LAUNCHER = "/usr/local/bin/meshphone-rdp"
RDP_PID = "/run/meshphone-rdp.pid"


def rdp_config_script(bind: str, port: int = RDP_PORT) -> str:
    """As root in the distro: xrdp listens on [bind]:[port] only, and the desktop it starts is the same one meshphone starts for VNC."""
    return f"""set -e
INI=/etc/xrdp/xrdp.ini
mkdir -p /run/xrdp /var/run/xrdp /var/log/xrdp /usr/local/bin
chown xrdp:xrdp /run/xrdp /var/log/xrdp 2>/dev/null || true
sed -i -e '/^address=/d' -e '/^;address=/d' -e '0,/^port=/s|^port=.*|port=tcp://{bind}:{port}|' "$INI"
grep -q '^port=tcp://{bind}:{port}$' "$INI"
cat > /etc/xrdp/startwm.sh <<'XEOF'
#!/bin/sh
exec dbus-launch --exit-with-session sh "$HOME/.meshphone/session.sh" desktop
XEOF
chmod 755 /etc/xrdp/startwm.sh
cat > {RDP_LAUNCHER} <<'XEOF'
#!/bin/sh
# Mesh Phone: runs the Remote Desktop server in the foreground (no systemd here); stopping this stops it.
echo $$ > {RDP_PID}
trap 'kill 0' TERM INT
rm -f /run/xrdp/*.pid /var/run/xrdp/*.pid
xrdp-sesman --nodaemon &
sleep 1
xrdp --nodaemon &
wait
XEOF
chmod 755 {RDP_LAUNCHER}
"""


def rdp_password_script() -> str:
    """Reads the password on stdin: the desktop user's Linux password is what Remote Desktop asks for."""
    return f'read -r P && printf "%s:%s\\n" {USER} "$P" | chpasswd'


def rdp_stop_script() -> str:
    """As root: ends the server and the desktops it started, without needing pkill (small images have none)."""
    return ("for p in /proc/[0-9]*; do read -r c < \"$p/comm\" 2>/dev/null || continue; "
            "case \"$c\" in xrdp|xrdp-sesman|xrdp-chansrv|Xorg) kill \"${p#/proc/}\" 2>/dev/null;; esac; done; "
            f"[ -f {RDP_PID} ] && kill \"$(cat {RDP_PID})\" 2>/dev/null; rm -f {RDP_PID} /run/xrdp/*.pid; true")


def local_addresses(sh, read_file: Callable[[str], str] = lambda p: open(p, encoding="utf-8").read()) -> List[str]:
    """This phone's own IPv4 addresses (not 127.x), the tailnet one first."""
    found: List[str] = []
    for args in (["ip", "-4", "-o", "addr"], ["ifconfig"]):
        if sh.which(args[0]):
            res = sh.run(args, capture=True)
            if res.returncode == 0 and res.stdout.strip():
                found = parse_ip_addr(res.stdout)
                break
    if not found:
        try:
            found = parse_fib_trie(read_file("/proc/net/fib_trie"))
        except OSError:
            found = []
    found = [a for a in dict.fromkeys(found) if not a.startswith("127.") and not a.startswith("169.254.")]
    return sorted(found, key=lambda a: (not is_tailnet_ip(a), found.index(a)))


def port_open(host: str, port: int, timeout: float = 1.0) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def do_share(d: Deps, args) -> int:
    """Shares the Linux desktop with another computer through Remote Desktop (RDP): Windows, macOS and Linux all have a client for it,
    nothing to install on the other computer. `share` starts it, `share stop` ends it, `share status` says how it stands.
    With --lines the answer is key=value lines for the Mesh app."""
    action = args.action or "start"
    state = load_state(d.paths)
    if not state.get("distro") or not state.get("gui"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    alias, user = state["distro"], state.get("user", USER)

    def lines(**fields) -> int:
        for key, value in fields.items():
            print(f"{key}={str(value).replace(chr(10), ' ')}")
        return 0 if fields.get("ready") == "true" or fields.get("stopped") == "true" else 1

    def say(text: str) -> None:
        if not args.lines:
            d.out(text)

    if action == "stop":
        in_distro(d, alias, rdp_stop_script())
        say(" Sharing stopped.")
        return lines(stopped="true") if args.lines else 0
    quiet = Deps(d.sh, d.paths, d.asker, d.style, out=(lambda _t: None) if args.lines else d.out, sleep=d.sleep, banner=d.banner,
                 alive=d.alive, kill=d.kill, environ=d.environ, read_file=d.read_file)

    res = in_distro(d, alias, probe_script(), capture=True)
    if res.returncode != 0:
        return lines(ready="false", error=f"could not look inside {alias}: {res.stdout.strip()[:150] or 'proot-distro failed'}")
    probe = parse_probe(res.stdout)
    pm = probe.pm or state.get("pm", "")
    if pm not in RDP_PACKAGES:
        return lines(ready="false", error=f"Remote Desktop is not available through '{pm or 'this distribution'}': use Debian, Ubuntu or Fedora")
    if action == "status":
        up = port_open("127.0.0.1", RDP_PORT) or any(port_open(a, RDP_PORT) for a in local_addresses(d.sh, d.read_file))
        return lines(ready="true" if up else "false", installed="true" if probe.xrdp else "false", port=RDP_PORT,
                     error="" if up else "Remote Desktop sharing is not running")
    if not probe.xrdp:
        if not args.install:
            return lines(ready="false", install="true", error=f"the Remote Desktop server is not installed yet: run  {APP} share --install")
        d.step("Installing the Remote Desktop server")
        if in_distro(d, alias, pm_install_script(pm, list(RDP_PACKAGES[pm]))).returncode != 0:
            return lines(ready="false", error="the package manager could not install the Remote Desktop server; the output above says why")
    secret = read_secret(d.paths)
    if not secret:
        return lines(ready="false", setup="true", error=f"no password is saved: run  {APP} setup")
    # The start script the desktop session runs (also for VNC): written fresh, so it is always the current one.
    gui = GUI_BY_KEY.get(state.get("gui", ""))
    res = in_distro(d, alias, write_session_script_command(), user=user, capture=True,
                    input=session_script(state.get("size", DEFAULT_SIZE), state.get("dpi", DEFAULT_DPI),
                                         state.get("session") or (gui.session if gui else "startxfce4"), state.get("gui", "")))
    if res.returncode != 0:
        return lines(ready="false", error="could not write the start script inside the distro")
    addresses = local_addresses(d.sh, d.read_file)
    ts = tailscale_summary(d.sh, d.read_file)
    tail = [a for a in addresses if is_tailnet_ip(a)]
    if args.lan or not tail:
        bind, via = "0.0.0.0", ("lan" if not tail else "any")
    else:
        bind, via = tail[0], "tailscale"
    if not addresses:
        return lines(ready="false", error="this phone has no network address: connect to Wi-Fi or Tailscale first")
    in_distro(d, alias, rdp_stop_script())               # a clean start: an old one may be listening somewhere else
    if in_distro(d, alias, rdp_config_script(bind)).returncode != 0:
        return lines(ready="false", error="could not set up the Remote Desktop server inside the distro")
    if in_distro(d, alias, rdp_password_script(), input=secret + "\n", capture=True).returncode != 0:
        return lines(ready="false", error="could not set the Remote Desktop password")
    d.sh.spawn(["proot-distro", "login", alias, "--", "sh", RDP_LAUNCHER], os.path.join(d.paths.conf_dir, "rdp.log"))
    if d.dry:
        return 0
    probe_host = "127.0.0.1" if bind == "0.0.0.0" else bind
    for _ in range(40):
        if port_open(probe_host, RDP_PORT):
            break
        d.sleep(0.5)
    else:
        return lines(ready="false", error=f"the Remote Desktop server did not start (see {os.path.join(d.paths.conf_dir, 'rdp.log')})")
    reach = [a for a in addresses if bind == "0.0.0.0" or a == bind]
    host = reach[0]
    if not args.lines:
        d.out("")
        d.out(" " + d.style.ok("Remote Desktop is on.") + "  On the other computer (Windows: press Windows+R, type  mstsc ):")
        d.out(f"   Computer   {d.style.bold(host + ':' + str(RDP_PORT))}" + (f"   (also {', '.join(a for a in reach if a != host)})" if len(reach) > 1 else ""))
        d.out(f"   User       {d.style.bold(user)}")
        d.out(f"   Password   {d.style.bold(secret)}")
        d.out(d.style.dim(("   Only computers on your Tailscale network can reach it." if via == "tailscale" else
                           "   Anyone on this Wi-Fi/network who knows the password can reach it: stop sharing when you are done.")))
        d.out(d.style.dim(f"   Stop sharing with  {APP} share stop"))
        return 0
    return lines(ready="true", host=host, port=RDP_PORT, user=user, password=secret, addresses=",".join(reach), via=via,
                 tailscale="connected" if ts["state"] == "connected" else "off")


# ---------------------------------------------------------------- doctor: why programs crash on a phone

def android_facts(sh, read_file: Callable[[str], str] = lambda p: open(p, encoding="utf-8").read()) -> dict:
    facts = {"sdk": 0, "release": "", "ram_mb": 0}
    for key, prop in (("sdk", "ro.build.version.sdk"), ("release", "ro.build.version.release")):
        res = sh.run(["getprop", prop], capture=True)
        if res.returncode == 0 and res.stdout.strip():
            facts[key] = int(res.stdout.strip()) if key == "sdk" and res.stdout.strip().isdigit() else res.stdout.strip()
    try:
        m = re.search(r"MemTotal:\s+(\d+) kB", read_file("/proc/meminfo"))
        facts["ram_mb"] = int(m.group(1)) // 1024 if m else 0
    except OSError:
        pass
    return facts


def do_doctor(d: Deps, args) -> int:
    f = android_facts(d.sh, d.read_file)
    d.out(" " + d.style.bold("Android") + f"  {f['release'] or '?'} (API {f['sdk'] or '?'})   " + d.style.bold("memory") + f"  {f['ram_mb'] or '?'} MB")
    d.out("")
    if f["sdk"] >= 31:
        d.out(" " + d.style.bold("Programs that end suddenly (\"Your tab just crashed\", windows that vanish)"))
        d.out("   Android 12 and later ends a program's helper processes when the phone as a whole has more than about 32 of them, and a")
        d.out("   desktop has dozens. Turn this off once:")
        d.out("   - Settings > Developer options > turn on  \"Disable child process restrictions\"  (Android 14 and later), or")
        d.out("   - from a computer:  adb shell \"settings put global settings_enable_monitor_phantom_procs false\"")
        d.out("   Also set Termux's battery use to \"No restrictions\" and allow it to autostart (on Xiaomi: Security > Permissions > Autostart).")
        d.out("")
    d.out(" " + d.style.bold("To see why one program crashed") + ": open a Terminal in the desktop and start it from there, for example")
    d.out("   firefox 2>&1 | tail -40        google-chrome-stable 2>&1 | tail -40")
    d.out("   The last lines say what it complained about.")
    return 0


# ---------------------------------------------------------------- apps

@dataclass(frozen=True)
class App:
    key: str
    title: str
    note: str
    packages: Dict[str, Tuple[str, ...]]                 # per package manager; a missing manager = not available there
    prepare: Dict[str, str] = field(default_factory=dict)   # per "pm" or "pm:os-id": a script to run first
    after: str = ""                                      # a script to run after installing (sh, as root)
    unavailable: Dict[str, str] = field(default_factory=dict)   # per "pm:os-id": why it cannot be had there
    script: Dict[str, str] = field(default_factory=dict)        # per pm: a script that installs it instead of "pm install packages"


FIREFOX_PPA = (
    "export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y software-properties-common ca-certificates gnupg && "
    "add-apt-repository -y ppa:mozillateam/ppa && "
    "printf 'Package: *\\nPin: release o=LP-PPA-mozillateam\\nPin-Priority: 1001\\n' > /etc/apt/preferences.d/mozilla-firefox"
)
# Chromium refuses to run inside proot with its own sandbox: these files are read by Debian's, Arch's and Fedora's launchers.
CHROMIUM_FLAGS = (
    "mkdir -p /etc/chromium.d /etc/chromium && "
    "echo 'export CHROMIUM_FLAGS=\"$CHROMIUM_FLAGS --no-sandbox\"' > /etc/chromium.d/mesh-no-sandbox && "
    "echo 'CHROMIUM_FLAGS=\"--no-sandbox\"' > /etc/chromium/chromium.conf; "
    "for h in /home/*; do [ -d \"$h\" ] && echo '--no-sandbox' > \"$h/.config/chromium-flags.conf\" 2>/dev/null; done; true"
)
# Google Chrome has had an official 64-bit ARM Linux build since mid 2026 (the same .deb address with arm64 in it).
CHROME_DEB = (
    "export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y ca-certificates curl && "
    "A=$(dpkg --print-architecture) && curl -fsSL -o /tmp/google-chrome.deb https://dl.google.com/linux/direct/google-chrome-stable_current_$A.deb && "
    "apt-get install -y /tmp/google-chrome.deb; R=$?; rm -f /tmp/google-chrome.deb; exit $R"
)
CHROME_FLAGS = (
    "for h in /home/*; do [ -d \"$h\" ] && mkdir -p \"$h/.config\" && echo '--no-sandbox --disable-gpu --password-store=basic' > \"$h/.config/chrome-flags.conf\" 2>/dev/null; done; true"
)
# Firefox on a phone: no sandbox (proot cannot give it one), one content process and no site isolation (Android ends programs that start
# too many processes, which is what "Gah. Your tab just crashed." usually is), software drawing, no animations.
FIREFOX_PREFS = """pref("security.sandbox.content.level", 0);
pref("dom.ipc.processCount", 1);
pref("dom.ipc.processCount.webIsolated", 1);
pref("fission.autostart", false);
pref("gfx.webrender.software", true);
pref("layers.acceleration.disabled", true);
pref("media.hardware-video-decoding.enabled", false);
pref("browser.cache.disk.enable", false);
pref("browser.tabs.unloadOnLowMemory", true);
pref("network.http.speculative-parallel-limit", 0);
pref("general.smoothScroll", false);
pref("toolkit.cosmeticAnimations.enabled", false);
"""
FIREFOX_TUNE = (
    "for d in /usr/lib/firefox /usr/lib/firefox-esr /usr/lib64/firefox /usr/lib/firefox-developer-edition; do "
    "[ -d \"$d\" ] && mkdir -p \"$d/defaults/pref\" && cat > \"$d/defaults/pref/mesh-phone.js\" <<'PEOF'\n" + FIREFOX_PREFS + "PEOF\n"
    "done; true"
)
APPS: List[App] = [
    App("chrome", "Google Chrome", "web browser (the official one; 64-bit ARM Linux build, Debian and Ubuntu)",
        {"apt": ("google-chrome-stable",)},
        script={"apt": CHROME_DEB},
        after=CHROME_FLAGS,
        unavailable={"dnf:fedora": "no ARM Chrome package for Fedora is known to work here: use Chromium or Firefox",
                     "pacman:arch": "Chrome is not in Arch's own repositories: use Chromium or Firefox"}),
    App("firefox", "Firefox", "web browser (set up to be light: one tab process, no sandbox)",
        {"apt": ("firefox",), "pacman": ("firefox",), "dnf": ("firefox",)},
        prepare={"apt:ubuntu": FIREFOX_PPA},
        after=FIREFOX_TUNE,
        unavailable={}),
    App("chromium", "Chromium", "web browser (Chrome's open-source twin; Google Chrome itself has no phone version)",
        {"apt": ("chromium",), "pacman": ("chromium",), "dnf": ("chromium",)},
        after=CHROMIUM_FLAGS,
        unavailable={"apt:ubuntu": "Ubuntu only ships Chromium as a snap, which cannot run here: install Google Chrome or Firefox instead"}),
    App("libreoffice", "LibreOffice", "documents, spreadsheets, presentations",
        {"apt": ("libreoffice-writer", "libreoffice-calc", "libreoffice-impress"), "pacman": ("libreoffice-fresh",),
         "dnf": ("libreoffice-writer", "libreoffice-calc", "libreoffice-impress")}),
    App("vlc", "VLC", "video and music", {"apt": ("vlc",), "pacman": ("vlc",), "dnf": ("vlc",)}),
    App("gimp", "GIMP", "image editor", {"apt": ("gimp",), "pacman": ("gimp",), "dnf": ("gimp",)}),
    App("geany", "Geany", "code and text editor", {"apt": ("geany",), "pacman": ("geany",), "dnf": ("geany",)}),
    App("terminal", "Terminal", "the desktop's own terminal window (already there unless it was removed)",
        {"apt": ("mate-terminal", "xfce4-terminal", "qterminal", "xterm"), "pacman": ("mate-terminal", "xfce4-terminal", "qterminal", "xterm"),
         "dnf": ("mate-terminal", "xfce4-terminal", "qterminal", "xterm")}),
]
APP_BY_KEY = {a.key: a for a in APPS}
TERMINAL_OF_GUI = {"mate": "mate-terminal", "xfce": "xfce4-terminal", "lxqt": "qterminal", "openbox": "xterm"}


def app_plan(app: App, pm: str, os_id: str, gui: str = "") -> Tuple[Optional[str], List[str], str]:
    """(reason it cannot be had, packages, script to run before). The terminal app is just the one of the current desktop."""
    reason = app.unavailable.get(f"{pm}:{os_id}")
    if reason:
        return reason, [], ""
    packages = list(app.packages.get(pm, ()))
    if not packages and not app.script.get(pm):
        return f"not available through {pm}", [], ""
    if app.key == "terminal":
        packages = [TERMINAL_OF_GUI.get(gui, "xterm")]
    prepare = app.prepare.get(f"{pm}:{os_id}") or app.prepare.get(pm) or ""
    return None, packages, prepare


def do_apps(d: Deps, args) -> int:
    """Installs programs inside the distribution: a browser, an office suite, an editor ..."""
    state = load_state(d.paths)
    if not state.get("distro"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    alias = state["distro"]
    res = in_distro(d, alias, probe_script(), capture=True)
    if res.returncode != 0:
        raise Fail(f"could not look inside {alias}: {res.stdout.strip()[:200] or 'proot-distro failed'}")
    probe = parse_probe(res.stdout)
    pm = probe.pm or state.get("pm", "")
    if not pm:
        raise Fail(f"{alias} has no package manager I know (apt, pacman, dnf)")
    rows = [(a, app_plan(a, pm, probe.os_id, state.get("gui", ""))) for a in APPS]
    if args.list:
        for a, (reason, _, _) in rows:
            d.out(f"  {a.key:<12} {a.title:<12} " + (d.style.bad("not here: " + reason) if reason else d.style.dim(a.note)))
        return 0
    wanted = [k.lower() for k in args.names]
    if not wanted:
        usable = [(a, plan) for a, plan in rows if not plan[0]]
        picked = d.asker.choose_many("Which programs do you want?", [(a.title, a.note) for a, _ in usable], f"{APP} apps NAME ...")
        wanted = [usable[i][0].key for i in picked]
        if not wanted:
            d.out(" Nothing chosen.")
            return 0
    code = 0
    for key in wanted:
        if key not in APP_BY_KEY:
            raise Fail(f"'{key}' is not one of: " + ", ".join(APP_BY_KEY))
        a = APP_BY_KEY[key]
        reason, packages, prepare = app_plan(a, pm, probe.os_id, state.get("gui", ""))
        if reason:
            d.out(" " + d.style.bad(f"{a.title}: {reason}"))
            code = 1
            continue
        d.step(f"Installing {a.title}")
        if prepare and in_distro(d, alias, prepare).returncode != 0:
            d.out(" " + d.style.bad(f"{a.title}: could not prepare the package source; the output above says why"))
            code = 1
            continue
        install = a.script.get(pm) or pm_install_script(pm, packages)
        if in_distro(d, alias, install).returncode != 0:
            d.out(" " + d.style.bad(f"{a.title}: it could not be installed; the output above says why"))
            code = 1
            continue
        if a.after:
            in_distro(d, alias, a.after)
        d.say(f"{a.title} is installed. It is in the desktop's Applications menu.")
    return code


# ---------------------------------------------------------------- setup

def write_launcher(d: Deps) -> None:
    here = os.path.realpath(__file__)
    target = d.paths.launcher()
    body = f"#!{os.path.join(d.paths.prefix, 'bin', 'sh')}\nexec python3 {shlex.quote(here)} \"$@\"\n"
    try:
        if os.path.isfile(target) and open(target, encoding="utf-8").read() == body:
            return
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as f:
            f.write(body)
        os.chmod(target, 0o755)
    except OSError:
        pass


def step_termux_packages(d: Deps) -> None:
    d.step("Termux tools")
    need = [p for p in ("proot-distro", "pulseaudio") if not d.sh.which(p)]
    if not need:
        d.say(d.style.dim("proot-distro and pulseaudio are already installed."))
        return
    d.say("Installing " + ", ".join(need) + " ...")
    if d.sh.run(["pkg", "install", "-y"] + need).returncode != 0:
        raise Fail("could not install " + ", ".join(need) + "; try  pkg update  and run this again")


def step_distro(d: Deps, state: dict, wanted: Optional[str]) -> Distro:
    d.step("Linux distribution")
    installed = installed_distros(d.paths)
    chosen = pick_distro(wanted, state, installed, d.asker)
    if chosen.alias in installed:
        d.say(f"Using {chosen.title} (already installed).")
    else:
        d.say(f"Installing {chosen.title}: a download of a few hundred MB, this takes a while ...")
        if d.sh.run(["proot-distro", "install", chosen.alias]).returncode != 0:
            raise Fail(f"proot-distro could not install {chosen.alias}; check the internet connection and try again")
    return chosen


def step_look_for_gui(d: Deps, distro: Distro) -> Probe:
    d.step("Looking for a desktop inside " + distro.title)
    res = in_distro(d, distro.alias, probe_script(), capture=True)
    if res.returncode != 0:
        raise Fail(f"could not look inside {distro.alias}: {res.stdout.strip()[:200] or 'proot-distro failed'}")
    probe = parse_probe(res.stdout)
    if not probe.pm and not d.dry:
        raise Fail(f"{distro.alias} has no package manager I know (apt, pacman, dnf)")
    if not probe.pm:
        probe.pms = [distro.pm or "apt"]
    found = probe.found_guis()
    if found:
        d.say("Found: " + ", ".join(GUI_BY_KEY[k].title for k in found))
    else:
        d.say("No desktop found.")
    return probe


def step_apply_gui(d: Deps, distro: Distro, probe: Probe, plan: GuiPlan) -> None:
    pm = probe.pm or distro.pm or "apt"
    if plan.remove:
        packages: List[str] = []
        for key in plan.remove:
            packages += [p for p in GUI_BY_KEY[key].packages[pm] if p not in packages]
        d.step("Deleting " + " and ".join(GUI_BY_KEY[k].title for k in plan.remove))
        d.say("This removes: " + " ".join(packages) + d.style.dim("  (your files and settings in the home folder stay)"))
        if not d.asker.confirm("Delete it?", False, "--yes"):
            raise Fail("nothing was deleted; run again and keep the desktop that is there, or answer yes")
        if in_distro(d, distro.alias, pm_remove_script(pm, packages)).returncode != 0:
            raise Fail("the package manager could not remove it; the output above says why")
    for key in plan.leave:
        d.say(d.style.dim(f"{GUI_BY_KEY[key].title} was installed another way, so it stays."))
    packages = []
    want_base = not probe.base_ready
    if want_base:
        packages += list(BASE_PACKAGES[pm])
    if plan.install:
        packages += [p for p in GUI_BY_KEY[plan.use].packages[pm] if p not in packages]
    if packages:
        d.step(("Installing " + GUI_BY_KEY[plan.use].title + " and the VNC server") if plan.install and want_base else
               ("Installing " + GUI_BY_KEY[plan.use].title) if plan.install else "Installing the VNC server")
        d.say(d.style.dim("This is the long part: several hundred MB for a desktop. Keep Termux open and the phone awake."))
        if in_distro(d, distro.alias, pm_install_script(pm, packages)).returncode != 0:
            raise Fail("the package manager could not finish; the output above says why. Run the same command again to continue")


def step_user_and_files(d: Deps, distro: Distro, state: dict, gui_key: str, size: str, dpi: int, secret: str) -> None:
    d.step("The desktop user, password and start script")
    if in_distro(d, distro.alias, create_user_script()).returncode != 0:
        raise Fail(f"could not create the '{USER}' user inside {distro.alias}")
    session_cmd = GUI_BY_KEY[gui_key].session
    res = in_distro(d, distro.alias, write_session_script_command(), user=USER,
                    input=session_script(size, dpi, session_cmd, gui_key), capture=True)
    if res.returncode != 0:
        raise Fail("could not write the start script inside the distro: " + (res.stdout.strip()[:200] or "proot-distro failed"))
    res = in_distro(d, distro.alias, set_password_script(), user=USER, input=secret + "\n", capture=True)
    if res.returncode != 0:
        raise Fail("could not set the VNC password: " + (res.stdout.strip()[:200] or "vncpasswd is missing"))
    d.say("Done. The VNC password is saved for the Mesh app:  " + d.style.dim(f"{APP} secret"))


def do_setup(d: Deps, args) -> int:
    state = load_state(d.paths)
    size = parse_size(args.size) if getattr(args, "size", None) else state.get("size", DEFAULT_SIZE)
    dpi = int(args.dpi) if getattr(args, "dpi", None) else state.get("dpi", DEFAULT_DPI)
    only_gui = args.command == "gui"
    if not only_gui:
        write_launcher(d)
        step_termux_packages(d)
        distro = step_distro(d, state, args.distro)
    else:
        if not state.get("distro"):
            raise Fail(f"nothing is set up yet: run  {APP} setup")
        distro = known_distro(state["distro"])
        if not (d.dry or os.path.isdir(d.paths.rootfs(distro.alias))):
            raise Fail(f"the {state['distro']} distribution is gone: run  {APP} setup")
    probe = step_look_for_gui(d, distro)
    pm = probe.pm or distro.pm or "apt"
    plan = plan_gui(probe.found_guis(), pm, args.gui, args.replace, d.asker)
    step_apply_gui(d, distro, probe, plan)
    secret = args.secret or (read_secret(d.paths) if not getattr(args, "new_secret", False) else "") or new_secret()
    if not d.dry:
        write_secret(d.paths, secret)
    step_user_and_files(d, distro, state, plan.use, size, dpi, secret)
    state.update({"distro": distro.alias, "pm": pm, "user": USER, "gui": plan.use, "session": GUI_BY_KEY[plan.use].session,
                  "size": size, "dpi": dpi, "port": PORT})
    if not d.dry:
        save_state(d.paths, state)
    if getattr(args, "no_test", False) or d.dry:
        d.out("")
        d.out(" " + d.style.ok("Setup finished.") + "  Start the desktop with  " + d.style.bold(f"{APP} start"))
        return 0
    d.step("Trying it")
    started = start_desktop(d, state, wait=90.0)
    stopped = stop_desktop(d, state) if started else False
    d.out("")
    if started:
        d.out(" " + d.style.ok("It works: ") + f"{GUI_BY_KEY[plan.use].title} started and answered on 127.0.0.1:{PORT}."
              + (" It is stopped again." if stopped else " Stop it with  " + f"{APP} stop"))
        d.out("   Start it any time with  " + d.style.bold(f"{APP} start") + "   ·   password for the Mesh app:  " + d.style.bold(f"{APP} secret"))
        return 0
    d.out(" " + d.style.bad("The desktop did not come up.") + f"  See what it printed:  {APP} logs")
    return 1


# ---------------------------------------------------------------- the small commands

def do_start(d: Deps, args) -> int:
    state = load_state(d.paths)
    ok = start_desktop(d, state, parse_size(args.size) if args.size else None, args.dpi, args.wait)
    if ok:
        d.out(" " + d.style.ok("Desktop ready") + f" on 127.0.0.1:{PORT}   password:  {APP} secret")
        return 0
    d.out(" " + d.style.bad("The desktop did not answer in time.") + f"  See why:  {APP} logs")
    return 1


def do_connect(d: Deps, args) -> int:
    """For the Mesh app: starts the desktop if it is not running and prints key=value lines (nothing else) about how to reach it.
    ready=true host port secret size gui  |  ready=false error=... setup=true when nothing is set up yet."""
    state = load_state(d.paths)

    def lines(**fields) -> int:
        for key, value in fields.items():
            print(f"{key}={str(value).replace(chr(10), ' ')}")
        return 0 if fields.get("ready") == "true" else 1

    if not state.get("distro") or not state.get("gui"):
        return lines(ready="false", setup="true", error=f"nothing is set up yet: run  {APP} setup")
    quiet = Deps(d.sh, d.paths, d.asker, d.style, out=lambda _text: None, sleep=d.sleep, banner=d.banner, alive=d.alive, kill=d.kill, environ=d.environ, read_file=d.read_file)
    try:
        ok = start_desktop(quiet, state, wait=args.wait)
    except Fail as e:
        return lines(ready="false", setup="false", error=str(e))
    secret = read_secret(d.paths)
    if not ok:
        return lines(ready="false", setup="false", error=f"the desktop did not answer in time (see  {APP} logs)")
    if not secret:
        return lines(ready="false", setup="true", error=f"no VNC password is saved: run  {APP} setup")
    return lines(ready="true", host="127.0.0.1", port=PORT, secret=secret, size=state.get("size", DEFAULT_SIZE),
                 gui=GUI_BY_KEY[state["gui"]].title if state.get("gui") in GUI_BY_KEY else state.get("gui", ""))


def do_stop(d: Deps, args) -> int:
    state = load_state(d.paths)
    if not state.get("distro"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    if stop_desktop(d, state):
        d.out(" Desktop stopped.")
        return 0
    d.out(" " + d.style.bad("Something still answers on the desktop port."))
    return 1


def do_status(d: Deps, args) -> int:
    state = load_state(d.paths)
    if args.json:
        running = bool(d.banner("127.0.0.1", PORT, 1.0))
        d.out(json.dumps({"configured": bool(state.get("distro") and state.get("gui")), "running": running, "host": "127.0.0.1",
                          "port": PORT, "distro": state.get("distro", ""), "gui": state.get("gui", ""),
                          "size": state.get("size", DEFAULT_SIZE), "sound": sound_running(d), "tailscale": tailscale_summary(d.sh, d.read_file)}))
        return 0
    d.out(render_status(gather_rows(d, state), d.style))
    return 0


def do_secret(d: Deps, args) -> int:
    state = load_state(d.paths)
    secret = read_secret(d.paths)
    if args.new or not secret:
        secret = new_secret()
        write_secret(d.paths, secret)
        if state.get("distro"):
            res = in_distro(d, state["distro"], set_password_script(), user=state.get("user", USER), input=secret + "\n", capture=True)
            if res.returncode != 0:
                raise Fail("the new password could not be set inside the distro: " + res.stdout.strip()[:200])
            d.say("New password set. " + ("Restart the desktop so it takes effect:  " + f"{APP} stop && {APP} start" if d.banner("127.0.0.1", PORT, 1.0) else ""))
    if args.json:
        d.out(json.dumps({"host": "127.0.0.1", "port": PORT, "secret": secret, "size": state.get("size", DEFAULT_SIZE)}))
    else:
        d.out(secret)
    return 0


def do_logs(d: Deps, args) -> int:
    state = load_state(d.paths)
    if not state.get("distro"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    folder = d.paths.user_dir(state["distro"], state.get("user", USER))
    shown = False
    for title, path in (("start", d.paths.start_log), ("VNC server", os.path.join(folder, "xvnc.log")),
                        ("desktop", os.path.join(folder, "session.log"))):
        try:
            with open(path, "r", encoding="utf-8", errors="replace") as f:
                tail = f.read().splitlines()[-args.lines:]
        except OSError:
            continue
        if tail:
            shown = True
            d.out(d.style.bold(f"── {title} ") + d.style.dim(path))
            d.out("\n".join(tail))
    if not shown:
        d.out("Nothing logged yet.")
    return 0


def do_shell(d: Deps, args) -> int:
    state = load_state(d.paths)
    if not state.get("distro"):
        raise Fail(f"nothing is set up yet: run  {APP} setup")
    cmd = ["proot-distro", "login", state["distro"]] + ([] if args.root else ["--user", state.get("user", USER)])
    os.execvp(cmd[0], cmd)
    return 0


# ---------------------------------------------------------------- command line

def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog=APP, description=f"{TITLE}: a Linux desktop on this phone, for the Mesh app (run it in Termux).")
    p.add_argument("--no-color", action="store_true")
    sub = p.add_subparsers(dest="command")

    def common(sp, setup_flags: bool) -> None:
        sp.add_argument("--gui", metavar="NAME", help="xfce, lxqt, mate or openbox (what is offered depends on the distro); 'keep' uses the one already there")
        sp.add_argument("--replace", action="store_true", help="delete the desktop that is there and install the one chosen")
        sp.add_argument("-y", "--yes", action="store_true", help="answer yes (and take the default) without asking")
        sp.add_argument("--dry-run", action="store_true", help="show the commands without running them")
        sp.add_argument("--secret", help="use this VNC password (8 characters) instead of making one")
        sp.add_argument("--new-secret", action="store_true", help="make a new VNC password")
        sp.add_argument("--size", metavar="WxH", help=f"desktop size, default {DEFAULT_SIZE} (your phone's screen shape)")
        sp.add_argument("--dpi", type=int, help=f"text scale of the desktop, default {DEFAULT_DPI}")
        sp.add_argument("--no-test", action="store_true", help="skip the start-and-stop check at the end")
        if setup_flags:
            sp.add_argument("--distro", metavar="NAME", help="the name of a distribution you already have in proot-distro, or debian, ubuntu or fedora to install")
            sp.add_argument("--force", action="store_true", help="run even though this does not look like Termux")

    common(sub.add_parser("setup", help="one-time setup: distro, desktop, VNC server, sound"), True)
    common(sub.add_parser("gui", help="look at the desktop in the distro: use it, or delete it and install another"), False)
    s = sub.add_parser("start", help="start the desktop in the background")
    s.add_argument("--size", metavar="WxH")
    s.add_argument("--dpi", type=int)
    s.add_argument("--wait", type=float, default=45.0, help="seconds to wait for it to answer")
    cn = sub.add_parser("connect", help="for the Mesh app: start the desktop if needed and print how to reach it (key=value lines)")
    cn.add_argument("--wait", type=float, default=60.0, help="seconds to wait for it to answer")
    ap = sub.add_parser("apps", help="install programs in the distribution: a browser, an office suite, an editor ...")
    ap.add_argument("names", nargs="*", metavar="NAME", help="firefox chromium libreoffice vlc gimp geany terminal (none: choose from a list)")
    ap.add_argument("--list", action="store_true", help="what can be installed here")
    sh_ = sub.add_parser("share", help="share the desktop with another computer through Remote Desktop (Windows has it built in)")
    sh_.add_argument("action", nargs="?", choices=["start", "stop", "status"], help="start (the default), stop, status")
    sh_.add_argument("--lan", action="store_true", help="listen on every network (the same Wi-Fi), not only Tailscale")
    sh_.add_argument("--install", action="store_true", help="install the Remote Desktop server if it is missing")
    sh_.add_argument("--lines", action="store_true", help="key=value lines for the Mesh app")
    sub.add_parser("doctor", help="why programs crash on a phone, and what to switch off in Android")
    sub.add_parser("stop", help="stop the desktop")
    st = sub.add_parser("status", help="what is installed and running")
    st.add_argument("--json", action="store_true")
    se = sub.add_parser("secret", help="the VNC password the Mesh app needs")
    se.add_argument("--json", action="store_true")
    se.add_argument("--new", action="store_true", help="make a new one")
    lg = sub.add_parser("logs", help="what the desktop printed")
    lg.add_argument("-n", "--lines", type=int, default=25)
    sh = sub.add_parser("shell", help="a terminal inside the distro")
    sh.add_argument("--root", action="store_true")
    return p


HANDLERS = {"setup": do_setup, "gui": do_setup, "start": do_start, "connect": do_connect, "share": do_share, "doctor": do_doctor, "apps": do_apps, "stop": do_stop, "status": do_status,
            "secret": do_secret, "logs": do_logs, "shell": do_shell}


def make_deps(args, environ=os.environ) -> Deps:
    color = use_color(environ=environ) and not getattr(args, "no_color", False)
    style = Style(color)
    interactive = sys.stdin.isatty() and sys.stdout.isatty()
    asker = Asker(interactive, assume_yes=getattr(args, "yes", False), style=style)
    dry = getattr(args, "dry_run", False)
    return Deps(Sh(dry=dry), Paths.from_env(environ), asker, style, environ=dict(environ))


def main(argv: Optional[List[str]] = None, deps: Optional[Deps] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if not args.command:
        args = parser.parse_args(["status"])
    d = deps or make_deps(args)
    try:
        if args.command in ("setup", "gui") and not (is_termux(d.environ) or getattr(args, "force", False) or getattr(args, "dry_run", False)):
            raise Fail("this is meant to run in Termux on the phone (add --dry-run to only see the commands, or --force to try anyway)")
        return HANDLERS[args.command](d, args)
    except Fail as e:
        d.out(d.style.bad(f"{APP}: {e}"))
        return 1
    except KeyboardInterrupt:
        d.out("")
        d.out(f"{APP}: stopped; run the same command again to continue")
        return 130


if __name__ == "__main__":
    sys.exit(main())
