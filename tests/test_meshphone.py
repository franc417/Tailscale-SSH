"""meshphone: the Termux-side setup (distro, desktop detection and choice, VNC server, session script, start/stop/status)."""

import json
import os
import shutil
import signal
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import meshphone as mp  # noqa: E402


# ---------------------------------------------------------------- fakes

class FakeSh:
    """Stands in for every command: records them, answers the probe, can fail named commands."""

    def __init__(self, probe_text="", dry=False):
        self.dry = dry
        self.calls = []        # list of (args, input)
        self.spawned = []
        self.probe_text = probe_text
        self.fail = []         # substrings: a command whose text contains one of them fails
        self.have = {"proot-distro", "pulseaudio", "termux-wake-lock"}
        self.pulse_running = False
        self.next_pid = 4321

    def run(self, args, input=None, capture=False):
        self.calls.append((list(args), input))
        text = " ".join(args)
        if any(f in text for f in self.fail):
            return mp.Result(1, "boom")
        if args[:1] == ["pulseaudio"] and "--check" in args:
            return mp.Result(0 if self.pulse_running else 1, "")
        if args[:1] == ["pulseaudio"] and "--start" in args:
            self.pulse_running = True
            return mp.Result(0, "")
        if args[:2] == ["proot-distro", "login"] and capture and "has()" in args[-1]:
            return mp.Result(0, self.probe_text)
        return mp.Result(0, "")

    def spawn(self, args, log_path):
        self.spawned.append((list(args), log_path))
        return self.next_pid

    def which(self, name):
        return name if name in self.have else None

    def scripts(self):
        """Every script run inside the distro (the last argument of `proot-distro login ... -- sh -c SCRIPT`)."""
        return [a[-1] for a, _ in self.calls if a[:2] == ["proot-distro", "login"]]


class Answers:
    """read() for the Asker: hands out scripted answers and remembers what it was asked."""

    def __init__(self, *answers):
        self.answers = list(answers)
        self.asked = []

    def __call__(self, prompt):
        self.asked.append(prompt)
        if not self.answers:
            raise EOFError
        return self.answers.pop(0)


def make_deps(tmp_path, sh=None, answers=(), interactive=True, assume_yes=False, banners=None, alive=None):
    out = []
    paths = mp.Paths(prefix=str(tmp_path / "usr"), home=str(tmp_path / "home"))
    os.makedirs(paths.prefix, exist_ok=True)
    os.makedirs(paths.home, exist_ok=True)
    reader = Answers(*answers)
    asker = mp.Asker(interactive, assume_yes, read=reader, write=out.append)
    banner_seq = list(banners or [])
    kills = []

    def banner(host, port, timeout=1.5):
        return banner_seq.pop(0) if len(banner_seq) > 1 else (banner_seq[0] if banner_seq else "")

    deps = mp.Deps(sh or FakeSh(), paths, asker, mp.Style(False), out=out.append, sleep=lambda s: None, banner=banner,
                   alive=alive or (lambda pid: False), kill=lambda pid, sig: kills.append((pid, sig)),
                   environ={"PREFIX": paths.prefix})
    def no_files(path):
        raise OSError("tests do not read this machine's files")

    deps.read_file = no_files
    deps.lines = out
    deps.kills = kills
    deps.reader = reader
    return deps


def install_distro(deps, alias="debian"):
    os.makedirs(deps.paths.rootfs(alias), exist_ok=True)


def probe(*lines):
    return "\n".join(lines) + "\n"


FULL_BASE = ["pm=apt-get", "xvnc=Xtigervnc", "vncpasswd=1", "dbus=1"]


# ---------------------------------------------------------------- the tables

def test_every_offered_desktop_has_a_session_and_packages():
    for pm in ("apt", "pacman", "dnf"):
        assert mp.offered(pm), pm
        assert mp.BASE_PACKAGES[pm]
    for g in mp.GUIS:
        assert g.session and g.bins
    assert [g.key for g in mp.offered("apt")] == ["xfce", "lxqt", "mate", "openbox"]
    assert "mate" not in [g.key for g in mp.offered("dnf")]


def test_detect_only_desktops_are_not_offered_but_known():
    for key in ("kde", "gnome", "cinnamon", "lxde"):
        assert mp.GUI_BY_KEY[key].packages == {}
        assert all(key not in [g.key for g in mp.offered(pm)] for pm in ("apt", "pacman", "dnf"))


def test_the_vnc_password_tool_package_is_in_the_debian_list():
    # on Debian and Ubuntu vncpasswd lives in tigervnc-tools, not in the server package
    assert "tigervnc-tools" in mp.BASE_PACKAGES["apt"]


def test_parse_size():
    assert mp.parse_size("1600x720") == "1600x720"
    assert mp.parse_size(" 2400X1080 ") == "2400x1080"
    for bad in ("1600", "axb", "100x100", "99999x720", ""):
        with pytest.raises(mp.Fail):
            mp.parse_size(bad)


# ---------------------------------------------------------------- the probe

def test_probe_script_checks_every_known_desktop_and_the_vnc_pieces():
    script = mp.probe_script()
    for g in mp.GUIS:
        assert f"echo gui={g.key}" in script
    for word in ("Xtigervnc", "vncpasswd", "dbus-launch", "id " + mp.USER):
        assert word in script
    assert subprocess.run(["sh", "-n", "-c", script]).returncode == 0
    # runs for real here: prints something sensible and nothing but key=value lines
    out = subprocess.run(["sh", "-c", script], capture_output=True, text=True).stdout
    assert all("=" in line for line in out.splitlines())


def test_parse_probe_reads_everything():
    p = mp.parse_probe(probe("os=debian", "pm=apt-get", "gui=xfce", "gui=openbox", "xvnc=Xtigervnc", "vncpasswd=1", "dbus=1", "user=1", "gui=nonsense", "junk"))
    assert p.os_id == "debian" and p.pm == "apt"
    assert p.guis == ["xfce", "openbox"]
    assert p.xvnc == "Xtigervnc" and p.vncpasswd and p.dbus and p.user and p.base_ready


def test_openbox_alone_counts_but_not_next_to_another_desktop():
    assert mp.parse_probe(probe("gui=openbox")).found_guis() == ["openbox"]
    assert mp.parse_probe(probe("gui=lxqt", "gui=openbox")).found_guis() == ["lxqt"]
    assert mp.parse_probe("").found_guis() == []


def test_base_not_ready_when_a_piece_is_missing():
    assert not mp.parse_probe(probe("pm=apt-get", "xvnc=Xvnc", "dbus=1")).base_ready


# ---------------------------------------------------------------- deciding about the desktop

def asker(*answers, interactive=True, yes=False):
    out = []
    return mp.Asker(interactive, yes, read=Answers(*answers), write=out.append), out


def test_none_found_offers_a_choice_with_xfce_as_default():
    a, out = asker("")
    plan = mp.plan_gui([], "apt", None, False, a)
    assert plan.use == "xfce" and plan.install and plan.remove == []
    assert any("XFCE" in line and "(default)" in line for line in out)


def test_none_found_choice_is_what_the_person_types():
    a, _ = asker("2")
    assert mp.plan_gui([], "apt", None, False, a).use == "lxqt"
    a, _ = asker("x", "9", "4")
    assert mp.plan_gui([], "apt", None, False, a).use == "openbox"


def test_found_one_use_it_is_the_default():
    a, out = asker("")
    plan = mp.plan_gui(["xfce"], "apt", None, False, a)
    assert plan == mp.GuiPlan(use="xfce")
    assert any("Use XFCE" in line for line in out) and any("Delete XFCE" in line for line in out)


def test_found_delete_and_install_another():
    a, _ = asker("2", "2")       # delete it, then LXQt
    plan = mp.plan_gui(["xfce"], "apt", None, False, a)
    assert plan.use == "lxqt" and plan.install and plan.remove == ["xfce"] and plan.leave == []


def test_found_two_pick_the_second_to_use():
    a, _ = asker("2")
    assert mp.plan_gui(["xfce", "lxqt"], "apt", None, False, a).use == "lxqt"


def test_found_two_delete_removes_both():
    a, _ = asker("3", "1")
    plan = mp.plan_gui(["xfce", "lxqt"], "apt", None, False, a)
    assert plan.remove == ["xfce", "lxqt"] and plan.use == "xfce" and plan.install


def test_a_desktop_that_cannot_be_removed_is_left_alone():
    a, _ = asker("2", "")
    plan = mp.plan_gui(["kde"], "apt", None, False, a)
    assert plan.remove == [] and plan.leave == ["kde"] and plan.install and plan.use == "xfce"


def test_a_found_kde_can_be_used_with_its_own_session_command():
    a, _ = asker("")
    plan = mp.plan_gui(["kde"], "apt", None, False, a)
    assert plan.use == "kde" and not plan.install
    assert mp.GUI_BY_KEY["kde"].session == "startplasma-x11"


def test_flag_replace_goes_straight_to_the_new_choice():
    a, out = asker("1")
    plan = mp.plan_gui(["lxqt"], "apt", None, True, a)
    assert plan.remove == ["lxqt"] and plan.use == "xfce"
    assert not any("already installed" in line for line in out)


def test_flag_gui_keep_and_named():
    a, _ = asker(interactive=False)
    assert mp.plan_gui(["lxqt"], "apt", "keep", False, a) == mp.GuiPlan(use="lxqt")
    assert mp.plan_gui(["lxqt"], "apt", "lxqt", False, a) == mp.GuiPlan(use="lxqt")
    plan = mp.plan_gui(["lxqt"], "apt", "mate", False, a)       # added next to it: nothing deleted without --replace
    assert plan.use == "mate" and plan.install and plan.remove == []
    plan = mp.plan_gui(["lxqt"], "apt", "mate", True, a)
    assert plan.remove == ["lxqt"]
    with pytest.raises(mp.Fail):
        mp.plan_gui([], "apt", "keep", False, a)
    with pytest.raises(mp.Fail):
        mp.plan_gui([], "apt", "windowmaker", False, a)
    with pytest.raises(mp.Fail):
        mp.plan_gui([], "dnf", "mate", False, a)                # not offered on Fedora


def test_without_a_terminal_it_never_guesses():
    a, _ = asker(interactive=False)
    with pytest.raises(mp.Fail) as e:
        mp.plan_gui([], "apt", None, False, a)
    assert "--gui" in str(e.value)
    with pytest.raises(mp.Fail) as e:
        mp.plan_gui(["xfce"], "apt", None, False, a)
    assert "--replace" in str(e.value)


def test_yes_takes_the_defaults_without_a_terminal():
    a, _ = asker(interactive=False, yes=True)
    assert mp.plan_gui([], "apt", None, False, a).use == "xfce"
    assert mp.plan_gui(["lxqt"], "apt", None, False, a) == mp.GuiPlan(use="lxqt")


def test_confirm_needs_a_real_answer_for_deleting():
    a, _ = asker("n")
    assert a.confirm("Delete it?") is False
    a, _ = asker("yes")
    assert a.confirm("Delete it?") is True
    a, _ = asker("")
    assert a.confirm("Delete it?") is False                      # default is no
    a, _ = asker(interactive=False)
    with pytest.raises(mp.Fail):
        a.confirm("Delete it?")
    a, _ = asker(interactive=False, yes=True)
    assert a.confirm("Delete it?") is True


def test_end_of_input_is_a_clear_failure():
    a, _ = asker()
    with pytest.raises(mp.Fail):
        a.choose("Which?", [("a", ""), ("b", "")])


# ---------------------------------------------------------------- choosing the distro

def test_pick_distro_flag_state_installed_menu():
    a, _ = asker("")
    assert mp.pick_distro("ubuntu", {}, [], a).alias == "ubuntu"                               # installable by name
    assert mp.pick_distro("ubuntu", {}, ["ubuntu"], a).alias == "ubuntu"
    with pytest.raises(mp.Fail) as e:
        mp.pick_distro("gentoo", {}, ["ubuntu"], a)
    assert "installable" in str(e.value) and "installed: ubuntu" in str(e.value)
    with pytest.raises(mp.Fail):
        mp.pick_distro("archlinux", {}, [], a)                                                  # no Docker Arch for phones: only if you already have one
    assert mp.pick_distro("archlinux", {}, ["archlinux"], a).alias == "archlinux"
    assert mp.pick_distro(None, {"distro": "debian"}, ["debian"], a).alias == "debian"          # same as last time, no question
    a, _ = asker("")
    assert mp.pick_distro(None, {}, [], a).alias == "debian"                                    # menu, default Debian
    assert [d.alias for d in mp.DISTROS] == ["debian", "ubuntu", "fedora"]
    a, _ = asker("3")
    assert mp.pick_distro(None, {}, [], a).alias == "fedora"
    a, _ = asker("1")
    assert mp.pick_distro(None, {}, ["ubuntu"], a).alias == "ubuntu"                            # use the one already installed
    a, out = asker("1")
    chosen = mp.pick_distro(None, {}, ["my-arch", "ubuntu"], a)                                 # any name works
    assert chosen.alias == "my-arch" and chosen.pm == "" and any("Use my-arch" in line for line in out)
    a, _ = asker("2", "2")
    assert mp.pick_distro(None, {}, ["fedora"], a).alias == "ubuntu"                            # or install another


def test_installed_distros_sees_both_proot_distro_layouts_and_any_name(tmp_path):
    paths = mp.Paths(prefix=str(tmp_path / "usr"), home=str(tmp_path / "home"))
    assert mp.installed_distros(paths) == []
    os.makedirs(os.path.join(paths.distro_root, "containers", "ubuntu", "rootfs"))             # proot-distro 5
    os.makedirs(os.path.join(paths.distro_root, "containers", "work-arch", "rootfs"))
    os.makedirs(os.path.join(paths.distro_root, "containers", "half-made"))                    # no rootfs: not installed
    os.makedirs(os.path.join(paths.distro_root, "installed-rootfs", "debian"))                 # older proot-distro
    assert mp.installed_distros(paths) == ["ubuntu", "work-arch", "debian"]
    assert paths.rootfs("ubuntu").endswith(os.path.join("containers", "ubuntu", "rootfs"))
    assert paths.rootfs("debian").endswith(os.path.join("installed-rootfs", "debian"))
    assert paths.rootfs("nothing").endswith(os.path.join("containers", "nothing", "rootfs"))   # the new place when it is not there yet


def test_a_distro_you_already_have_is_not_installed_again(tmp_path):
    """The case that failed on a real phone: proot-distro 5 had 'ubuntu' already, setup tried to install it."""
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=["1", "1"])      # use ubuntu | use XFCE
    install_distro(d, "ubuntu")
    assert mp.do_setup(d, Args()) == 0
    assert not any(a[:2] == ["proot-distro", "install"] for a, _ in sh.calls)
    assert mp.load_state(d.paths)["distro"] == "ubuntu"
    assert any("Using Ubuntu" in line for line in d.lines)


def test_a_container_with_its_own_name_and_pacman_is_used_as_it_is(tmp_path):
    sh = FakeSh(probe("pm=pacman"))
    d = make_deps(tmp_path, sh, answers=["1", ""])       # use my-arch | XFCE (default)
    install_distro(d, "my-arch")
    assert mp.do_setup(d, Args()) == 0
    install = next(s for s in sh.scripts() if "pacman" in s and "-Syu" in s)
    assert "tigervnc" in install and "xfce4" in install
    assert mp.load_state(d.paths)["pm"] == "pacman" and mp.load_state(d.paths)["distro"] == "my-arch"


# ---------------------------------------------------------------- package manager scripts

def test_install_scripts():
    assert "apt-get update" in mp.pm_install_script("apt", ["xfce4"]) and "apt-get install -y xfce4" in mp.pm_install_script("apt", ["xfce4"])
    assert "DEBIAN_FRONTEND=noninteractive" in mp.pm_install_script("apt", ["a"])
    pac = mp.pm_install_script("pacman", ["xfce4", "tigervnc"])
    assert "-Syu --noconfirm --needed xfce4 tigervnc" in pac and "--disable-sandbox" in pac
    assert mp.pm_install_script("dnf", ["a", "b"]) == "dnf install -y a b"
    with pytest.raises(mp.Fail):
        mp.pm_install_script("zypper", ["a"])


def test_remove_scripts_clean_up_what_came_with_it():
    assert mp.pm_remove_script("apt", ["xfce4"]).endswith("apt-get autoremove -y --purge")
    assert "apt-get purge -y xfce4" in mp.pm_remove_script("apt", ["xfce4"])
    assert "-Rns --noconfirm xfce4" in mp.pm_remove_script("pacman", ["xfce4"])
    assert mp.pm_remove_script("dnf", ["a"]) == "dnf remove -y a"


def test_scripts_are_valid_shell():
    for text in (mp.pm_install_script("apt", ["a", "b"]), mp.pm_install_script("pacman", ["a"]), mp.pm_remove_script("pacman", ["a"]),
                 mp.create_user_script(), mp.set_password_script(), mp.session_script()):
        assert subprocess.run(["sh", "-n", "-c", text]).returncode == 0, text


def test_the_password_is_read_from_stdin_not_passed_as_an_argument():
    assert "-f" in mp.set_password_script() and "vncpasswd" in mp.set_password_script()
    assert "$1" not in mp.set_password_script()


# ---------------------------------------------------------------- the session script

def test_session_script_bakes_in_the_defaults_and_allows_overrides():
    text = mp.session_script("1920x864", 144, "startlxqt")
    assert '${MESH_SIZE:-1920x864}' in text and '${MESH_DPI:-144}' in text and '${MESH_SESSION:-startlxqt}' in text
    assert "-localhost" in text and "VncAuth" in text and "-rfbport" in text
    assert "dbus-launch --exit-with-session" in text
    assert text.startswith("#!/bin/sh")


@pytest.mark.skipif(not (shutil.which("Xtigervnc") and shutil.which("xterm") and shutil.which("dbus-launch")),
                    reason="needs a VNC server, xterm and dbus-launch to run for real")
def test_session_script_really_starts_and_stops_a_desktop(tmp_path):
    home = tmp_path / "h"
    (home / ".vnc").mkdir(parents=True)
    with open(home / ".vnc" / "passwd", "wb") as f:
        f.write(b"\x8f\x13\x0b\x8a\xe9#\xfa\xee")
    (home / ".meshphone").mkdir()
    script = home / ".meshphone" / "session.sh"
    script.write_text(mp.session_script("800x600", 96, "xterm"))   # a real X client: it ends when the display goes away, like a desktop
    env = dict(os.environ, HOME=str(home))
    proc = subprocess.Popen(["sh", str(script)], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        banner = ""
        for _ in range(60):
            banner = mp.rfb_banner("127.0.0.1", mp.PORT, 0.5)
            if banner:
                break
            proc.poll()
            import time
            time.sleep(0.25)
        assert banner.startswith("RFB ")
        xvnc = mp.read_pid(str(home / ".meshphone" / "xvnc.pid"))
        assert mp.pid_alive(xvnc)
        os.kill(xvnc, signal.SIGTERM)
        proc.wait(timeout=15)
        assert not (home / ".meshphone" / "xvnc.pid").exists()
        assert mp.rfb_banner("127.0.0.1", mp.PORT, 0.5) == ""
    finally:
        if proc.poll() is None:
            proc.kill()
        subprocess.run(["pkill", "-f", "Xtigervnc"], check=False)


# ---------------------------------------------------------------- the setup flow

class Args:
    def __init__(self, **kw):
        self.command = "setup"
        self.distro = None
        self.gui = None
        self.replace = False
        self.yes = False
        self.dry_run = False
        self.secret = None
        self.new_secret = False
        self.size = None
        self.dpi = None
        self.no_test = True
        self.force = True
        self.__dict__.update(kw)


def test_setup_from_nothing_installs_everything_and_writes_the_files(tmp_path):
    sh = FakeSh(probe(*FULL_BASE[:1]))      # a distro with a package manager, no desktop, no VNC pieces
    sh.have = set()                          # Termux has neither proot-distro nor pulseaudio yet
    d = make_deps(tmp_path, sh, answers=["", ""])    # distro: Debian (default), desktop: XFCE (default)
    # `proot-distro install` creates the root folder
    real_run = sh.run

    def run(args, input=None, capture=False):
        if args[:2] == ["proot-distro", "install"]:
            install_distro(d, args[2])
        return real_run(args, input, capture)
    sh.run = run
    assert mp.do_setup(d, Args()) == 0
    cmds = [" ".join(a) for a, _ in sh.calls]
    assert cmds[0] == "pkg install -y proot-distro pulseaudio"
    assert "proot-distro install debian" in cmds
    scripts = sh.scripts()
    install = next(s for s in scripts if "apt-get install" in s)
    assert "tigervnc-standalone-server" in install and "xfce4" in install and "xfce4-terminal" in install
    assert not any("purge" in s for s in scripts)                 # nothing to delete
    state = mp.load_state(d.paths)
    assert state["distro"] == "debian" and state["gui"] == "xfce" and state["session"] == "startxfce4" and state["port"] == 5901
    writes = [i for a, i in sh.calls if a[-1] == mp.write_session_script_command()]
    assert writes and "startxfce4" in writes[0] and writes[0].startswith("#!/bin/sh")      # the start script goes in on stdin
    secret = mp.read_secret(d.paths)
    assert len(secret) == mp.SECRET_LENGTH and all(c in mp.SECRET_ALPHABET for c in secret)
    assert oct(os.stat(d.paths.secret_file).st_mode & 0o777) == "0o600"
    pw_calls = [(a, i) for a, i in sh.calls if a[-1] == mp.set_password_script()]
    assert pw_calls and pw_calls[0][1] == secret + "\n" and secret not in " ".join(pw_calls[0][0])      # via stdin only
    assert "--user" in pw_calls[0][0] and mp.USER in pw_calls[0][0]


def test_setup_uses_the_desktop_it_finds_when_told_to_keep(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=lxqt"))
    d = make_deps(tmp_path, sh, answers=[""])           # menu: Use LXQt (default)
    install_distro(d)
    assert mp.do_setup(d, Args(distro="debian")) == 0
    assert not any("apt-get install" in s or "purge" in s for s in sh.scripts())     # everything is there already: no package work
    state = mp.load_state(d.paths)
    assert state["gui"] == "lxqt" and state["session"] == "startlxqt"
    assert any(a[-1] == mp.write_session_script_command() and "startlxqt" in i for a, i in sh.calls)


def test_setup_installs_the_vnc_pieces_when_a_desktop_is_there_but_the_server_is_not(tmp_path):
    sh = FakeSh(probe("pm=apt-get", "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=[""])
    install_distro(d)
    assert mp.do_setup(d, Args(distro="debian")) == 0
    install = next(s for s in sh.scripts() if "apt-get install" in s)
    assert "tigervnc-standalone-server" in install and "xfce4" not in install.replace("xfce4-terminal", "")


def test_setup_delete_and_install_another_asks_before_deleting(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=["2", "2", "y"])   # delete it | LXQt | yes, delete
    install_distro(d)
    assert mp.do_setup(d, Args(distro="debian")) == 0
    scripts = sh.scripts()
    purge = next(i for i, s in enumerate(scripts) if "apt-get purge" in s)
    install = next(i for i, s in enumerate(scripts) if "apt-get install" in s)
    assert purge < install                                  # old one goes before the new one comes
    assert "xfce4 xfce4-terminal" in scripts[purge] and "lxqt-core" in scripts[install]
    assert mp.load_state(d.paths)["gui"] == "lxqt"


def test_setup_declining_the_deletion_changes_nothing(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=["2", "2", "n"])
    install_distro(d)
    with pytest.raises(mp.Fail):
        mp.do_setup(d, Args(distro="debian"))
    assert not any("purge" in s or "apt-get install" in s for s in sh.scripts())
    assert mp.load_state(d.paths) == {}


def test_setup_replace_flag_with_yes_needs_no_terminal(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, interactive=False, assume_yes=True)
    install_distro(d)
    assert mp.do_setup(d, Args(distro="debian", gui="mate", replace=True, yes=True)) == 0
    scripts = sh.scripts()
    assert any("apt-get purge" in s for s in scripts) and any("mate-desktop-environment-core" in s for s in scripts)
    assert mp.load_state(d.paths)["gui"] == "mate"


def test_setup_keeps_the_same_password_on_a_second_run_unless_asked(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=["", "", ""])     # each run asks once: use the desktop that is there
    install_distro(d)
    mp.do_setup(d, Args(distro="debian"))
    first = mp.read_secret(d.paths)
    mp.do_setup(d, Args(distro="debian"))
    assert mp.read_secret(d.paths) == first
    mp.do_setup(d, Args(distro="debian", new_secret=True))
    assert mp.read_secret(d.paths) != first


def test_setup_stops_with_a_clear_message_when_a_step_fails(tmp_path):
    sh = FakeSh(probe("pm=apt-get"))
    sh.fail = ["apt-get install"]
    d = make_deps(tmp_path, sh, answers=["1"])
    install_distro(d)
    with pytest.raises(mp.Fail) as e:
        mp.do_setup(d, Args(distro="debian"))
    assert "package manager" in str(e.value)
    sh2 = FakeSh("")
    sh2.have = set()
    sh2.fail = ["pkg install"]
    with pytest.raises(mp.Fail):
        mp.do_setup(make_deps(tmp_path, sh2), Args())


def test_setup_refuses_a_distro_without_a_package_manager_we_know(tmp_path):
    sh = FakeSh(probe("os=alpine", "pm=apk"))
    d = make_deps(tmp_path, sh)
    install_distro(d)
    with pytest.raises(mp.Fail):
        mp.do_setup(d, Args(distro="debian"))


def test_gui_command_changes_only_the_desktop(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=["2", "4", "y"])
    install_distro(d)
    mp.save_state(d.paths, {"distro": "debian", "gui": "xfce", "user": "mesh", "size": "1600x720", "dpi": 120})
    mp.write_secret(d.paths, "abcd2345")
    assert mp.do_setup(d, Args(command="gui")) == 0
    cmds = [" ".join(a) for a, _ in sh.calls]
    assert not any(c.startswith("pkg ") or c.startswith("proot-distro install") for c in cmds)
    assert mp.load_state(d.paths)["gui"] == "openbox"
    assert mp.read_secret(d.paths) == "abcd2345"
    # and it needs a setup first
    with pytest.raises(mp.Fail):
        mp.do_setup(make_deps(tmp_path / "other"), Args(command="gui"))


def test_dry_run_runs_nothing_and_writes_nothing(tmp_path):
    sh = FakeSh("", dry=True)
    d = make_deps(tmp_path, sh, answers=["", ""])
    assert mp.do_setup(d, Args(dry_run=True)) == 0
    assert not os.path.exists(d.paths.state_file) and not os.path.exists(d.paths.secret_file)


def test_setup_ends_with_a_real_try_when_not_skipped(tmp_path):
    sh = FakeSh(probe(*FULL_BASE, "gui=xfce"))
    d = make_deps(tmp_path, sh, answers=[""], banners=["", "RFB 003.008", ""])
    install_distro(d)
    assert mp.do_setup(d, Args(distro="debian", no_test=False)) == 0
    assert sh.spawned and "env" in sh.spawned[0][0]
    assert any("It works" in line for line in d.lines)


def test_refuses_outside_termux(tmp_path):
    d = make_deps(tmp_path)
    d.environ = {}
    assert mp.main(["setup"], deps=d) == 1
    assert any("Termux" in line for line in d.lines)


# ---------------------------------------------------------------- start, stop, status, secret

STATE = {"distro": "debian", "gui": "xfce", "session": "startxfce4", "user": "mesh", "size": "1600x720", "dpi": 120}


def test_start_launches_in_the_background_and_waits_for_the_desktop(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["", "", "RFB 003.008"], alive=lambda pid: True)
    install_distro(d)
    assert mp.start_desktop(d, STATE, size="1920x864", dpi=140) is True
    args, log = sh.spawned[0]
    assert args[:6] == ["proot-distro", "login", "debian", "--user", "mesh", "--"]
    assert "MESH_SIZE=1920x864" in args and "MESH_DPI=140" in args and "MESH_SESSION=startxfce4" in args
    assert args[-2:] == ["sh", "/home/mesh/.meshphone/session.sh"]
    assert log == d.paths.start_log
    assert mp.read_pid(d.paths.outer_pid_file) == 4321
    cmds = [" ".join(a) for a, _ in sh.calls]
    assert any(c.startswith("pulseaudio --start") and "auth-ip-acl=127.0.0.1" in c for c in cmds)
    assert "termux-wake-lock" in cmds


def test_start_does_nothing_when_it_already_answers(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["RFB 003.008"])
    install_distro(d)
    assert mp.start_desktop(d, STATE) is True and sh.spawned == []


def test_start_gives_up_when_the_process_dies(tmp_path):
    d = make_deps(tmp_path, FakeSh(), banners=[""], alive=lambda pid: False)
    install_distro(d)
    assert mp.start_desktop(d, STATE, wait=30) is False


def test_start_needs_a_setup_first(tmp_path):
    with pytest.raises(mp.Fail):
        mp.start_desktop(make_deps(tmp_path), {})


def test_stop_ends_the_vnc_server_first(tmp_path):
    state = dict(STATE)
    live = {111, 222, 333}
    d = make_deps(tmp_path, alive=lambda pid: pid in live, banners=[""])
    folder = d.paths.user_dir("debian")
    os.makedirs(folder)
    open(os.path.join(folder, "xvnc.pid"), "w").write("111")
    open(os.path.join(folder, "session.pid"), "w").write("222")
    os.makedirs(d.paths.conf_dir)
    open(d.paths.outer_pid_file, "w").write("333")
    assert mp.stop_desktop(d, state) is True
    assert d.kills[0] == (111, signal.SIGTERM)
    assert {p for p, _ in d.kills} == {111, 222, 333}
    assert not os.path.exists(d.paths.outer_pid_file)


def test_status_rows_and_json(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["RFB 003.008"])
    install_distro(d)
    rows = mp.gather_rows(d, STATE)
    names = {r.name: r for r in rows}
    assert names["Desktop"].word == "XFCE" and names["Desktop session"].level == "ok"
    assert names["Termux tools"].level == "ok"
    text = mp.render_status(rows, mp.Style(False))
    assert "Mesh Phone" in text and "127.0.0.1:5901" in text
    # nothing set up yet
    rows = mp.gather_rows(make_deps(tmp_path / "x", FakeSh()), {})
    assert rows[-1].level == "wait" and "setup" in rows[-1].detail
    # --json for the app
    mp.save_state(d.paths, STATE)
    class A: json = True
    assert mp.do_status(d, A()) == 0
    data = json.loads(d.lines[-1])
    assert data["port"] == 5901 and data["configured"] and data["running"] and data["gui"] == "xfce" and data["host"] == "127.0.0.1"


def test_secret_prints_creates_and_rotates(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=[""])
    mp.save_state(d.paths, STATE)

    class A:
        json = False
        new = False
    assert mp.do_secret(d, A()) == 0
    first = d.lines[-1]
    assert first == mp.read_secret(d.paths) and len(first) == 8
    assert mp.do_secret(d, A()) == 0 and d.lines[-1] == first          # same one again
    A.new = True
    assert mp.do_secret(d, A()) == 0
    assert mp.read_secret(d.paths) != first
    assert any(i and i.strip() == mp.read_secret(d.paths) for _, i in sh.calls)     # the distro got the new one, on stdin
    A.new, A.json = False, True
    assert mp.do_secret(d, A()) == 0
    data = json.loads(d.lines[-1])
    assert data["secret"] == mp.read_secret(d.paths) and data["port"] == 5901


def test_logs_show_what_is_there(tmp_path):
    d = make_deps(tmp_path)
    mp.save_state(d.paths, STATE)
    folder = d.paths.user_dir("debian")
    os.makedirs(folder)
    open(os.path.join(folder, "xvnc.log"), "w").write("one\ntwo\nthree\n")

    class A:
        lines = 2
    assert mp.do_logs(d, A()) == 0
    shown = "\n".join(d.lines).splitlines()
    assert "two" in shown and "three" in shown and "one" not in shown


def test_new_secret_alphabet_has_no_lookalikes():
    for ch in "0O1lI":
        assert ch not in mp.SECRET_ALPHABET
    assert len({mp.new_secret() for _ in range(50)}) > 40


def test_rfb_banner_against_a_real_listener():
    import socket
    srv = socket.socket()
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port = srv.getsockname()[1]
    import threading

    def serve():
        c, _ = srv.accept()
        c.sendall(b"RFB 003.008\n")
        c.close()
    t = threading.Thread(target=serve, daemon=True)
    t.start()
    assert mp.rfb_banner("127.0.0.1", port, 2) == "RFB 003.008"
    t.join(2)
    srv.close()
    assert mp.rfb_banner("127.0.0.1", port, 0.3) == ""          # nothing there any more


# ---------------------------------------------------------------- the Tailscale row (like meshd's)

FIB = """Main:
  +-- 0.0.0.0/0 3 0 5
     |-- 0.0.0.0
        /0 universe UNICAST
     +-- 100.64.0.0/10 2 0 2
        |-- 100.100.100.100
           /32 universe UNICAST
        |-- 100.101.102.103
           /32 host LOCAL
     |-- 192.168.1.20
        /32 host LOCAL
"""


def test_tailnet_address_range():
    assert mp.is_tailnet_ip("100.64.0.1") and mp.is_tailnet_ip("100.127.255.254") and mp.is_tailnet_ip("100.101.102.103")
    assert not mp.is_tailnet_ip("100.63.0.1") and not mp.is_tailnet_ip("100.128.0.1") and not mp.is_tailnet_ip("192.168.1.20")
    assert not mp.is_tailnet_ip("") and not mp.is_tailnet_ip("fd7a::1")


def test_fib_trie_gives_only_the_phones_own_addresses():
    assert mp.parse_fib_trie(FIB) == ["100.101.102.103", "192.168.1.20"]      # not the route to 100.100.100.100


def test_ip_and_ifconfig_output():
    assert mp.parse_ip_addr("2: wlan0    inet 192.168.1.20/24 brd 1 scope global wlan0\n3: tun0    inet 100.101.102.103/32 scope global tun0") == ["192.168.1.20", "100.101.102.103"]
    assert mp.parse_ip_addr("tun0: flags\n        inet 100.101.102.103  netmask 255.255.255.255") == ["100.101.102.103"]
    assert mp.parse_ip_addr("inet addr:100.101.102.103  Mask:255.0.0.0") == ["100.101.102.103"]


class TsSh:
    def __init__(self, have=(), outputs=None):
        self.have = set(have)
        self.outputs = outputs or {}

    def which(self, name):
        return name if name in self.have else None

    def run(self, args, input=None, capture=False):
        out = self.outputs.get(args[0])
        return mp.Result(0, out) if out is not None else mp.Result(1, "")


def test_tailscale_with_the_command_matches_meshd():
    status = json.dumps({"BackendState": "Running", "Self": {"UserID": 7, "DNSName": "pixel.tail1234.ts.net.", "TailscaleIPs": ["100.1.2.3", "fd7a::1"]},
                         "User": {"7": {"LoginName": "franc@example.com"}}})
    ts = mp.tailscale_summary(TsSh({"tailscale"}, {"tailscale": status}))
    assert ts["state"] == "connected" and ts["name"] == "pixel" and ts["login"] == "franc@example.com" and ts["ip"] == "100.1.2.3"
    row = mp.tailscale_row(ts)
    assert (row.name, row.level, row.word, row.detail) == ("Tailscale", "ok", "connected", "pixel · franc@example.com")
    stopped = mp.tailscale_summary(TsSh({"tailscale"}, {"tailscale": json.dumps({"BackendState": "Stopped", "Self": {}})}))
    assert stopped["state"] == "off" and mp.tailscale_row(stopped).level == "wait"


def test_tailscale_on_a_phone_is_the_address_the_app_gives_it():
    nofile = lambda p: (_ for _ in ()).throw(OSError())
    ts = mp.tailscale_summary(TsSh(set()), read_file=lambda p: FIB)
    assert ts["state"] == "connected" and ts["ip"] == "100.101.102.103" and ts["login"] == ""
    row = mp.tailscale_row(ts)
    assert row.level == "ok" and row.detail == "100.101.102.103"              # no account name: Termux cannot ask the app
    via_ip = mp.tailscale_summary(TsSh({"ip"}, {"ip": "3: tun0    inet 100.90.80.70/32 scope global tun0"}), read_file=nofile)
    assert via_ip["state"] == "connected" and via_ip["ip"] == "100.90.80.70"
    off = mp.tailscale_summary(TsSh({"ip"}, {"ip": "2: wlan0    inet 192.168.1.20/24 scope global wlan0"}), read_file=nofile)
    assert off["state"] == "off"
    unknown = mp.tailscale_summary(TsSh(set()), read_file=nofile)
    assert unknown["state"] == "unknown" and mp.tailscale_row(unknown).word == "not seen"


def test_the_status_screen_and_json_carry_the_tailscale_row(tmp_path):
    d = make_deps(tmp_path, FakeSh(), banners=[""])
    mp.save_state(d.paths, STATE)
    install_distro(d)
    rows = mp.gather_rows(d, STATE)
    assert [r.name for r in rows][:2] == ["Termux tools", "Tailscale"]

    class A:
        json = True
    mp.do_status(d, A())
    assert "tailscale" in json.loads(d.lines[-1]) and "state" in json.loads(d.lines[-1])["tailscale"]


# ---------------------------------------------------------------- connect: what the Mesh app calls

def run_connect(d, wait=5.0):
    import contextlib
    import io

    class A:
        pass
    A.wait = wait
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        code = mp.do_connect(d, A())
    fields = dict(line.split("=", 1) for line in buf.getvalue().splitlines())
    return code, fields, buf.getvalue()


def test_connect_says_when_nothing_is_set_up(tmp_path):
    code, fields, _ = run_connect(make_deps(tmp_path))
    assert code == 1 and fields["ready"] == "false" and fields["setup"] == "true" and "setup" in fields["error"]


def test_connect_starts_the_desktop_and_prints_only_key_value_lines(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["", "RFB 003.008"], alive=lambda pid: True)
    install_distro(d)
    mp.save_state(d.paths, dict(STATE))
    mp.write_secret(d.paths, "abcd2345")
    code, fields, text = run_connect(d)
    assert code == 0
    assert fields == {"ready": "true", "host": "127.0.0.1", "port": "5901", "secret": "abcd2345", "size": "1600x720", "gui": "XFCE"}
    assert all("=" in line for line in text.splitlines())          # nothing else on stdout: the app reads every line
    assert sh.spawned                                                # it really started it


def test_connect_when_it_is_already_running_does_not_start_it_again(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["RFB 003.008"])
    install_distro(d)
    mp.save_state(d.paths, dict(STATE))
    mp.write_secret(d.paths, "abcd2345")
    code, fields, text = run_connect(d)
    assert code == 0 and fields["ready"] == "true" and sh.spawned == []
    assert all("=" in line for line in text.splitlines())


def test_connect_reports_a_desktop_that_does_not_come_up(tmp_path):
    d = make_deps(tmp_path, FakeSh(), banners=[""], alive=lambda pid: False)
    install_distro(d)
    mp.save_state(d.paths, dict(STATE))
    mp.write_secret(d.paths, "abcd2345")
    code, fields, _ = run_connect(d)
    assert code == 1 and fields["ready"] == "false" and fields["setup"] == "false" and "logs" in fields["error"]


def test_connect_without_a_saved_password_asks_for_setup(tmp_path):
    d = make_deps(tmp_path, FakeSh(), banners=["RFB 003.008"])
    install_distro(d)
    mp.save_state(d.paths, dict(STATE))
    code, fields, _ = run_connect(d)
    assert code == 1 and fields["setup"] == "true" and "password" in fields["error"]


# ---------------------------------------------------------------- apps

def apps_deps(tmp_path, probe_lines, answers=()):
    sh = FakeSh(probe("pm=apt-get", *probe_lines))
    d = make_deps(tmp_path, sh, answers=list(answers))
    install_distro(d)
    mp.save_state(d.paths, dict(STATE, pm="apt"))
    return d, sh


class AppsArgs:
    def __init__(self, names=(), list=False):
        self.names = list_(names)
        self.list = list


def list_(x):
    return [i for i in x]


def test_firefox_on_ubuntu_comes_from_mozillas_package_source(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"])
    assert mp.do_apps(d, AppsArgs(["firefox"])) == 0
    scripts = sh.scripts()
    ppa = next(i for i, s in enumerate(scripts) if "ppa:mozillateam/ppa" in s)
    install = next(i for i, s in enumerate(scripts) if "apt-get install -y firefox" in s and "software-properties" not in s)
    assert ppa < install                                          # the package source first: Ubuntu's own firefox is a snap
    assert "Pin-Priority: 1001" in scripts[ppa]


def test_firefox_on_debian_is_the_normal_package(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=debian"])
    mp.do_apps(d, AppsArgs(["firefox"]))
    assert not any("mozillateam" in s for s in sh.scripts())


def test_chromium_is_refused_on_ubuntu_and_installed_without_its_sandbox_on_debian(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"])
    assert mp.do_apps(d, AppsArgs(["chromium"])) == 1
    assert any("snap" in line for line in d.lines) and not any("apt-get install -y chromium" in s for s in sh.scripts())
    d, sh = apps_deps(tmp_path / "deb", ["os=debian"])
    assert mp.do_apps(d, AppsArgs(["chromium"])) == 0
    assert any("apt-get install -y chromium" in s for s in sh.scripts())
    assert any("--no-sandbox" in s for s in sh.scripts())


def test_the_terminal_app_is_the_one_of_the_current_desktop(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"])
    mp.do_apps(d, AppsArgs(["terminal"]))
    assert any("apt-get install -y xfce4-terminal" in s for s in sh.scripts())       # STATE says XFCE
    assert not any("mate-terminal" in s for s in sh.scripts())


def test_apps_menu_takes_several_numbers_and_leaves_out_what_is_not_available(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"], answers=["2 3"])
    assert mp.do_apps(d, AppsArgs()) == 0
    menu = "\n".join(d.lines)
    assert "Firefox" in menu and "LibreOffice" in menu and "Chromium" not in menu         # Chromium cannot be had on Ubuntu
    assert any("libreoffice-writer" in s for s in sh.scripts()) and any("firefox" in s for s in sh.scripts())


def test_apps_list_says_what_is_possible(tmp_path):
    d, _ = apps_deps(tmp_path, ["os=ubuntu"])
    assert mp.do_apps(d, AppsArgs(list=True)) == 0
    text = "\n".join(d.lines)
    assert "firefox" in text and "not here" in text


def test_apps_needs_a_setup_and_known_names(tmp_path):
    with pytest.raises(mp.Fail):
        mp.do_apps(make_deps(tmp_path), AppsArgs(["firefox"]))
    d, _ = apps_deps(tmp_path / "x", ["os=debian"])
    with pytest.raises(mp.Fail):
        mp.do_apps(d, AppsArgs(["notepad"]))


def test_choose_many_parses_numbers():
    a, _ = asker("2, 1 2")
    assert a.choose_many("Which?", [("a", ""), ("b", ""), ("c", "")]) == [0, 1]
    a, _ = asker("")
    assert a.choose_many("Which?", [("a", "")]) == []
    a, out = asker("9", "1")
    assert a.choose_many("Which?", [("a", "")]) == [0] and any("1 to 1" in line for line in out)
    with pytest.raises(mp.Fail):
        asker(interactive=False)[0].choose_many("Which?", [("a", "")])


def test_the_session_script_for_mate_fixes_the_panel_once_and_turns_effects_off():
    text = mp.session_script("1600x720", 120, "mate-session", "mate")
    assert "gsettings reset-recursively org.mate.panel" in text and "panel-v2" in text           # only once
    assert "default-layout default" in text and "compositing-manager false" in text
    assert 'dbus-launch --exit-with-session sh "$0" desktop' in text
    assert "xfwm4" not in text
    assert "use_compositing" in mp.session_script("1600x720", 120, "startxfce4", "xfce")
    assert "gsettings" not in mp.session_script("1600x720", 120, "startlxqt", "lxqt")
    for gui in ("mate", "xfce", "lxqt", "openbox", ""):
        assert subprocess.run(["sh", "-n", "-c", mp.session_script("1600x720", 120, "x", gui)]).returncode == 0


def test_start_writes_the_start_script_again_so_updates_reach_an_existing_desktop(tmp_path):
    sh = FakeSh()
    d = make_deps(tmp_path, sh, banners=["", "RFB 003.008"], alive=lambda pid: True)
    install_distro(d)
    mp.start_desktop(d, dict(STATE, gui="mate", session="mate-session"))
    writes = [i for a, i in sh.calls if a[-1] == mp.write_session_script_command()]
    assert writes and "org.mate.panel" in writes[0]


# ---------------------------------------------------------------- share (Remote Desktop)

class ShareSh(FakeSh):
    def __init__(self, probe_text, addresses=("192.168.1.20/24", "100.101.102.103/32"), have_xrdp=True):
        super().__init__(probe_text)
        self.addresses = list(addresses)
        self.have |= {"ip"}

    def run(self, args, input=None, capture=False):
        if args[:1] == ["ip"]:
            self.calls.append((list(args), input))
            return mp.Result(0, "\n".join(f"{i + 2}: eth{i}    inet {a} scope global" for i, a in enumerate(self.addresses)))
        return super().run(args, input, capture)


class ShareArgs:
    def __init__(self, action=None, lan=False, install=False, lines=True):
        self.action, self.lan, self.install, self.lines = action, lan, install, lines


def run_share(d, **kw):
    import contextlib
    import io
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        code = mp.do_share(d, ShareArgs(**kw))
    fields = dict(line.split("=", 1) for line in buf.getvalue().splitlines() if "=" in line)
    return code, fields


def share_deps(tmp_path, monkeypatch, probe_lines=("pm=apt-get", "os=ubuntu", "xrdp=1"), **sh_kw):
    sh = ShareSh(probe(*probe_lines), **sh_kw)
    d = make_deps(tmp_path, sh)
    install_distro(d)
    mp.save_state(d.paths, dict(STATE, pm="apt"))
    mp.write_secret(d.paths, "abcd2345")
    monkeypatch.setattr(mp, "port_open", lambda host, port, timeout=1.0: True)
    return d, sh


def test_share_binds_to_the_tailscale_address_and_hands_over_the_login(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch)
    code, f = run_share(d)
    assert code == 0 and f["ready"] == "true"
    assert (f["host"], f["port"], f["user"], f["password"], f["via"]) == ("100.101.102.103", "3390", "mesh", "abcd2345", "tailscale")
    scripts = sh.scripts()
    config = next(s for s in scripts if "xrdp.ini" in s)
    assert "port=tcp://100.101.102.103:3390" in config and "0.0.0.0" not in config
    assert sh.spawned and sh.spawned[0][0][-2:] == ["sh", mp.RDP_LAUNCHER]
    pw = [(a, i) for a, i in sh.calls if a[-1] == mp.rdp_password_script()]
    assert pw and pw[0][1] == "abcd2345\n" and "abcd2345" not in " ".join(pw[0][0])         # the password goes in on stdin
    order = [i for i, s in enumerate(scripts) if "xrdp.ini" in s or "chpasswd" in s or "/proc/[0-9]*" in s]
    assert scripts[order[0]] == mp.rdp_stop_script()                                         # a clean start


def test_share_without_tailscale_listens_on_the_wifi_and_says_so(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch, addresses=("192.168.1.20/24",))
    code, f = run_share(d)
    assert code == 0 and f["via"] == "lan" and f["host"] == "192.168.1.20"
    assert "port=tcp://0.0.0.0:3390" in next(s for s in sh.scripts() if "xrdp.ini" in s)


def test_share_lan_flag_opens_every_network_even_with_tailscale(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch)
    code, f = run_share(d, lan=True)
    assert f["via"] == "any" and f["addresses"].split(",")[0] == "100.101.102.103" and "192.168.1.20" in f["addresses"]


def test_share_asks_before_installing_and_installs_when_told(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch, probe_lines=("pm=apt-get", "os=ubuntu"))
    code, f = run_share(d)
    assert code == 1 and f["ready"] == "false" and f["install"] == "true" and "--install" in f["error"]
    assert not any("apt-get install" in s for s in sh.scripts())
    code, f = run_share(d, install=True)
    assert code == 0 and any("apt-get install -y xrdp xorgxrdp dbus-x11" in s for s in sh.scripts())


def test_share_is_not_offered_where_xrdp_is_not_packaged(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch, probe_lines=("pm=pacman", "os=arch"))
    code, f = run_share(d)
    assert code == 1 and "not available" in f["error"]


def test_share_needs_a_setup_and_a_network(tmp_path, monkeypatch):
    with pytest.raises(mp.Fail):
        mp.do_share(make_deps(tmp_path), ShareArgs())
    d, sh = share_deps(tmp_path / "n", monkeypatch, addresses=())
    code, f = run_share(d)
    assert code == 1 and "network" in f["error"]


def test_share_stop_ends_the_server_and_its_desktops(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch)
    code, f = run_share(d, action="stop")
    assert code == 0 and f["stopped"] == "true"
    assert mp.rdp_stop_script() in sh.scripts()


def test_share_status(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch)
    code, f = run_share(d, action="status")
    assert code == 0 and f["ready"] == "true" and f["installed"] == "true"
    monkeypatch.setattr(mp, "port_open", lambda host, port, timeout=1.0: False)
    code, f = run_share(d, action="status")
    assert code == 1 and f["ready"] == "false"


def test_share_in_words_for_a_person(tmp_path, monkeypatch):
    d, sh = share_deps(tmp_path, monkeypatch)
    assert mp.do_share(d, ShareArgs(lines=False)) == 0
    text = "\n".join(d.lines)
    assert "mstsc" in text and "100.101.102.103:3390" in text and "abcd2345" in text and "Tailscale" in text


def test_rdp_scripts_are_valid_shell_and_name_what_they_do():
    for text in (mp.rdp_config_script("100.1.2.3"), mp.rdp_password_script(), mp.rdp_stop_script()):
        assert subprocess.run(["sh", "-n", "-c", text]).returncode == 0, text
    config = mp.rdp_config_script("100.1.2.3", 3391)
    assert "port=tcp://100.1.2.3:3391" in config and 'session.sh" desktop' in config and "kill 0" in config
    assert "pkill" not in mp.rdp_stop_script()                  # small images have no pkill


def test_local_addresses_put_tailscale_first_and_skip_loopback(tmp_path):
    sh = ShareSh("", addresses=("127.0.0.1/8", "192.168.1.20/24", "169.254.3.4/16", "100.90.80.70/32", "192.168.1.20/24"))
    assert mp.local_addresses(sh) == ["100.90.80.70", "192.168.1.20"]


# ---------------------------------------------------------------- chrome, firefox tuning, doctor

def test_chrome_is_installed_from_googles_arm64_package_on_debian_and_ubuntu(tmp_path):
    for os_id in ("ubuntu", "debian"):
        d, sh = apps_deps(tmp_path / os_id, [f"os={os_id}"])
        assert mp.do_apps(d, AppsArgs(["chrome"])) == 0
        scripts = sh.scripts()
        deb = next(s for s in scripts if "google-chrome-stable_current_$A.deb" in s)
        assert "dpkg --print-architecture" in deb and "https://dl.google.com/linux/direct/" in deb
        assert any("chrome-flags.conf" in s and "--no-sandbox" in s for s in scripts)


def test_chrome_comes_first_in_the_menu_and_is_missing_on_arch_and_fedora(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"], answers=[""])
    mp.do_apps(d, AppsArgs())
    menu = [line for line in d.lines if line.strip().startswith("1)")]
    assert menu and "Google Chrome" in menu[0]
    for pm, os_id in (("pacman", "arch"), ("dnf", "fedora")):
        assert "no" in mp.app_plan(mp.APP_BY_KEY["chrome"], pm, os_id)[0].lower() or "not" in mp.app_plan(mp.APP_BY_KEY["chrome"], pm, os_id)[0].lower()


def test_chromium_on_ubuntu_points_to_chrome(tmp_path):
    reason = mp.app_plan(mp.APP_BY_KEY["chromium"], "apt", "ubuntu")[0]
    assert "Chrome" in reason and "snap" in reason


def test_firefox_is_set_up_light_for_a_phone(tmp_path):
    d, sh = apps_deps(tmp_path, ["os=ubuntu"])
    mp.do_apps(d, AppsArgs(["firefox"]))
    tune = next(s for s in sh.scripts() if "mesh-phone.js" in s)
    for pref in ("security.sandbox.content.level", "dom.ipc.processCount", "fission.autostart", "gfx.webrender.software"):
        assert pref in tune
    assert subprocess.run(["sh", "-n", "-c", tune]).returncode == 0
    assert "MOZ_DISABLE_RDD_SANDBOX=1" in mp.session_script("1600x720", 120, "mate-session", "mate")


def test_every_app_script_is_valid_shell():
    for a in mp.APPS:
        for text in list(a.script.values()) + list(a.prepare.values()) + ([a.after] if a.after else []):
            assert subprocess.run(["sh", "-n", "-c", text]).returncode == 0, (a.key, text[:80])


class PropSh:
    def __init__(self, props):
        self.props = props

    def run(self, args, input=None, capture=False):
        if args[0] == "getprop" and args[1] in self.props:
            return mp.Result(0, self.props[args[1]] + "\n")
        return mp.Result(1, "")

    def which(self, name):
        return name


def test_doctor_explains_the_android_process_limit_on_new_androids(tmp_path):
    d = make_deps(tmp_path, PropSh({"ro.build.version.sdk": "36", "ro.build.version.release": "16"}))
    d.read_file = lambda p: "MemTotal:        7864320 kB\n"
    assert mp.do_doctor(d, None) == 0
    text = "\n".join(d.lines)
    assert "Android  16 (API 36)" in text and "7680 MB" in text
    assert "Disable child process restrictions" in text and "settings_enable_monitor_phantom_procs" in text and "firefox 2>&1" in text
    d = make_deps(tmp_path / "old", PropSh({"ro.build.version.sdk": "29", "ro.build.version.release": "10"}))
    mp.do_doctor(d, None)
    assert "child process" not in "\n".join(d.lines)
