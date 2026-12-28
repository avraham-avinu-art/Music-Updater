"""Clear only a known external Pixel Launcher ANR before starting emulator timing."""
import pathlib
import re
import subprocess
import sys
import time
from xml.etree import ElementTree as ET


def wait_target(tree):
    nodes = [node for node in tree.iter("node") if node.get("package") == "android"]
    if not any(node.get("resource-id") == "android:id/alertTitle"
               and node.get("text") == "Pixel Launcher isn't responding" for node in nodes):
        return None
    for node in nodes:
        if (node.get("resource-id") == "android:id/aerr_wait" and node.get("enabled") == "true"
                and node.get("clickable") == "true" and node.get("text") == "Wait"):
            match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if match:
                x, y, right, bottom = map(int, match.groups())
                if x < right and y < bottom:
                    return (x + right) // 2, (y + bottom) // 2
    return None


if __name__ == "__main__":
    name = pathlib.Path("online") / sys.argv[1]
    try:
        content = subprocess.check_output(["adb", "exec-out", "uiautomator", "dump", "/dev/tty"], timeout=15)
        xml = content.split(b"</hierarchy>", 1)[0] + b"</hierarchy>"
        target = wait_target(ET.fromstring(xml))
    except (subprocess.SubprocessError, ET.ParseError) as exc:
        print("Launcher preflight unavailable, retaining focus assertion", exc)
        target = None
    if target:
        name.with_suffix(".xml").write_bytes(xml)
        name.with_suffix(".png").write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"]))
        subprocess.run(["adb", "shell", "input", "tap", *map(str, target)], check=True)
        print("Selected Wait on the external Pixel Launcher dialog")
        time.sleep(1)
