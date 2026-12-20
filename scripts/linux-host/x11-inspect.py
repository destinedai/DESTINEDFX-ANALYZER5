#!/usr/bin/env python3
"""Read-only X11 inspector with NO extra packages (uses the libX11 the image already has).

The Codespaces image has no xwininfo/xdotool/wmctrl/ImageMagick and no window manager, so this
answers "is the installer wizard window there, mapped, on-screen, and does X contain pixels?"

  DISPLAY=:99 python3 scripts/linux-host/x11-inspect.py            # window tree + pixel check
  DISPLAY=:99 python3 scripts/linux-host/x11-inspect.py --show 0x600003   # map + move ONE window to 0,0 and raise it

Reading changes nothing. --show only maps/moves/raises the window id you name (no kill, no input).
Verdict lines start with VERDICT: so they are easy to read from a screenshot.
"""
import argparse
import ctypes
import ctypes.util
import os
import sys

lib_name = ctypes.util.find_library("X11") or "libX11.so.6"
try:
    X = ctypes.CDLL(lib_name)
except OSError as exc:
    sys.exit(f"FAIL: cannot load libX11 ({exc})")

Window = ctypes.c_ulong


class Attrs(ctypes.Structure):
    _fields_ = [
        ("x", ctypes.c_int), ("y", ctypes.c_int), ("width", ctypes.c_int), ("height", ctypes.c_int),
        ("border_width", ctypes.c_int), ("depth", ctypes.c_int), ("visual", ctypes.c_void_p),
        ("root", Window), ("klass", ctypes.c_int), ("bit_gravity", ctypes.c_int),
        ("win_gravity", ctypes.c_int), ("backing_store", ctypes.c_int),
        ("backing_planes", ctypes.c_ulong), ("backing_pixel", ctypes.c_ulong),
        ("save_under", ctypes.c_int), ("colormap", ctypes.c_ulong), ("map_installed", ctypes.c_int),
        ("map_state", ctypes.c_int), ("all_event_masks", ctypes.c_long),
        ("your_event_mask", ctypes.c_long), ("do_not_propagate_mask", ctypes.c_long),
        ("override_redirect", ctypes.c_int), ("screen", ctypes.c_void_p),
    ]


class Image(ctypes.Structure):
    _fields_ = [
        ("width", ctypes.c_int), ("height", ctypes.c_int), ("xoffset", ctypes.c_int),
        ("format", ctypes.c_int), ("data", ctypes.POINTER(ctypes.c_ubyte)), ("byte_order", ctypes.c_int),
        ("bitmap_unit", ctypes.c_int), ("bitmap_bit_order", ctypes.c_int), ("bitmap_pad", ctypes.c_int),
        ("depth", ctypes.c_int), ("bytes_per_line", ctypes.c_int), ("bits_per_pixel", ctypes.c_int),
    ]


X.XOpenDisplay.restype = ctypes.c_void_p
X.XOpenDisplay.argtypes = [ctypes.c_char_p]
X.XDefaultRootWindow.restype = Window
X.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
X.XQueryTree.argtypes = [ctypes.c_void_p, Window, ctypes.POINTER(Window), ctypes.POINTER(Window),
                         ctypes.POINTER(ctypes.POINTER(Window)), ctypes.POINTER(ctypes.c_uint)]
X.XGetWindowAttributes.argtypes = [ctypes.c_void_p, Window, ctypes.POINTER(Attrs)]
X.XFetchName.argtypes = [ctypes.c_void_p, Window, ctypes.POINTER(ctypes.c_char_p)]
X.XGetImage.restype = ctypes.POINTER(Image)
X.XGetImage.argtypes = [ctypes.c_void_p, Window, ctypes.c_int, ctypes.c_int, ctypes.c_uint,
                        ctypes.c_uint, ctypes.c_ulong, ctypes.c_int]
X.XFree.argtypes = [ctypes.c_void_p]
X.XMapRaised.argtypes = [ctypes.c_void_p, Window]
X.XMoveWindow.argtypes = [ctypes.c_void_p, Window, ctypes.c_int, ctypes.c_int]
X.XFlush.argtypes = [ctypes.c_void_p]
X.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
X.XCloseDisplay.argtypes = [ctypes.c_void_p]

# Xlib's default error handler exits the process (e.g. a window that vanished between calls).
X_ERRORS = []
_HANDLER_T = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)


def _on_x_error(_display, _event):
    X_ERRORS.append(1)
    return 0


_KEEP_HANDLER = _HANDLER_T(_on_x_error)
X.XSetErrorHandler.argtypes = [_HANDLER_T]
X.XSetErrorHandler(_KEEP_HANDLER)

STATES = {0: "unmapped", 1: "unviewable", 2: "viewable"}


def name_of(dpy, win):
    out = ctypes.c_char_p()
    if X.XFetchName(dpy, win, ctypes.byref(out)) and out.value:
        text = out.value.decode("utf-8", "replace")
        X.XFree(out)
        return text
    return ""


def children(dpy, win):
    root, parent, kids, count = Window(), Window(), ctypes.POINTER(Window)(), ctypes.c_uint()
    if not X.XQueryTree(dpy, win, ctypes.byref(root), ctypes.byref(parent), ctypes.byref(kids), ctypes.byref(count)):
        return []
    found = [kids[i] for i in range(count.value)]
    if kids:
        X.XFree(kids)
    return found


def attrs(dpy, win):
    a = Attrs()
    ok = X.XGetWindowAttributes(dpy, win, ctypes.byref(a))
    X.XSync(dpy, 0)
    return a if ok else None


def walk(dpy, win, depth, rows):
    for kid in children(dpy, win):
        a = attrs(dpy, kid)
        if a:
            rows.append((depth, kid, a, name_of(dpy, kid)))
        walk(dpy, kid, depth + 1, rows)


def pixels(dpy, root, width, height):
    """Non-black pixel count and bounding box of the whole root framebuffer (what VNC would send)."""
    img = X.XGetImage(dpy, root, 0, 0, width, height, 0xFFFFFFFF, 2)  # ZPixmap
    if not img:
        return None
    im = img.contents
    bpp = max(im.bits_per_pixel // 8, 1)
    raw = ctypes.string_at(im.data, im.bytes_per_line * im.height)
    nonblack = 0
    minx = miny = 10**9
    maxx = maxy = -1
    for y in range(im.height):
        row = raw[y * im.bytes_per_line:(y + 1) * im.bytes_per_line]
        for x in range(im.width):
            if any(row[x * bpp:x * bpp + 3]):
                nonblack += 1
                minx, maxx = min(minx, x), max(maxx, x)
                miny, maxy = min(miny, y), max(maxy, y)
    return nonblack, (minx, miny, maxx, maxy) if nonblack else None, im.width * im.height


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--show", metavar="WINDOW_ID", help="map + move to 0,0 + raise this one window (decimal or 0x hex)")
    args = ap.parse_args()
    display = os.environ.get("DISPLAY", "")
    print(f"DISPLAY={display or '(unset)'}")
    dpy = X.XOpenDisplay(None)
    if not dpy:
        print(f"VERDICT: cannot open X display {display!r}: Xvfb is not reachable for this user.")
        return 2
    root = X.XDefaultRootWindow(dpy)
    ra = attrs(dpy, root)
    print(f"root 0x{root:x} {ra.width}x{ra.height} depth {ra.depth}")

    if args.show:
        wid = int(args.show, 0)
        a = attrs(dpy, wid)
        if not a:
            print(f"FAIL: window {args.show} does not exist")
            return 3
        print(f"before: 0x{wid:x} {a.width}x{a.height}+{a.x}+{a.y} {STATES.get(a.map_state)}")
        X.XMoveWindow(dpy, wid, 0, 0)
        X.XMapRaised(dpy, wid)
        X.XSync(dpy, 0)
        a = attrs(dpy, wid)
        print(f"after : 0x{wid:x} {a.width}x{a.height}+{a.x}+{a.y} {STATES.get(a.map_state)}")
        X.XCloseDisplay(dpy)
        return 0

    rows = []
    walk(dpy, root, 1, rows)
    print(f"\n{len(rows)} windows (depth id size+pos state override_redirect name):")
    shown = 0
    for depth, wid, a, nm in rows:
        # skip the many 1x1 / unnamed Wine helper windows unless they are mapped and big
        interesting = bool(nm) or (a.map_state == 2 and a.width > 20 and a.height > 20)
        if interesting:
            shown += 1
            print(f"{'  ' * depth}0x{wid:x} {a.width}x{a.height}+{a.x}+{a.y} {STATES.get(a.map_state, a.map_state)}"
                  f"{' OR' if a.override_redirect else ''} {nm!r}")
    if not shown:
        print("  (no named or visible-sized windows)")

    visible = [r for r in rows if r[2].map_state == 2 and r[2].width > 50 and r[2].height > 50]
    onscreen = [r for r in visible if r[2].x < ra.width and r[2].y < ra.height and r[2].x + r[2].width > 0 and r[2].y + r[2].height > 0]
    px = pixels(dpy, root, ra.width, ra.height)
    if px:
        nb, box, total = px
        print(f"\nframebuffer: {nb} of {total} pixels are non-black" + (f", bounding box {box}" if box else ""))
    print("")
    if not rows:
        print("VERDICT: X has NO windows. The installer never created its wizard (stuck before drawing), or it runs on another DISPLAY.")
    elif not visible:
        print("VERDICT: windows exist but none is mapped/visible: the wizard is hidden/unmapped. Try: --show <id> on the window named like the installer.")
    elif not onscreen:
        print("VERDICT: a visible-size window exists but is OFF-SCREEN. Try: --show <id>.")
    elif px and px[0] == 0:
        print("VERDICT: a mapped on-screen window exists but the framebuffer is ALL BLACK: the app has not painted (stuck/not drawing).")
    else:
        print("VERDICT: X shows content. If noVNC is still black the problem is x11vnc/noVNC, not the wizard: restart x11vnc only (vnc-up.sh).")
    X.XCloseDisplay(dpy)
    return 0


if __name__ == "__main__":
    sys.exit(main())
