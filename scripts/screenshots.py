#!/usr/bin/env python3
"""Draws the README pictures: the app's screens with made-up movies, inside a plain phone frame.

Usage: scripts/screenshots.py --serial SERIAL
Needs Pillow and the normal debug build with its test APK installed, as scripts/check.sh leaves them.
"""
import argparse
import io
import pathlib
import subprocess

from PIL import Image, ImageChops, ImageDraw

APP = "dev.cloudtv.bridge"
OUT = pathlib.Path(__file__).resolve().parent.parent / "docs" / "images"
WIDTH = 540      # of the screen in the finished picture
BEZEL = 14
SMOOTH = 4       # shapes are drawn this much larger and then reduced


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], check=True, capture_output=True).stdout


def rounded(size, box, radius):
    """A mask with smooth edges."""
    mask = Image.new("L", (size[0] * SMOOTH, size[1] * SMOOTH))
    ImageDraw.Draw(mask).rounded_rectangle([v * SMOOTH for v in box], radius * SMOOTH, fill=255)
    return mask.resize(size, Image.LANCZOS)


def frame(shot, dark):
    shot = shot.convert("RGB")
    height = round(shot.height * WIDTH / shot.width)
    shot = shot.resize((WIDTH, height), Image.LANCZOS)
    size = (WIDTH + 2 * BEZEL + 8, height + 2 * BEZEL)
    left = 4
    body = (left, 0, left + WIDTH + 2 * BEZEL - 1, size[1] - 1)
    screen = (left + BEZEL, BEZEL, left + BEZEL + WIDTH - 1, BEZEL + height - 1)

    picture = Image.new("RGBA", size)
    def paint(mask, colour):
        picture.paste(Image.new("RGBA", size, colour), (0, 0), mask)

    for top, bottom in ((250, 340), (380, 450)):
        paint(rounded(size, (size[0] - 10, top, size[0] - 1, bottom), 3), "#6b767f" if dark else "#4a545c")
    paint(rounded(size, body, 58), "#6b767f" if dark else "#4a545c")
    paint(rounded(size, (body[0] + 3, body[1] + 3, body[2] - 3, body[3] - 3), 55), "#050607")
    layer = Image.new("RGBA", size)
    layer.paste(shot, screen[:2])
    picture.paste(layer, (0, 0), ImageChops.multiply(rounded(size, screen, 44), layer.getchannel("A")))

    middle = left + BEZEL + WIDTH // 2
    paint(rounded(size, (middle - 10, BEZEL + 13, middle + 10, BEZEL + 33), 10), "#0b0d0f")
    paint(rounded(size, (middle - 74, screen[3] - 14, middle + 74, screen[3] - 10), 2), "#e9edef" if dark else "#14191d")
    return picture


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    serial = parser.parse_args().serial
    result = adb(serial, "shell", "am", "instrument", "-w", "-e", "class", "dev.cloudtv.app.ReadmeScreenshots",
                 "-e", "screenshots", "1", f"{APP}.test/androidx.test.runner.AndroidJUnitRunner").decode()
    if "OK (1 test)" not in result:
        raise SystemExit(result)
    OUT.mkdir(parents=True, exist_ok=True)
    for name in adb(serial, "shell", "run-as", APP, "ls", "files/screenshots").decode().split():
        shot = Image.open(io.BytesIO(adb(serial, "exec-out", "run-as", APP, "cat", f"files/screenshots/{name}")))
        frame(shot, name.endswith("-dark.png")).save(OUT / name, optimize=True)
        print(name)
    adb(serial, "shell", "run-as", APP, "rm", "-r", "files/screenshots")


if __name__ == "__main__":
    main()
