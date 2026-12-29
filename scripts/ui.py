#!/usr/bin/env python3
"""Waits for and taps screen elements through uiautomator, so scripts can drive a release build.

ui.py wait|tap PATTERN [SECONDS]   PATTERN is a case-insensitive regex for a whole text or description.
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def shell(*args):
    return subprocess.run(["adb", "shell", *args], capture_output=True, text=True, timeout=120).stdout


def nodes():
    try:
        shell("rm", "-f", "/sdcard/ui.xml")
        shell("uiautomator", "dump", "/sdcard/ui.xml")
        return list(ET.fromstring(shell("cat", "/sdcard/ui.xml")).iter("node"))
    except (ET.ParseError, subprocess.TimeoutExpired):
        # A dump can fail or hang while the screen is still changing; the caller retries.
        return []


def main(command, pattern, seconds=60):
    wanted = re.compile(pattern, re.IGNORECASE | re.DOTALL)
    end = time.time() + float(seconds)
    scrolls = 0
    while True:
        seen = nodes()
        for node in seen:
            if any(wanted.fullmatch(node.get(key) or "") for key in ("text", "content-desc")):
                if command == "tap":
                    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
                    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                    time.sleep(2)
                return
        if time.time() > end:
            texts = [node.get("text") for node in seen if node.get("text")]
            sys.exit(f"UI never showed {pattern!r}. On screen: {texts} {shell('uiautomator', 'dump', '/sdcard/ui.xml')}")
        if command == "tap" and scrolls < 6:
            # The element may be below the fold.
            scrolls += 1
            width, height = map(int, re.findall(r"\d+", shell("wm", "size"))[-2:])
            shell("input", "swipe", str(width // 2), str(height * 2 // 3), str(width // 2), str(height // 3), "400")
        time.sleep(2)


main(*sys.argv[1:])
