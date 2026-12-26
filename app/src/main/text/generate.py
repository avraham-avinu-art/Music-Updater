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
    # Clean obsolete derived artwork when rebuilding an existing local workspace.
    (output / "brand-wordmark-spaced.webp").unlink(missing_ok=True)
    (output / "index.html").write_text(html, encoding="utf-8")
    (output / "texts.js").write_text(
        "window.appTexts = Object.freeze(" + json.dumps(web, ensure_ascii=True) + ");\n",
        encoding="utf-8",
    )


def write_host(strings, output):
    # Host-only catalog tools and JVM tests have no Android Resources.
    output.mkdir(parents=True, exist_ok=True)
    def escaped(value):
        # java.util.Properties encodes each UTF-16 code unit separately.
        units = value.encode("utf-16-be").hex()
        return "".join("\\u" + units[i:i+4] for i in range(0, len(units), 4))

    (output / "app-text.properties").write_text(
        "".join(key + "=" + escaped(value) + "\n"
                for key, value in strings.items()), encoding="ascii")


def write_java(strings, output):
    package = output / "com/musicupdater/app"
    package.mkdir(parents=True, exist_ok=True)
    fields = "\n".join(
        f'    static final String {name} = text(R.string.{name}, "{name}");'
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
        """
    private static String text(int id, String key) {
        if (App.textResources != null) return App.textResources.getString(id);
        return java.util.Objects.requireNonNull(Host.values.getProperty(key), key);
    }

    private static final class Host {
        static final java.util.Properties values = new java.util.Properties();
        static {
            try (java.io.InputStream in = AppText.class.getResourceAsStream("/app-text.properties")) {
                if (in == null) throw new IllegalStateException("Application resources not initialized");
                values.load(in);
            } catch (java.io.IOException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

"""
        + fields + "\n}\n",
        encoding="utf-8",
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strings", type=Path, default=MAIN / "res/values/strings.xml")
    parser.add_argument("--web-output", type=Path)
    parser.add_argument("--host-output", type=Path)
    parser.add_argument("--java-output", type=Path)
    args = parser.parse_args()
    values = read_strings(args.strings)
    if args.web_output:
        write_web(values, args.web_output)
    if args.host_output:
        write_host(values, args.host_output)
    if args.java_output:
        write_java(values, args.java_output)
