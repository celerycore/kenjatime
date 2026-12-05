"""Record contact colors and projectile removal frames from the original MUGEN executable."""

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import zipfile

from PIL import ImageGrab


ARCHIVE_SHA = "67f55cafa49107f29e4317a245e35b17a718044de8e88ee824ad64862667b356"
ATTACKER = [(40, 180, 240), (20, 190, 70), (240, 70, 15)]
DEFENDER = [(96, 120, 144), (120, 100, 160), (56, 200, 104)]
READY = (45, 125, 55)
ADD = (64, -32, 32)
MUL = (192, 320, 256)
PROJECTILE_MARKERS = {
    "timed": (205, 42, 187),
    "expired": (247, 144, 13),
    "shot": (55, 226, 174),
    "hit": (170, 23, 239),
    "clash-left": (20, 143, 219),
    "cancelled-left": (240, 214, 28),
    "clash-right": (155, 92, 21),
    "cancelled-right": (222, 76, 142),
}
PAUSE_CASES = ("projectile-hit-pause", "projectile-guard-pause")
HELD_HIT = "projectile-held-hit"
HELD_GUARD = "projectile-held-guard"
HELD_CLASH = "projectile-held-clash"
HELD_HIT_LEADING = "projectile-held-hit-leading"
HELD_GUARD_TRAILING = "projectile-held-guard-trailing"
HELD_HIT_MIDDLE = "projectile-held-hit-middle"
HELD_CONTACT_TIMES = {
    HELD_HIT: [1, -1], HELD_GUARD: [-1, 2],
    HELD_HIT_LEADING: [-1, 4], HELD_GUARD_TRAILING: [1, -1],
    HELD_HIT_MIDDLE: [2, -1, 4],
}
# Impact is six ticks after launch. These AIR lengths place it before a hold,
# during a hold, inside a finite element, and on either side of a loop boundary.
REUSED_CONTACT_TIMES = {
    "projectile-reuse-hit": (4, 6),
    "projectile-reuse-guard-loop": (2, 2),
    "projectile-reuse-hit-boundary": (3, 4),
    "projectile-reuse-hit-before-hold": (10, -1),
    "projectile-reuse-guard-in-hold": (2, -1),
}
CONTACT_CASES = (*PAUSE_CASES, *HELD_CONTACT_TIMES, *REUSED_CONTACT_TIMES)
GUARD_CASES = ("guard", "projectile-guard-pause", HELD_GUARD, HELD_GUARD_TRAILING,
               "projectile-reuse-guard-loop", "projectile-reuse-guard-in-hold")
LIFECYCLE_CASES = ("projectile-lifecycle", HELD_CLASH)
PAUSE_MARKERS = dict(zip(("flight-1", "flight-2", "removal-1", "removal-2"), PROJECTILE_MARKERS.values()))
ORIGIN_MARKERS = dict(zip(
    ("p1-right", "p2-right", "left", "right", "p1-left", "p2-left", "front", "back"),
    PROJECTILE_MARKERS.values(),
))
ORIGIN_CASES = ("projectile-origin", "projectile-origin-shifted")
TIMED_CASE = "projectile-timed-motion"
TIMED_MARKERS = dict(zip(("linear", "linear-end", "accelerated", "accelerated-end", "instant", "instant-end", "plain"),
                         PROJECTILE_MARKERS.values()))
SAME_ACTION_CASE = "projectile-same-action"
SAME_ACTION_MARKERS = dict(zip(("timed-1", "timed-2", "timed-3", "zero-1", "zero-2", "zero-3", "held", "zero-held"),
                               PROJECTILE_MARKERS.values()))
SAME_ACTION_MARKERS.update({
    "to-hold-1": (93, 21, 181), "to-hold-2": (18, 210, 144),
    "in-hold-1": (172, 39, 71), "in-hold-2": (221, 110, 53),
})
HELD_END_CASE = "projectile-held-removal"
HELD_END_MARKERS = {**TIMED_MARKERS, "accelerated-hold": (93, 21, 181), "instant-hold": (18, 210, 144)}
CASE_MARKERS = {
    HELD_END_CASE: HELD_END_MARKERS,
    SAME_ACTION_CASE: SAME_ACTION_MARKERS,
    TIMED_CASE: TIMED_MARKERS,
    **dict.fromkeys(LIFECYCLE_CASES, PROJECTILE_MARKERS),
    **dict.fromkeys(ORIGIN_CASES, ORIGIN_MARKERS),
    **dict.fromkeys(CONTACT_CASES, PAUSE_MARKERS),
    HELD_HIT_MIDDLE: {**PAUSE_MARKERS, "removal-3": (93, 21, 181)},
}
SCREEN_OFFSETS = {"left": 24, "right": -24, "front": 58, "back": -58}
# Slow multi-hit shots stay inside the defender's hurtbox across every hit,
# exposing hitpause, guard pause, miss delay, flight animation and removal.
MULTI_HIT_CASES = {
    "projectile-multihit": {"hits": 3, "misstime": 4, "pausetime": "3,6", "guard": "5,9"},
    "projectile-multihit-guard": {"hits": 3, "misstime": 4, "pausetime": "3,6", "guard": "5,9"},
    "projectile-multihit-nomiss": {"hits": 3, "misstime": 0, "pausetime": "2,6", "guard": "5,9"},
    "projectile-multihit-nopause": {"hits": 3, "misstime": 4, "pausetime": "0,6", "guard": "0,9"},
    "projectile-multihit-keep": {"hits": 2, "misstime": 2, "pausetime": "3,6", "guard": "5,9",
                                 "remove": 0, "lifetime": 12, "animated": True},
}
MULTI_HIT_MARKERS = dict(zip(("flight-1", "flight-2", "flight-3", "removal-1", "removal-2"), PROJECTILE_MARKERS.values()))
CASE_MARKERS.update(dict.fromkeys(MULTI_HIT_CASES, MULTI_HIT_MARKERS))
GUARD_CASES = (*GUARD_CASES, "projectile-multihit-guard")
MULTI_HIT_WINDOW = 24
DEFAULT_TICKS = 75
CASE_TICKS = {}


def multi_hit_controller(case):
    spec = MULTI_HIT_CASES[case]
    return f"""
[State 200, multi-hit shot]
type = Projectile
trigger1 = Time = 0
projid = 280
projanim = 280
projhitanim = 281
projremanim = 281
projremove = {spec.get("remove", 1)}
projremovetime = {spec.get("lifetime", -1)}
offset = 41,0
velocity = 2,0
remvelocity = 1,0
projhits = {spec["hits"]}
projmisstime = {spec["misstime"]}
attr = S,SP
damage = 10,2
guardflag = M
pausetime = {spec["pausetime"]}
guard.pausetime = {spec["guard"]}
ground.velocity = 0,0
guard.velocity = 0
ground.hittime = 40
guard.hittime = 40
sparkno = -1
guard.sparkno = -1
palfx.time = 2
palfx.add = {','.join(map(str, ADD))}
palfx.mul = {','.join(map(str, MUL))}
"""


def origin_controllers(side):
    # Move the player twice in one controller pass. Shots should keep the axes
    # seen at their own launch, despite the player returning to the same spot.
    shift = -12 if side == 1 else 12
    specs = (
        [("p1", -28, -100), ("p2", 44, -100), ("left", 24, -170), ("right", -24, -170)]
        if side == 1 else
        [("p1", -28, -45), ("p2", 44, -45), ("front", -58, -110), ("back", 58, -110)]
    )
    reset = f"\n[State 200, restore axis]\ntype = PosAdd\ntrigger1 = Time = 0\nx = {-shift}\n"
    source = f"\n[State 200, move axis]\ntype = PosAdd\ntrigger1 = Time = 0\nx = {shift}\n"
    for index, (postype, x, y) in enumerate(specs, start=(side - 1) * 4):
        if index % 4 == 1:
            source += reset
        source += f"""\n[State 200, origin {postype}]
type = Projectile
trigger1 = Time = 0
postype = {postype}
offset = {x},{y}
projanim = {250 + index}
projremovetime = 4
projedgebound = 120
"""
    return source


def same_action_controllers(side):
    specs = ([(270, -72, 3, -1, 4), (271, -8, 2, -2, 0), (274, -44, 2, -1, 2), (275, 40, -1, 2, 3)]
             if side == 1 else [(272, -8, 2, -1, 3), (273, -76, 2, -1, 0)])
    return "".join(f"""
[State 200, reuse action {anim}]
type = Projectile
trigger1 = Time = 0
projanim = {anim}
projremanim = {anim}
projid = {anim}
projremovetime = {life}
offset = {offset},0
velocity = {flight},0
remvelocity = {removal},0
""" for anim, offset, flight, removal, life in specs)


def timed_controllers(side):
    # Independent horizontal launch lanes. P2 faces left, so both authored
    # acceleration and removal velocity are measured with mirrored coordinates.
    specs = ([(-68, 3, 0, 4, 260, 261, 1), (60, -4, 0, 0, 264, 265, -3)] if side == 1 else
             [(-50, 2, 1, 3, 262, 263, -2), (62, 3, 0, 4, 266, -1, 2)])
    return "".join(f"""
[State 200, timed shot {anim}]
type = Projectile
trigger1 = Time = 0
projid = {anim}
attr = S,SP
damage = 10,0
projanim = {anim}
projremanim = {end}
offset = {offset},0
velocity = {velocity},0
accel = {accel},0
remvelocity = {remvelocity},0
projremovetime = {lifetime}
""" for offset, velocity, accel, lifetime, anim, end, remvelocity in specs)


def lifecycle_controllers(side):
    if side == 1:
        specs = [
            (210, "-72,0", "projremovetime = 4\nprojremanim = 211\nremvelocity = 3,0"),
            (220, "64,0", "projhitanim = 221\nremvelocity = 2,0\ndamage = 10,0"),
            (230, "32,-95", "projremanim = 211\nprojcancelanim = 231\nremvelocity = -2,0"),
        ]
    else:
        specs = [(240, "32,-95", "projremanim = 241\nremvelocity = -2,0")]
    return "".join(
        f"""\n[State 200, projectile {animation}]
type = Projectile
trigger1 = Time = 0
postype = p1
offset = {offset}
projid = {animation}
projanim = {animation}
attr = S,SP
pausetime = 0,0
ground.velocity = 0,0
sparkno = -1
{parameters}
"""
        for animation, offset, parameters in specs
    )


def lifecycle_air(held_clash):
    actions = []
    for index, (action, y) in enumerate([(210, -75), (211, -75), (220, -75), (221, -75),
                                        (230, -35), (231, -35), (240, 20), (241, 20)]):
        boxes = {
            220: "Clsn1Default: 1\nClsn1[0] = -8,-48,8,0\n",
            230: "Clsn2Default: 1\nClsn2[0] = -8,-12,8,0\n",
            240: "Clsn2Default: 1\nClsn2[0] = -8,-12,8,0\n",
        }.get(action, "")
        duration = -1 if action % 10 == 0 else 3
        if held_clash and action == 231:
            duration = -1
        element = f"0,{index + 4},0,{y},{duration}\n"
        if held_clash and action == 241:
            element += f"0,{index + 4},0,{y},-1\n"
        actions.append(f"\n[Begin Action {action}]\n{boxes}{element}")
    return "".join(actions)


def write_sff(path, colors):
    # Independently authored 32×48 rectangles, with palette index 0 transparent.
    header = bytearray(512)
    header[:12] = b"ElecbyteSpr\0"
    header[13] = header[15] = 1
    struct.pack_into("<IIII", header, 16, 1, len(colors), len(header), 32)
    data = bytearray(header)
    for number, color in enumerate(colors):
        pcx = bytearray(128)
        pcx[:4] = bytes([10, 5, 1, 8])
        struct.pack_into("<HHHH", pcx, 4, 0, 0, 31, 47)
        pcx[65] = 1
        struct.pack_into("<H", pcx, 66, 32)
        pcx.extend(bytes([0xE0, 1]) * 48)
        pcx.extend(bytes([12, 0, 0, 0, *color]) + bytes(762))
        next_offset = len(data) + 32 + len(pcx) if number + 1 < len(colors) else 0
        data.extend(struct.pack("<IIhhHHHB13x", next_offset, len(pcx), 16, 48, 0, number, 0, 0))
        data.extend(pcx)
    path.write_bytes(data)


def prepare(game, case):
    cfg = game / "data/mugen.cfg"
    config = cfg.read_text(encoding="latin-1")
    for key, value in {"GameWidth": 640, "GameHeight": 480, "Sound": 0, "Debug": 1}.items():
        config = re.sub(rf"^{key}\s*=.*$", f"{key} = {value}", config, flags=re.M)
    cfg.write_text(config, encoding="latin-1")

    constants = (game / "chars/kfm/kfm.cns").read_bytes()
    lifecycle = case in LIFECYCLE_CASES
    pause = case in CONTACT_CASES
    origin = case in ORIGIN_CASES
    timed = case in (TIMED_CASE, HELD_END_CASE)
    paired_controllers = {
        SAME_ACTION_CASE: same_action_controllers,
        TIMED_CASE: timed_controllers,
        HELD_END_CASE: timed_controllers,
        **dict.fromkeys(LIFECYCLE_CASES, lifecycle_controllers),
        **dict.fromkeys(ORIGIN_CASES, origin_controllers),
    }.get(case)
    defense = "Clsn2Default: 1\nClsn2[0] = -12,-48,12,0\n"
    for side, colors in enumerate((ATTACKER, DEFENDER), start=1):
        name = f"ktpal{side}"
        fighter = game / "chars" / name
        fighter.mkdir(exist_ok=True)
        (fighter / "base.cns").write_bytes(constants)
        sprites = [*colors, READY]
        if case in CASE_MARKERS:
            sprites.extend(CASE_MARKERS[case].values())
        write_sff(fighter / "probe.sff", sprites)
        (fighter / f"{name}.def").write_text(f"""[Info]
name = "Palette Probe {side}"
mugenversion = 1.1
localcoord = 320,240
[Files]
cmd = probe.cmd
cns = base.cns
st = probe.st
stcommon = common1.cns
sprite = probe.sff
anim = probe.air
""")
        commands = {"holdback": "/B", "holdfwd": "/F", "holdup": "/U",
                    "holddown": "/D", "recovery": "x+y"}
        command_text = "\n".join(
            f'[Command]\nname = "{name}"\ncommand = {command}\ntime = 1\n'
            for name, command in commands.items()
        )
        command_text += "\n[Statedef -1]\n[State -1, hold]\ntype = Null\ntrigger1 = 1\n"
        (fighter / "probe.cmd").write_text(command_text)
        states = "".join(
            f"\n[Statedef {state}]\ntype = S\nmovetype = {move}\nphysics = N\nanim = {anim}\nctrl = {ctrl}\nvelset = 0,0\n"
            f"[State {state}, hold]\ntype = Null\ntrigger1 = 1\n"
            + ("[State 0, arm]\ntype = ChangeState\ntrigger1 = RoundState = 2\nvalue = 190\n"
               if (side == 1 or paired_controllers is not None) and state == 0 else "")
            for state, move, anim, ctrl in [(0, "I", 0, 1), (20, "I", 0, 1), (150, "H", 150, 0), (5000, "H", 5000, 0)]
        )
        contact = "HitDef\ntrigger1 = Time = 0\nattr = S,NA"
        if case.endswith("projectile"):
            offset, velocity = (24, 7) if case == "moving-projectile" else (64, 0)
            contact = f"""Projectile
trigger1 = Time = 0
postype = p1
offset = {offset},0
velocity = {velocity},0
projanim = 201
projremovetime = 60
attr = S,SP"""
        attack_state = """
[Statedef 190]
type = S
movetype = I
physics = N
anim = 190
ctrl = 0
[State 190, attack]
type = ChangeState
trigger1 = Time = 48
value = 200

[Statedef 200]
type = S
movetype = A
physics = N
anim = 200
ctrl = 0
velset = 0,0
"""
        controller = f"""
[State 200, contact]
type = {contact}
damage = 10,2
guardflag = M
pausetime = 8,8
guard.pausetime = 8,8
ground.velocity = 0,0
guard.velocity = 0
sparkno = -1
guard.sparkno = -1
palfx.time = 4
palfx.add = {','.join(map(str, ADD))}
palfx.mul = {','.join(map(str, MUL))}
"""
        if pause:
            hit_action = 220 if case in REUSED_CONTACT_TIMES else 221
            controller = f"""
[State 200, moving shot]
type = Projectile
trigger1 = Time = 0
projid = 220
projanim = 220
projhitanim = {hit_action}
offset = 12,0
velocity = 5,0
remvelocity = 2,0
attr = S,SP
damage = 10,2
guardflag = M
pausetime = 4,8
guard.pausetime = 7,10
ground.velocity = 0,0
guard.velocity = 0
sparkno = -1
guard.sparkno = -1
"""
        if case in MULTI_HIT_CASES:
            controller = multi_hit_controller(case)
        if paired_controllers is not None:
            controller = paired_controllers(side)
            if side == 2:
                attack_state = attack_state.replace("anim = 190", "anim = 0").replace("anim = 200", "anim = 0")
        (fighter / "probe.st").write_text(states + attack_state + controller, encoding="latin-1", newline="\r\n")
        idle_actions = "".join(
            f"[Begin Action {action}]\n{defense}0,{sprite},0,0,-1\n\n"
            for action, sprite in [(0, 0), (20, 0), (120, 0), (130, 0), (140, 0), (150, 2), (190, 3), (5000, 1)]
        )
        actions = idle_actions + f"""[Begin Action 200]
{defense}0,1,0,0,4
Clsn1: 1
Clsn1[0] = 0,-48,95,0
0,2,0,0,1
0,1,0,0,40

[Begin Action 201]
Clsn1Default: 1
Clsn1[0] = -8,-48,8,0
0,1,0,-75,-1
"""
        if pause:
            first, second = REUSED_CONTACT_TIMES.get(case, (2, -1))
            actions += f"""
[Begin Action 220]
Clsn1Default: 1
Clsn1[0] = -8,-48,8,0
0,4,0,-75,{first}
0,5,0,-75,{second}

[Begin Action 221]
"""
            for index, duration in enumerate(HELD_CONTACT_TIMES.get(case, [1, 2])):
                actions += f"0,{6 + index},0,-75,{duration}\n"
        if case == SAME_ACTION_CASE:
            for anim, first in ((270, 4), (271, 7)):
                actions += f"\n[Begin Action {anim}]\n0,{first},0,-82,2\nLoopStart\n0,{first+1},0,-82,2\n0,{first+2},0,-82,2\n"
            actions += "\n[Begin Action 272]\n0,10,0,-82,-1\n\n[Begin Action 273]\n0,11,0,-82,-1\n"
            actions += "\n[Begin Action 274]\n0,12,0,-137,4\n0,13,0,-137,-1\n"
            actions += "\n[Begin Action 275]\n0,14,0,-137,1\n0,15,0,-137,-1\n"
        if timed:
            for i in range(len(TIMED_MARKERS)):
                duration = 3 if i % 2 else -1
                if case == HELD_END_CASE and i == 1:
                    duration = -1
                # The zero-lifetime shot spawns inside P2's hurtbox.
                attack = "Clsn1Default: 1\nClsn1[0] = -8,-48,8,0\n" if i == 4 else ""
                actions += f"\n[Begin Action {260 + i}]\n{attack}0,{4 + i},0,-82,{duration}\n"
                if case == HELD_END_CASE and i in (3, 5):
                    held_sprite = 11 if i == 3 else 12
                    actions += f"0,{held_sprite},0,-82,-1\n"
        if lifecycle:
            actions += lifecycle_air(case == HELD_CLASH)
        if case in MULTI_HIT_CASES:
            flight = ("0,4,0,-75,2\n0,5,0,-75,2\n0,6,0,-75,-1\n"
                      if MULTI_HIT_CASES[case].get("animated") else "0,4,0,-75,-1\n")
            actions += ("\n[Begin Action 280]\nClsn1Default: 1\nClsn1[0] = -8,-48,8,0\n"
                        + flight + "\n[Begin Action 281]\n0,7,0,-75,1\n0,8,0,-75,2\n")
        if origin:
            actions += "".join(f"\n[Begin Action {250 + index}]\n0,{4 + index},0,0,-1\n"
                               for index in range(len(ORIGIN_MARKERS)))
        (fighter / "probe.air").write_text(actions)

    stage = (game / "stages/stage0.def").read_text(encoding="latin-1")
    center = 80 if case == "projectile-origin-shifted" else 0
    for key, value in {"startx": center, "p1startx": center - 32, "p2startx": center + 32}.items():
        stage = re.sub(rf"^{key}\s*=.*$", f"{key} = {value}", stage, flags=re.M | re.I)
    (game / "stages/ktpal.def").write_text(stage, encoding="latin-1")


def xdotool(*args):
    return subprocess.check_output(["xdotool", *args], text=True, stderr=subprocess.DEVNULL).strip()


def sample(window, markers=None, track_fighters=False):
    geometry = dict(line.split("=", 1) for line in xdotool("getwindowgeometry", "--shell", window).splitlines())
    x, y, width, height = (int(geometry[key]) for key in ("X", "Y", "WIDTH", "HEIGHT"))
    screen = ImageGrab.grab(xdisplay=os.environ["DISPLAY"]).convert("RGB")
    colors = []
    y1, y2 = y + height * 64 // 100, y + height * 74 // 100
    if track_fighters:
        # Offset stages need not keep the player axes at 40% and 60% of the window.
        band = screen.crop((x, y1, x + width, y2))
        counts = Counter(band.getdata())
        for choices in ([*ATTACKER, READY], DEFENDER):
            best = max(choices, key=counts.__getitem__)
            colors.append(best if counts[best] >= 100 else None)
    else:
        for center in (x + width * 4 // 10, x + width * 6 // 10):
            pixels = screen.crop((center - 10, y1, center + 10, y2)).tobytes()
            colors.append(Counter(zip(pixels[0::3], pixels[1::3], pixels[2::3])).most_common(1)[0][0])
    positions = {}
    if markers:
        names = {color: name for name, color in markers.items()}
        if track_fighters and colors[0] is not None:
            names[colors[0]] = "attacker-axis"
        bounds = {}
        pixels = screen.crop((x, y, x + width, y + height)).getdata()
        for index, pixel in enumerate(pixels):
            name = names.get(pixel)
            if name is not None:
                column = index % width
                left, right = bounds.get(name, (column, column))
                bounds[name] = min(left, column), max(right, column)
        positions = {name: (left + right + 1 - width) * 160 / width
                     for name, (left, right) in sorted(bounds.items())}
        if track_fighters:
            for name, expected in SCREEN_OFFSETS.items():
                if name in positions and abs(positions[name] - expected) > 0.5:
                    raise RuntimeError(f"Native {name} is not centered at screen offset {expected}: {positions}")
            # P1 remains 32 units left of the fixture midpoint. Its sprite
            # gives a reference axis even if MUGEN re-centers the camera.
            attacker = positions.pop("attacker-axis", None)
            if attacker is not None:
                positions = {name: value - attacker - 32 for name, value in positions.items()}
    return colors, positions


def capture(game, guard, log_path, markers=None, track_fighters=False, ticks=DEFAULT_TICKS):
    with log_path.open("wb") as log:
        process = subprocess.Popen([os.getenv("WINE", "wine"), "./mugen.exe", "ktpal1",
                                    "ktpal2", "-s", "ktpal"], cwd=game,
                                   stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 50
            last = None
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    window = xdotool("search", "--onlyvisible", "--name", "M.U.G.E.N").splitlines()[0]
                    last, _ = sample(window, track_fighters=track_fighters)
                    if last == [READY, DEFENDER[0]]:
                        break
                except (IndexError, subprocess.CalledProcessError):
                    pass
                time.sleep(0.2)
            else:
                raise RuntimeError(f"MUGEN did not render both probe fighters. Last sample: {last}")
            xdotool("windowfocus", window)
            if guard:
                xdotool("keydown", "d")
            xdotool("key", "Pause")
            frames = []
            step_sleep = float(os.getenv("MUGEN_STEP_SLEEP", "0.045"))
            try:
                for tick in range(ticks):
                    xdotool("key", "Scroll_Lock")
                    time.sleep(step_sleep)
                    (left, right), positions = sample(window, markers, track_fighters)
                    frame = {"tick": tick, "attackerRgb": left, "defenderRgb": right}
                    if markers:
                        frame["projectiles"] = positions
                    frames.append(frame)
            finally:
                if guard:
                    xdotool("keyup", "d")
            if not any(frame["attackerRgb"] == ATTACKER[2] for frame in frames):
                raise RuntimeError(f"MUGEN did not render the attack frame. Samples: {frames}")
            return frames
        except Exception:
            for path in (log_path, game / "mugen.log"):
                if path.is_file():
                    print(path.read_text(encoding="latin-1", errors="replace")[-12000:], flush=True)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def impact_index(case, frames):
    if case.endswith("projectile"):
        return next(i for i, frame in enumerate(frames) if frame["defenderRgb"] != DEFENDER[0])
    return next(i for i, frame in enumerate(frames) if frame["attackerRgb"] == ATTACKER[2])


def contact_window(case, frames):
    impact = impact_index(case, frames)
    return [[frame["tick"] - impact, list(frame["attackerRgb"]), list(frame["defenderRgb"])]
            for frame in frames[impact - 1:impact + 14]]


def projectile_window(frames, ticks):
    launch = next(i for i, frame in enumerate(frames) if frame["attackerRgb"] == ATTACKER[1])
    if launch == 0 or launch + ticks > len(frames):
        raise RuntimeError("Incomplete projectile trace around the first windup frame")
    return frames[launch - 1:launch + ticks]


def multi_hit_trace(frames):
    window = projectile_window(frames, MULTI_HIT_WINDOW)
    return {"frames": [frame["projectiles"] for frame in window],
            "defender": [list(frame["defenderRgb"]) for frame in window]}


ALL_CASES = ("hit", "guard", "projectile", "moving-projectile", "projectile-lifecycle", *ORIGIN_CASES, *CONTACT_CASES,
             TIMED_CASE, SAME_ACTION_CASE, HELD_END_CASE, HELD_CLASH, *MULTI_HIT_CASES)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="Original MUGEN 1.1b1 ZIP")
    parser.add_argument("--expected", type=Path, help="Check the contact window against a recorded trace")
    parser.add_argument("--wasm", type=Path, help="Verify the same fixtures with the compiled Kotlin/Wasm module")
    parser.add_argument("--only", help="Comma-separated probe cases; prints their raw traces (local iteration)")
    args = parser.parse_args()
    if args.wasm and not args.expected:
        parser.error("--wasm requires --expected")
    cases = ALL_CASES
    if args.only:
        cases = tuple(args.only.split(","))
        unknown = set(cases) - set(ALL_CASES)
        if unknown or "guard" in cases:
            parser.error(f"Unknown or dependent probe cases: {sorted(unknown) or ['guard']}")
    with args.archive.open("rb") as archive:
        if hashlib.file_digest(archive, "sha256").hexdigest() != ARCHIVE_SHA:
            parser.error("The archive does not match the original MUGEN 1.1b1 checksum")
    with TemporaryDirectory(prefix="kenjatime-mugen11-", ignore_cleanup_errors=True) as directory:
        root = Path(directory)
        os.environ["WINEPREFIX"] = str(root / "wine")
        with zipfile.ZipFile(args.archive) as archive:
            archive.extractall(root)
        game = root / "mugen-1.1b1"
        expected = json.loads(args.expected.read_text()) if args.expected else {}
        traces = {}
        try:
            for case in cases:
                if case != "guard":
                    prepare(game, case)
                traces[case] = capture(game, case in GUARD_CASES, root / f"{case}.log", markers=CASE_MARKERS.get(case),
                                       track_fighters=case in ORIGIN_CASES, ticks=CASE_TICKS.get(case, DEFAULT_TICKS))
                if args.wasm and case not in REUSED_CONTACT_TIMES:
                    verifier = Path(__file__).with_name("verify-mugen11-palette.mjs")
                    subprocess.run(["node", "--experimental-wasm-modules", str(verifier), str(game),
                                    str(args.wasm), case, str(args.expected)], check=True, stdout=sys.stderr)
        finally:
            subprocess.run(["wineserver", "-k"], check=False, timeout=10)
        multi_hit = {case: multi_hit_trace(traces.pop(case)) for case in MULTI_HIT_CASES if case in traces}
        for case, trace in multi_hit.items():
            print(f"Native {case}: " + json.dumps(trace), file=sys.stderr, flush=True)
            if args.expected and expected["projectileMultiHit"][case] != trace:
                raise RuntimeError(f"Native {case} differs from the saved trace: {trace}")
        if args.only:
            print(json.dumps({"referenceSha256": ARCHIVE_SHA, "projectileMultiHit": multi_hit, "traces": traces}, indent=2))
            return
        lifecycle = [frame["projectiles"] for frame in projectile_window(traces.pop("projectile-lifecycle"), 12)]
        timed_window = projectile_window(traces.pop(TIMED_CASE), 10)
        if any(frame["defenderRgb"] != DEFENDER[0] for frame in timed_window):
            raise RuntimeError(f"Native zero-lifetime projectile changed the defender pose: {timed_window}")
        timed = [frame["projectiles"] for frame in timed_window]
        print("Native timed motion: " + json.dumps(timed), file=sys.stderr, flush=True)
        reused = [frame["projectiles"] for frame in projectile_window(traces.pop(SAME_ACTION_CASE), 16)]
        print("Native reused action: " + json.dumps(reused), file=sys.stderr, flush=True)
        held_window = projectile_window(traces.pop(HELD_END_CASE), 16)
        if any(frame["defenderRgb"] != DEFENDER[0] for frame in held_window):
            raise RuntimeError(f"Native held removal changed the defender pose: {held_window}")
        held = [frame["projectiles"] for frame in held_window]
        print("Native held removal: " + json.dumps(held), file=sys.stderr, flush=True)
        origins = {}
        for case in ORIGIN_CASES:
            origins[case] = [frame["projectiles"] for frame in projectile_window(traces.pop(case), 6)]
        clash = [frame["projectiles"] for frame in projectile_window(traces.pop(HELD_CLASH), 12)]
        print("Native held clash: " + json.dumps(clash), file=sys.stderr, flush=True)
        pauses = {}
        for case in CONTACT_CASES:
            reaction = DEFENDER[2] if case in GUARD_CASES else DEFENDER[1]
            window = projectile_window(traces.pop(case), 24)
            reaction_index = next((i for i, frame in enumerate(window) if frame["defenderRgb"] == reaction), None)
            if reaction_index is None:
                raise RuntimeError(f"Missing native {case} reaction: {window}")
            pauses[case] = {"reactionTick": reaction_index - 1, "frames": [frame["projectiles"] for frame in window]}
            print(f"Native {case}: " + json.dumps(pauses[case]), file=sys.stderr, flush=True)
        windows = {case: contact_window(case, frames) for case, frames in traces.items()}
        timing = {
            case: impact_index(case, frames) - next(
                i for i, frame in enumerate(frames) if frame["attackerRgb"] == ATTACKER[1]
            )
            for case, frames in traces.items() if case.endswith("projectile")
        }
        if args.expected:
            for case, window in windows.items():
                if expected["probes"][case] != window:
                    raise RuntimeError(f"Native {case} colors differ from the saved trace: {window}")
            if expected["launchToContactTicks"] != timing:
                raise RuntimeError(f"Native launch to contact timing differs from the saved trace: {timing}")
            if expected["projectileLifecycle"] != lifecycle:
                raise RuntimeError(f"Native projectile removal frames differ from the saved trace: {lifecycle}")
            if expected["projectileHeldRemoval"] != held:
                raise RuntimeError(f"Native held projectile removal differs from the saved trace: {held}")
            if expected["projectileSameAction"] != reused:
                raise RuntimeError(f"Native reused projectile action differs from the saved trace: {reused}")
            if expected["projectileTimedMotion"] != timed:
                raise RuntimeError(f"Native timed projectile motion differs from the saved trace: {timed}")
            if expected["projectileHeldClash"] != clash:
                raise RuntimeError(f"Native held clash differs from the saved trace: {clash}")
            if any(pauses[k] != v for k, v in expected["projectilePauses"].items()):
                raise RuntimeError(f"Native projectile contact pause frames differ from the saved trace: {pauses}")
            if expected["projectileOrigins"] != origins:
                raise RuntimeError(f"Native projectile origins differ from the saved trace: {origins}")
        print("Native launch to contact ticks: " + json.dumps(timing), file=sys.stderr)
        print("Native contact windows: " + json.dumps(windows), file=sys.stderr)
        print("Native projectile lifecycle: " + json.dumps(lifecycle), file=sys.stderr)
        print("Native projectile origins: " + json.dumps(origins), file=sys.stderr)
        print(json.dumps({"referenceSha256": ARCHIVE_SHA, "duration": 4, "hitPause": 8,
                          "add": ADD, "mul": MUL, "traces": traces, "projectileLifecycle": lifecycle,
                          "projectileOrigins": origins, "projectilePauses": pauses, "projectileTimedMotion": timed, "projectileSameAction": reused,
                          "projectileHeldRemoval": held, "projectileHeldClash": clash, "projectileMultiHit": multi_hit}, indent=2))


if __name__ == "__main__":
    main()
