#!/usr/bin/env python3
"""DestinedFX README animation: recreates the real app screens (Analyzer,
Bot MT5 flow, START BOT, Trade Review) as a looping GIF. No stock images,
no profit promises; figures are the app's own labels."""
import math
import os
from PIL import Image, ImageDraw, ImageFont

W, H = 540, 960
BG = (5, 5, 8)
SURFACE = (18, 20, 28)
SURFACE2 = (28, 31, 42)
BORDER = (52, 56, 72)
TEXT = (240, 242, 248)
MUTED = (150, 156, 172)
GOLD = (201, 162, 39)
GOLD_L = (245, 197, 66)
GREEN = (0, 195, 137)
RED = (235, 87, 87)
BLUE = (47, 128, 237)
CYAN = (0, 200, 220)

F = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
FB = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
FM = "/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf"


def font(size, bold=True, mono=False):
    return ImageFont.truetype(FM if mono else (FB if bold else F), size)


def rr(d, box, r, fill=None, outline=None, width=1):
    d.rounded_rectangle(box, radius=r, fill=fill, outline=outline, width=width)


def text(d, xy, s, size=20, color=TEXT, bold=True, mono=False, anchor="la"):
    d.text(xy, s, font=font(size, bold, mono), fill=color, anchor=anchor)


def phone(d):
    rr(d, (70, 40, 470, 920), 44, fill=SURFACE, outline=BORDER, width=3)
    rr(d, (215, 58, 325, 76), 9, fill=(0, 0, 0))


def tabs(d, active):
    labels = ["Analyzer", "Bot", "Trade Review"]
    for i, label in enumerate(labels):
        x = 86 + i * 128
        col = GOLD_L if label == active else MUTED
        text(d, (x + 56, 884), label, 17, col, anchor="ma")
        if label == active:
            d.line((x + 16, 872, x + 96, 872), fill=GOLD, width=3)


def icon(d, cx, cy, s=1.0):
    # Gold D with ascending candles, matching the app icon.
    x0, y0 = cx - 55 * s, cy - 60 * s
    d.rounded_rectangle((x0, y0, x0 + 105 * s, y0 + 120 * s), radius=28 * s,
                        outline=GOLD, width=max(2, int(10 * s)))
    d.rectangle((x0, y0, x0 + 34 * s, y0 + 120 * s), fill=BG)
    d.line((x0 + 8 * s, y0, x0 + 8 * s, y0 + 120 * s), fill=GOLD, width=max(2, int(10 * s)))
    for i, (h, col) in enumerate([(38, GREEN), (56, GOLD_L), (78, GREEN)]):
        bx = x0 + (30 + i * 24) * s
        by = y0 + 96 * s - h * s
        d.line((bx + 6 * s, by - 10 * s, bx + 6 * s, by + h * s), fill=col, width=max(2, int(3 * s)))
        d.rectangle((bx, by, bx + 13 * s, by + h * 0.72 * s), fill=col)


def scene_icon(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    s = 0.7 + 0.5 * min(1.0, t / 0.7)
    icon(d, W // 2, 400, s)
    text(d, (W // 2, 540), "DestinedFX", 44, TEXT, anchor="ma")
    text(d, (W // 2, 596), "Analyzer + MT5 Bot", 22, GOLD_L, anchor="ma")
    return img


CANDLES = [(0.30, 0.42), (0.38, 0.34), (0.34, 0.46), (0.44, 0.38), (0.40, 0.52),
           (0.50, 0.44), (0.46, 0.58), (0.56, 0.50), (0.52, 0.64), (0.62, 0.56),
           (0.58, 0.70), (0.68, 0.62), (0.64, 0.74), (0.72, 0.66)]


def scene_analyzer(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    phone(d)
    # 1.0.52 Analyzer: slim strategy rail + Live AI Analyzer header card,
    # exact in-app labels, DestinedFX blue highlight on the selected strategy.
    rr(d, (92, 92, 200, 236), 12, fill=SURFACE, outline=BORDER)
    text(d, (100, 100), "STRATEGY", 11, MUTED)
    for i, name in enumerate(["SMC", "ICT", "Order Blocks", "Liquidity",
                              "Supply & Demand"]):
        y = 120 + i * 22
        rr(d, (98, y, 194, y + 19), 6, fill=BLUE if i == 0 else SURFACE2)
        text(d, (104, y + 3), name, 10 if len(name) > 12 else 11, TEXT)
    rr(d, (208, 92, 448, 236), 12, fill=SURFACE, outline=BORDER)
    text(d, (220, 104), "Live AI Analyzer", 23, TEXT)
    text(d, (220, 140), "Pick a pair, choose your strategy,", 13, MUTED, bold=False)
    text(d, (220, 160), "and get an institutional-grade", 13, MUTED, bold=False)
    text(d, (220, 180), "trade plan.", 13, MUTED, bold=False)
    text(d, (220, 206), "XAUUSD · M15 · SMC · BUY 84%", 12, CYAN, mono=True)
    text(d, (96, 248), "2,412.50", 30, TEXT, mono=True)
    text(d, (444, 254), "● LIVE  M15", 16, GREEN, anchor="ra")
    # chart
    cx0, cy0, cx1, cy1 = 92, 292, 448, 560
    rr(d, (cx0, cy0, cx1, cy1), 10, fill=(10, 12, 18), outline=BORDER)
    shown = max(1, int(len(CANDLES) * min(1.0, t / 0.45)))
    cw = (cx1 - cx0 - 30) / len(CANDLES)
    for i, (o, c) in enumerate(CANDLES[:shown]):
        x = cx0 + 15 + i * cw
        yo, yc = cy1 - 24 - o * 175, cy1 - 24 - c * 175
        col = GREEN if c >= o else RED
        d.line((x + cw / 2, min(yo, yc) - 12, x + cw / 2, max(yo, yc) + 12), fill=col, width=2)
        d.rectangle((x + 2, min(yo, yc), x + cw - 2, max(yo, yc)), fill=col)
    if t > 0.45:  # FVG / OB zones
        a = min(1.0, (t - 0.45) / 0.2)
        d.rectangle((cx0 + 150, cy0 + 108, cx1 - 60, cy0 + 146),
                    fill=tuple(int(v * a + 10 * (1 - a)) for v in (16, 70, 52)))
        text(d, (cx0 + 158, cy0 + 114), "FVG", 14, GREEN)
        d.rectangle((cx0 + 90, cy0 + 168, cx0 + 210, cy0 + 206),
                    fill=tuple(int(v * a + 10 * (1 - a)) for v in (80, 64, 14)))
        text(d, (cx0 + 98, cy0 + 174), "ORDER BLOCK", 13, GOLD_L)
        text(d, (cx0 + 170, cy0 + 48), "BOS ↑", 16, CYAN)
    if t > 0.65:  # Entry / SL / TP lines draw in
        p = min(1.0, (t - 0.65) / 0.25)
        for y, label, col in [(cy0 + 130, "ENTRY", BLUE), (cy0 + 196, "SL", RED),
                              (cy0 + 66, "TP1", GREEN), (cy0 + 26, "TP2", GREEN)]:
            d.line((cx0 + 12, y, cx0 + 12 + (cx1 - cx0 - 110) * p, y), fill=col, width=2)
            if p > 0.8:
                text(d, (cx1 - 64, y - 10), label, 14, col, anchor="ra")
    # result card slides up
    slide = max(0.0, min(1.0, (t - 0.55) / 0.3))
    y = int(860 - slide * 272)
    rr(d, (92, y, 448, y + 252), 12, fill=SURFACE2, outline=BORDER)
    text(d, (112, y + 16), "BUY", 32, BLUE)
    text(d, (428, y + 20), "BULLISH 84%", 17, GREEN, anchor="ra")
    rows = [("CURRENT PRICE", "2,412.50"), ("Entry", "2,408.00"), ("SL", "2,396.00"),
            ("TP1", "2,432.00"), ("TP2", "2,448.00"), ("R:R", "1 : 2.0")]
    for i, (k, v) in enumerate(rows):
        ry = y + 66 + i * 30
        text(d, (112, ry), k, 17, MUTED, bold=False)
        text(d, (428, ry), v, 17, TEXT, mono=True, anchor="ra")
    tabs(d, "Analyzer")
    return img


def broker_rows(d, highlight=None):
    brokers = [("FBS", BLUE), ("Exness", GOLD_L), ("HFM", RED), ("Deriv", GREEN)]
    for i, (name, col) in enumerate(brokers):
        y = 330 + i * 92
        rr(d, (96, y, 444, y + 76), 12,
           fill=(24, 44, 34) if name == highlight else SURFACE2,
           outline=GREEN if name == highlight else BORDER, width=2)
        d.ellipse((116, y + 16, 160, y + 60), fill=col)
        text(d, (138, y + 26), name[:1], 20, BG, anchor="ma")
        text(d, (176, y + 24), name, 22, TEXT)
        text(d, (428, y + 26), "›", 24, MUTED, anchor="ra")


def scene_bot(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    phone(d)
    if t < 0.4:
        text(d, (96, 96), "BROKERS · SAVED ACCOUNTS", 24, TEXT)
        rr(d, (96, 140, 264, 192), 10, fill=BLUE)
        text(d, (180, 154), "Open a demo account", 14, TEXT, anchor="ma")
        rr(d, (276, 140, 444, 192), 10, fill=SURFACE2, outline=BORDER)
        text(d, (360, 154), "Open a live account", 14, TEXT, anchor="ma")
        rr(d, (96, 212, 444, 268), 10, fill=SURFACE2, outline=BORDER)
        text(d, (116, 228), "Search for your broker", 17, MUTED, bold=False)
        broker_rows(d, highlight="Deriv" if t > 0.28 else None)
    elif t < 0.72:
        text(d, (96, 96), "‹ BROKERS", 16, CYAN)
        d.ellipse((96, 140, 156, 200), fill=GREEN)
        text(d, (126, 156), "D", 28, BG, anchor="ma")
        text(d, (172, 148), "Deriv", 30, TEXT)
        text(d, (172, 184), "MT5 account sign-in", 16, MUTED, bold=False)
        for i, (label, value) in enumerate([("Login ID", "••••••492"),
                                            ("Password", "••••••••••"),
                                            ("Server", "Deriv-Demo  ▾")]):
            y = 250 + i * 112
            text(d, (96, y), label, 16, MUTED)
            rr(d, (96, y + 28, 444, y + 92), 10, fill=SURFACE2, outline=BORDER)
            shown = value[:max(1, int(len(value) * min(1.0, (t - 0.4) / 0.25)))]
            text(d, (116, y + 46), shown, 20, TEXT, mono=True)
        rr(d, (96, 610, 444, 682), 12, fill=GREEN if t > 0.62 else BLUE)
        text(d, (270, 630), "SIGNING IN…" if t > 0.62 else "SIGN IN", 22, BG if t > 0.62 else TEXT, anchor="ma")
    else:
        dashboard(d, running=False, t=(t - 0.72) / 0.28)
    tabs(d, "Bot")
    return img


def dashboard(d, running, t=1.0, notify=False):
    text(d, (96, 96), "BOT · DEMO TRADING", 19, TEXT)
    text(d, (444, 96), "● LIVE", 15, GREEN, anchor="ra")
    text(d, (96, 126), "Deriv • DEMO • Deriv-Demo", 15, GREEN, mono=True)
    text(d, (96, 158), "BOT STATUS: " + ("Running" if running else "Stopped"),
         18, GREEN if running else MUTED)
    for i, s in enumerate(["SMC Confluence", "Liquidity", "Silver Bullet"]):
        x = 96 + i * 118
        rr(d, (x, 192, x + 110, 228), 8, fill=BLUE if i == 0 else SURFACE2)
        text(d, (x + 55, 201), s, 11, TEXT, anchor="ma")
    rr(d, (96, 244, 264, 308), 12, fill=GREEN if not running else SURFACE2)
    text(d, (180, 264), "START BOT", 19, BG if not running else MUTED, anchor="ma")
    rr(d, (276, 244, 444, 308), 12, fill=RED if running else SURFACE2)
    text(d, (360, 264), "STOP BOT", 19, TEXT if running else MUTED, anchor="ma")
    for i, label in enumerate(["QUOTES", "CHART", "TRADE", "HISTORY", "ACCOUNT"]):
        x = 88 + i * 74
        col = GOLD_L if label == "TRADE" else MUTED
        text(d, (x + 34, 330), label, 12, col, anchor="ma")
    d.line((88, 356, 452, 356), fill=BORDER, width=2)
    rows = [("Balance", "10,000.00"), ("Equity", "10,035.50" if running else "10,000.00"),
            ("Margin", "120.00" if running else "0.00"),
            ("Free margin", "9,915.50" if running else "10,000.00")]
    for i, (k, v) in enumerate(rows):
        y = 380 + i * 44
        text(d, (96, y), k, 17, MUTED, bold=False)
        text(d, (444, y), v, 17, TEXT, mono=True, anchor="ra")
    if running:
        y = 580
        rr(d, (96, y, 444, y + 96), 12, fill=SURFACE2, outline=GREEN, width=2)
        text(d, (116, y + 14), "XAUUSD  BUY 0.01", 19, TEXT)
        text(d, (424, y + 14), "+35.50", 19, GREEN, mono=True, anchor="ra")
        text(d, (116, y + 52), "SL 2,396.00   TP 2,432.00", 15, MUTED, mono=True)
    if notify:
        drop = min(1.0, t / 0.25)
        y = int(-90 + drop * 150)
        rr(d, (86, y, 454, y + 84), 16, fill=(30, 34, 46), outline=BORDER)
        icon(d, 126, y + 42, 0.32)
        text(d, (162, y + 14), "Trade opened", 18, TEXT)
        text(d, (162, y + 44), "XAUUSD BUY 0.01 · Entry 2,408.00", 14, MUTED, bold=False)


def scene_start(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    phone(d)
    dashboard(d, running=t > 0.25, t=t, notify=t > 0.45)
    tabs(d, "Bot")
    return img


def scene_review(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    phone(d)
    text(d, (96, 96), "TRADE REVIEW", 22, TEXT)
    text(d, (444, 96), "SHARE ⤴", 16, GOLD_L, anchor="ra")
    rr(d, (96, 150, 444, 300), 14, fill=SURFACE2, outline=BORDER)
    text(d, (270, 176), "TOTAL P/L", 15, MUTED, anchor="ma")
    text(d, (270, 206), "+105.00", 42, GREEN, mono=True, anchor="ma")
    text(d, (270, 262), "Win rate 67% · 3 trades", 17, MUTED, anchor="ma")
    trades = [("XAUUSD BUY", "+60.00", GREEN), ("EURUSD SELL", "+45.00", GREEN),
              ("GBPUSD BUY", "0.00", MUTED)]
    for i, (name, pnl, col) in enumerate(trades):
        y = 340 + i * 104
        rr(d, (96, y, 444, y + 86), 12, fill=SURFACE2, outline=BORDER)
        text(d, (116, y + 16), name, 19, TEXT)
        text(d, (424, y + 16), pnl, 19, col, mono=True, anchor="ra")
        text(d, (116, y + 50), "Closed · real broker history", 14, MUTED, bold=False)
    tabs(d, "Trade Review")
    return img


def scene_end(t):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    icon(d, W // 2, 360, 1.1)
    text(d, (W // 2, 500), "DestinedFX", 46, TEXT, anchor="ma")
    text(d, (W // 2, 560), "Analyzer + Bot", 26, GOLD_L, anchor="ma")
    text(d, (W // 2, 612), "SMC/ICT · MT5 · 4 brokers", 19, MUTED, anchor="ma")
    return img


SCENES = [(1.0, scene_icon), (3.5, scene_analyzer), (3.0, scene_bot),
          (2.0, scene_start), (1.5, scene_review), (1.0, scene_end)]


def main():
    fps = 10
    frames = []
    frame_dir = os.path.join(os.path.dirname(__file__), "destinedfx-demo-frames")
    os.makedirs(frame_dir, exist_ok=True)
    index = 0
    for duration, scene in SCENES:
        count = int(duration * fps)
        for i in range(count):
            frame = scene(i / count)
            frames.append(frame)
            if i in (0, count // 2, count - 1):
                frame.save(os.path.join(frame_dir, f"frame-{index:03d}.png"))
            index += 1
    out = os.path.join(os.path.dirname(__file__), "destinedfx-demo.gif")
    frames[0].save(out, save_all=True, append_images=frames[1:],
                   duration=int(1000 / fps), loop=0, optimize=True)
    print(out, os.path.getsize(out), "bytes", len(frames), "frames")


if __name__ == "__main__":
    main()
