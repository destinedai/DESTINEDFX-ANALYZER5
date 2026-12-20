import os
import shutil
import subprocess
import sys
import textwrap
import time
from pathlib import Path

import pytest

SCRIPT = Path(__file__).parent / "linux-host" / "x11-inspect.py"
pytestmark = pytest.mark.skipif(not shutil.which("Xvfb"), reason="Xvfb not installed")

# Creates one window on $DISPLAY and keeps it for a few seconds. mode: painted|black|unmapped|offscreen
WINDOW = textwrap.dedent(
    """
    import ctypes, sys, time
    X = ctypes.CDLL("libX11.so.6")
    W = ctypes.c_ulong
    X.XOpenDisplay.restype = ctypes.c_void_p
    X.XDefaultRootWindow.restype = W
    X.XCreateSimpleWindow.restype = W
    X.XCreateSimpleWindow.argtypes = [ctypes.c_void_p, W, ctypes.c_int, ctypes.c_int, ctypes.c_uint, ctypes.c_uint,
                                      ctypes.c_uint, ctypes.c_ulong, ctypes.c_ulong]
    X.XDefaultGC.restype = ctypes.c_void_p
    X.XFillRectangle.argtypes = [ctypes.c_void_p, W, ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_uint, ctypes.c_uint]
    X.XSetForeground.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_ulong]
    X.XStoreName.argtypes = [ctypes.c_void_p, W, ctypes.c_char_p]
    X.XMapWindow.argtypes = [ctypes.c_void_p, W]
    mode = sys.argv[1]
    d = X.XOpenDisplay(None)
    root = X.XDefaultRootWindow(d)
    x = 5000 if mode == "offscreen" else 100
    w = X.XCreateSimpleWindow(d, root, x, 100, 400, 300, 0, 0, 0xFFFFFF if mode != "black" else 0)
    X.XStoreName(d, w, b"MetaTrader 5 Setup")
    if mode != "unmapped":
        X.XMapWindow(d, w)
    X.XFlush(d)
    print(hex(w), flush=True)
    time.sleep(8)
    """
)


@pytest.fixture()
def display():
    proc = subprocess.Popen(["Xvfb", "-displayfd", "1", "-screen", "0", "800x600x24", "-nolisten", "tcp"],
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    number = proc.stdout.readline().strip()
    assert number.isdigit(), "Xvfb did not report a display"
    yield f":{number}"
    proc.kill()
    proc.wait()


def inspect(display, *args):
    env = {**os.environ, "DISPLAY": display}
    return subprocess.run([sys.executable, "-I", str(SCRIPT), *args], env=env, capture_output=True, text=True, timeout=60)


def with_window(display, mode):
    env = {**os.environ, "DISPLAY": display}
    proc = subprocess.Popen([sys.executable, "-I", "-c", WINDOW, mode], env=env, stdout=subprocess.PIPE, text=True)
    wid = proc.stdout.readline().strip()
    time.sleep(0.3)
    return proc, wid


def test_no_display_is_reported_not_a_crash():
    out = subprocess.run([sys.executable, "-I", str(SCRIPT)], env={"PATH": "/usr/bin", "DISPLAY": ":65000"},
                         capture_output=True, text=True, timeout=60)
    assert out.returncode == 2 and "cannot open X display" in out.stdout


def test_empty_display_says_no_windows_and_all_black(display):
    out = inspect(display)
    assert "VERDICT: X has NO windows" in out.stdout
    assert "0 of 480000 pixels are non-black" in out.stdout


def test_painted_window_is_seen_with_pixels(display):
    proc, wid = with_window(display, "painted")
    try:
        out = inspect(display).stdout
        assert "'MetaTrader 5 Setup'" in out and "400x300+100+100 viewable" in out
        assert "120000 of 480000 pixels are non-black" in out and "VERDICT: X shows content" in out
    finally:
        proc.kill()


def test_mapped_but_black_window_is_reported_as_not_painting(display):
    proc, wid = with_window(display, "black")
    try:
        assert "VERDICT: a mapped on-screen window exists but the framebuffer is ALL BLACK" in inspect(display).stdout
    finally:
        proc.kill()


def test_unmapped_window_is_reported_hidden_and_show_fixes_it(display):
    proc, wid = with_window(display, "unmapped")
    try:
        assert "none is mapped/visible" in inspect(display).stdout
        shown = inspect(display, "--show", wid)
        assert shown.returncode == 0 and "after : " in shown.stdout and "+0+0 viewable" in shown.stdout
        assert "VERDICT: X shows content" in inspect(display).stdout
    finally:
        proc.kill()


def test_offscreen_window_is_reported_and_show_moves_it(display):
    proc, wid = with_window(display, "offscreen")
    try:
        assert "OFF-SCREEN" in inspect(display).stdout
        assert "+0+0 viewable" in inspect(display, "--show", wid).stdout
        assert "VERDICT: X shows content" in inspect(display).stdout
    finally:
        proc.kill()


def test_show_unknown_window_fails_cleanly(display):
    out = inspect(display, "--show", "0x123456")
    assert out.returncode == 3 and "does not exist" in out.stdout
