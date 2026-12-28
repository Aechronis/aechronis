"""Writes items/bandage.json: the first-person hand motion while a bandage is applied.

The use animation is BLOCK, which holds the item still. The motion comes from item model transformations picked by use
time: the bandage eases in from the hand, then circles as if wound around the forearm. Tune the constants, then run:

    python tools/bandage_motion.py   (needs numpy)
"""

import json
from pathlib import Path

import numpy as np

EASE_TICKS = 8
WRAP_TICKS = 28  # One turn. Must divide the use time, or the loop jumps when it starts.
USE_TICKS = 140
CENTER = np.array([0.30, -0.30, -0.72])  # View space, in blocks: right, up, towards the player.
RADIUS = np.array([0.07, 0.03, 0.06])
YAW, YAW_SWAY = -40, 14
ROLL, ROLL_SWAY = 12, 8
SCALE = 0.55

ITEM = Path(__file__).parent.parent / "resource-pack/assets/aechronis/items/bandage.json"
MODEL = {"type": "minecraft:model", "model": "aechronis:item/bandage"}


def move(x, y, z):
    matrix = np.eye(4)
    matrix[:3, 3] = x, y, z
    return matrix


def turn(axis, degrees):
    a, b = [(1, 2), (2, 0), (0, 1)]["xyz".index(axis)]
    matrix = np.eye(4)
    matrix[a, a] = matrix[b, b] = np.cos(np.radians(degrees))
    matrix[b, a] = np.sin(np.radians(degrees))
    matrix[a, b] = -matrix[b, a]
    return matrix


def pose(position, yaw, roll, scale):
    return move(*position) @ turn("y", yaw) @ turn("z", roll) @ np.diag([scale, scale, scale, 1]) @ move(-0.5, -0.5, -0.5)


# From the client: where a held item sits, item/generated's first-person display, and the BLOCK pose.
HAND = np.array([0.56, -0.52, -0.72])
HELD = (HAND + np.array([1.13, 3.2, 1.13]) / 16, -90, 25, 0.68)
BLOCK = move(-0.14142136, 0.08, 0.14142136) @ turn("x", -102.25) @ turn("y", 13.365) @ turn("z", 78.05)
BLOCKING = move(*HAND) @ BLOCK @ move(*-HAND) @ pose(*HELD)


def wrapping(tick):
    angle = 2 * np.pi * tick / WRAP_TICKS
    circle = np.array([np.cos(angle), np.sin(angle), np.sin(angle)])
    return CENTER + RADIUS * circle, YAW + YAW_SWAY * np.cos(angle), ROLL + ROLL_SWAY * np.sin(angle), SCALE


def view(tick):
    ease = min(tick / EASE_TICKS, 1)
    ease = ease * ease * (3 - 2 * ease)
    return pose(*(held + (wrap - held) * ease for held, wrap in zip(HELD, wrapping(tick))))


def frame(tick, mirrored):
    local = np.linalg.inv(BLOCKING) @ view(tick)
    if mirrored:
        flip = move(1, 0, 0) @ np.diag([-1, 1, 1, 1])
        local = flip @ local @ flip
    return MODEL | {"transformation": [round(float(value), 4) + 0.0 for value in local.flatten()]}


def dispatch(name, frames, fallback, **options):
    entries = [{"threshold": threshold, "model": model} for threshold, model in frames]
    return {"type": "minecraft:range_dispatch", "property": name, **options, "fallback": fallback, "entries": entries}


def motion(mirrored):
    # use_cycle counts down with the remaining use time.
    turns = [(left, frame(EASE_TICKS + (-left - EASE_TICKS) % WRAP_TICKS, mirrored)) for left in range(WRAP_TICKS)]
    loop = dispatch("minecraft:use_cycle", turns[1:], turns[0][1], period=WRAP_TICKS)
    ease = [(tick, frame(tick, mirrored)) for tick in range(1, EASE_TICKS)]
    return dispatch("minecraft:use_duration", [*ease, (EASE_TICKS, loop)], frame(0, mirrored))


def check():
    assert USE_TICKS % WRAP_TICKS == 0
    assert np.allclose(view(0), pose(*HELD)), "starts where the hand holds it"
    assert np.allclose(view(EASE_TICKS), view(EASE_TICKS + WRAP_TICKS)), "loop closes"
    centers = np.array([(view(tick) @ [0.5, 0.5, 0.5, 1])[:3] for tick in range(USE_TICKS)])
    steps = np.linalg.norm(np.diff(centers, axis=0), axis=1)
    assert steps.max() < 0.08, f"moves in small steps, not {steps.max():.3f}"
    print(f"largest step: ease {steps[:EASE_TICKS].max():.3f}, loop {steps[EASE_TICKS:].max():.3f} blocks")


if __name__ == "__main__":
    check()
    hands = [{"when": f"firstperson_{hand}hand", "model": motion(hand == "left")} for hand in ("right", "left")]
    using = {"type": "minecraft:select", "property": "minecraft:display_context", "cases": hands, "fallback": MODEL}
    item = {"type": "minecraft:condition", "property": "minecraft:using_item", "on_true": using, "on_false": MODEL}
    ITEM.write_text(json.dumps({"model": item}, separators=(",", ":")), newline="\n")
