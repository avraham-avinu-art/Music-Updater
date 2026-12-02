#!/usr/bin/env python3
"""Build the packaged WebView and Java text resources from values/strings.xml."""

import argparse
from html import escape
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET


MAIN = Path(__file__).resolve().parents[1]
KEY = r"[a-z][a-z0-9_]*"
HTML_TEXT = re.compile(r"\{\{text:(" + KEY + r")}}")
JS_TEXT = re.compile(r'\b(?:uiText|htmlText)\("(' + KEY + r')"')
ANDROID_ESCAPE = re.compile(r"\\(?:u[0-9a-fA-F]{4}|.)")


def android_string(value):
    # Quoted Android resources preserve whitespace, including spaces around fragments.
    if value.startswith('"') and value.endswith('"'):
        value = value[1:-1]
    else:
        value = " ".join(value.split())

    def unescape(match):
        code = match[0][1:]
        if len(code) == 5:
            return chr(int(code[1:], 16))
        return {"n": "\n", "t": "\t"}.get(code, code)

    return ANDROID_ESCAPE.sub(unescape, value)


def read_strings(path):
    strings = {}
    for item in ET.parse(path).getroot().findall("string"):
        name = item.get("name", "")
        if not re.fullmatch(KEY, name) or name in strings:
            raise ValueError(f"Invalid or repeated string resource: {name}")
        if len(item):
            raise ValueError(f"Use plain text in string resource: {name}")
        strings[name] = android_string(item.text or "")
    return strings


def write_web(strings, output):
    template = (MAIN / "text/index.html").read_text(encoding="utf-8")
    source = (MAIN / "assets/app.js").read_text(encoding="utf-8")
    names = dict.fromkeys(JS_TEXT.findall(source))
    web = {name: strings[name] for name in names}
    html = HTML_TEXT.sub(lambda match: escape(strings[match[1]], quote=True), template)
    if "{{text:" in html:
        raise ValueError("Malformed text reference in the HTML template")
    output.mkdir(parents=True, exist_ok=True)
    (output / "index.html").write_text(html, encoding="utf-8")
    (output / "texts.js").write_text(
        "window.appTexts = Object.freeze(" + json.dumps(web, ensure_ascii=True) + ");\n",
        encoding="utf-8",
    )


def generate_brand(web_output, res_output=None):
    # Keep the approved master files untouched; derive only the displayed spacing
    # and a full-bleed adaptive launcher layer.
    from PIL import Image
    original = Image.open(MAIN / "assets/brand-wordmark.webp").convert("RGB")
    width, height = original.size
    split, gap = 308, 18
    spaced = Image.new("RGB", (width + gap, height))
    spaced.paste(original.crop((0, 0, split, height)), (0, 0))
    spaced.paste(original.crop((split, 0, width, height)), (split + gap, 0))
    for y in range(height):
        a, b = original.getpixel((0, y)), original.getpixel((width - 1, y))
        for x in range(gap):
            spaced.putpixel((split+x,y), tuple(round(v+(w-v)*x/(gap-1)) for v,w in zip(a,b)))
    spaced.save(web_output / "brand-wordmark-spaced.webp", lossless=True)
    if res_output is None:
        return
    logo = Image.open(MAIN / "assets/brand-logo.png").convert("RGBA")
    w,h = logo.size
    opaque = Image.new("RGB",(w+96,h+96))
    # Android adaptive icons show the middle 2/3 of the foreground. Extend the
    # existing edge colors, instead of shrinking the artwork into a second mask.
    for y in range(opaque.height):
        for x in range(opaque.width):
            sx,sy = min(w-1,max(0,x-48)), min(h-1,max(0,y-48))
            r,g,b,a = logo.getpixel((sx,sy))
            if a < 255:
                px,py=float(sx),float(sy)
                while True:
                    edge=logo.getpixel((round(px),round(py)))
                    if edge[3]>=250 or (abs(px-(w-1)/2)<1 and abs(py-(h-1)/2)<1):
                        break
                    px += ((w-1)/2-px)*0.10
                    py += ((h-1)/2-py)*0.10
                r,g,b=tuple(round(v*a/255+q*(255-a)/255) for v,q in zip((r,g,b),edge[:3]))
            opaque.putpixel((x,y),(r,g,b))
    folder=res_output / "drawable-nodpi"
    folder.mkdir(parents=True,exist_ok=True)
    opaque.save(folder / "launcher_fullbleed.png")


def java_literal(value):
    # Keep Unicode characters literal. Java processes Unicode escapes before
    # tokenization, so a JSON-escaped line separator or a quote is not portable.
    return json.dumps(value, ensure_ascii=False)


def write_java(strings, output):
    package = output / "com/musicupdater/app"
    package.mkdir(parents=True, exist_ok=True)
    fields = "\n".join(
        f"    static final String {name} = {java_literal(value)};"
        for name, value in strings.items()
    )
    (package / "AppText.java").write_text(
        "// Generated from res/values/strings.xml.\n"
        "package com.musicupdater.app;\n\n"
        "final class AppText {\n"
        "    private AppText() {}\n\n"
        "    private static final java.util.regex.Pattern SLOT = java.util.regex.Pattern.compile(\"\\\\{(\\\\d+)\\\\}\");\n\n"
        "    static String format(String template, Object... values) {\n"
        "        java.util.regex.Matcher slots = SLOT.matcher(template);\n"
        "        StringBuilder result = new StringBuilder();\n"
        "        int start = 0;\n"
        "        while (slots.find()) {\n"
        "            result.append(template, start, slots.start());\n"
        "            int index = Integer.parseInt(slots.group(1));\n"
        "            result.append(index < values.length ? values[index] : slots.group());\n"
        "            start = slots.end();\n"
        "        }\n"
        "        return result.append(template, start, template.length()).toString();\n"
        "    }\n\n"
        + fields + "\n}\n",
        encoding="utf-8",
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strings", type=Path, default=MAIN / "res/values/strings.xml")
    parser.add_argument("--web-output", type=Path, required=True)
    parser.add_argument("--java-output", type=Path)
    parser.add_argument("--res-output", type=Path)
    args = parser.parse_args()
    values = read_strings(args.strings)
    write_web(values, args.web_output)
    generate_brand(args.web_output,args.res_output)
    if args.java_output:
        write_java(values, args.java_output)
