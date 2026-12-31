#!/usr/bin/env python3
"""Drives a release build through uiautomator. Patterns are case-insensitive regexes that must match
a node's whole text or description.

ui.py wait PATTERN [SECONDS]             until a node matches
ui.py gone PATTERN [SECONDS]             until the screen can be read and no node matches
ui.py tap PATTERN [SECONDS]              wait, scrolling if needed, then tap it
ui.py form VALUE SUBMIT LABEL COUNT      type VALUE into COUNT fields starting at LABEL, then tap SUBMIT
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

last_error = ""


def shell(*args):
    global last_error
    try:
        result = subprocess.run(["adb", "shell", *args], capture_output=True, text=True, timeout=120)
    except subprocess.TimeoutExpired:
        last_error = f"timed out: {args}"
        return ""
    last_error = result.stderr.strip() or last_error
    return result.stdout


def nodes():
    shell("rm", "-f", "/sdcard/ui.xml")
    shell("uiautomator", "dump", "/sdcard/ui.xml")
    try:
        return list(ET.fromstring(shell("cat", "/sdcard/ui.xml")).iter("node"))
    except ET.ParseError:
        return []


def find(seen, pattern):
    wanted = re.compile(pattern, re.IGNORECASE | re.DOTALL)
    for node in seen:
        if any(wanted.fullmatch(node.get(key) or "") for key in ("text", "content-desc")):
            return node
    return None


def press(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(2)


def await_screen(done, description, seconds, scroll=False):
    end = time.time() + seconds
    scrolls = 0
    while True:
        seen = nodes()
        result = done(seen) if seen else None
        if result is not None:
            return result
        if time.time() > end:
            texts = [node.get("text") for node in seen if node.get("text")]
            sys.exit(f"UI never {description}. On screen: {texts}. Last error: {last_error}")
        if scroll and seen and scrolls < 6:
            # The element may be below the fold.
            scrolls += 1
            width, height = map(int, re.findall(r"\d+", shell("wm", "size"))[-2:])
            shell("input", "swipe", str(width // 2), str(height * 2 // 3), str(width // 2), str(height // 3), "400")
        time.sleep(2)


def main(command, *args):
    if command == "form":
        value, submit, label, count = args
        press(await_screen(lambda seen: find(seen, label), f"showed {label!r}", 60))
        for _ in range(int(count)):
            shell("input", "text", value)
            # Tab reaches the next field, and after the last one a button, which ends the cursor blink.
            shell("input", "keyevent", "KEYCODE_TAB")
            time.sleep(1)
        # Located only now: a keyboard may have moved the dialog since it opened.
        press(await_screen(lambda seen: find(seen, submit), f"showed {submit!r}", 60))
        return
    pattern, seconds = args[0], float(args[1]) if len(args) > 1 else 60
    if command == "wait":
        await_screen(lambda seen: find(seen, pattern), f"showed {pattern!r}", seconds)
    elif command == "gone":
        await_screen(lambda seen: True if find(seen, pattern) is None else None, f"dropped {pattern!r}", seconds)
    elif command == "tap":
        press(await_screen(lambda seen: find(seen, pattern), f"showed {pattern!r}", seconds, scroll=True))
    else:
        sys.exit(f"unknown command {command}")


main(*sys.argv[1:])
