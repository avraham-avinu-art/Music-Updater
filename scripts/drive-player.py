"""Measure missing audio lengths using the visible public Drive player clock."""
import asyncio
import gzip
import hashlib
import json
import pathlib
import re
import time
import sys
import unittest
import urllib.parse

CLOCK = re.compile(r"^((?:\d{1,2}:)?\d{1,2}:[0-5]\d)\s*/\s*((?:\d{1,2}:)?\d{1,2}:[0-5]\d)$")
OUT = pathlib.Path("observations/reports/verified-web-audio/measured-drive-player.json")


def duration(text):
    match = CLOCK.fullmatch(re.sub(r"[\u200e\u200f\u202a-\u202e\u2066-\u2069]", "", text).strip())
    if not match:
        return 0
    def seconds(value):
        parts = [int(x) for x in value.split(":")]
        if len(parts) == 3 and parts[-2] >= 60:
            return -1
        return parts[-1] + 60 * parts[-2] + (3600 * parts[0] if len(parts) == 3 else 0)
    elapsed, total = seconds(match[1]), seconds(match[2])
    return total * 1000 if 0 <= elapsed <= total and 0 < total < 86400 else 0


def identity(row):
    return row["id"], row.get("revision",""), hashlib.sha256(row["url"].encode()).hexdigest()

 
def control_batch(controls, cursor, limit=8):
    # Rotate across distinct files rather than repeatedly probing the same
    # unavailable five public previews. Keep selection stable across runs.
    distinct = {}
    for row in sorted(controls, key=lambda row: identity(row)[2]):
        distinct.setdefault(row["driveId"], row)
    ordered = list(distinct.values())
    if not ordered:
        return [], 0
    start = cursor % len(ordered)
    count = min(limit, len(ordered))
    return [ordered[(start + i) % len(ordered)] for i in range(count)], (start + count) % len(ordered)


class ControlTests(unittest.TestCase):
    def test_player_clock_after_start(self):
        self.assertEqual(duration("0:00 / 3:47"), 227000)
        self.assertEqual(duration("0:12 / 3:47"), 227000)
        self.assertEqual(duration("1:02:03 / 1:15:11"), 4511000)
        self.assertEqual(duration("0:12 / 90:00"), 5400000)
        self.assertEqual(duration("3:48 / 3:47"), 0)
        self.assertEqual(duration("0:00 / 0:00"), 0)
        self.assertEqual(duration("0:05"), 0)

    def test_rotation_and_distinct_ids(self):
        rows = [{"id": str(i), "driveId": str(i), "url": str(i)} for i in range(12)]
        a, cursor = control_batch(rows + [dict(rows[0], id="alias")], 0, 5)
        b, cursor = control_batch(rows, cursor, 5)
        self.assertEqual(len(a), 5)
        self.assertEqual(len({r["driveId"] for r in a + b}), 10)
        c, _ = control_batch(rows, cursor, 5)
        self.assertEqual(len(c), 5)
        self.assertEqual(control_batch([], 9), ([], 0))


async def main():
    from playwright.async_api import async_playwright, Error
    with gzip.open("input.json.gz") as f:
        rows = json.load(f)["items"]
    state = json.loads(OUT.read_text()) if OUT.exists() else {"records":[]}
    if time.time() < state.get("resume",0):
        print("::notice::Public viewer cooldown active; measurements deferred")
        return
    saved = state["records"]
    attempted = state.setdefault("attempted",{})
    def checkpoint():
        OUT.write_text(json.dumps(state,indent=1,sort_keys=True)+"\n")
    known = {(x["id"],x["revision"],x["catalogUrlSha256"]) for x in saved}
    pending = []
    controls = []
    for x in rows:
        i = x.get("driveId","")
        url = urllib.parse.urlsplit(x["url"])
        if (x["source"] != "bot" or not x.get("size") or not x["mime"].startswith("audio/")
                or not re.fullmatch("[a-zA-Z0-9_-]{15,100}",i)
                or url.hostname != "drive.usercontent.google.com"
                or urllib.parse.parse_qs(url.query).get("id") != [i]):
            continue
        if not x["durationMs"] and identity(x) not in known:
            pending.append(x)
        if x.get("fileEvidence",{}).get("durationMs",[None,None])[1] == "full-decoded-audio":
            controls.append(x)
    pending.sort(key=lambda row:(attempted.get(identity(row)[2],0), identity(row)[2]))
    pending = [row for row in pending if attempted.get(identity(row)[2],0)<time.time()-86400]
    print("Pending with known size",len(pending),flush=True)
    if not pending:
        return
    stop = asyncio.Event()
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(channel="chrome")
        context = await browser.new_context(locale="en-US",accept_downloads=False)
        async def measure(row):
            url = "https://drive.google.com/file/d/"+row["driveId"]+"/view"
            page = await context.new_page()
            try:
                response = await page.goto(url,wait_until="domcontentloaded",timeout=35000)
                if response.status in (429,403,503) or page.url.startswith("https://www.google.com/sorry/"):
                    stop.set()
                    return 0
                if response.status != 200 or page.url != url:
                    return 0
                raw = await response.text()
                data = json.JSONDecoder().raw_decode(raw.split("itemJson: ",1)[1])[0]
                if data[16] != url or not data[11].startswith("audio/") or int(data[25][2]) != row["size"]:
                    return 0
                # The clock is not necessarily at 0:00 and some public
                # viewers expose metadata only after the normal Play action.
                failure = page.get_by_text(re.compile(r"couldn.t preview|no preview available|unable to play|too many users|download quota exceeded",re.I))
                start = time.monotonic()
                clicked = False
                while time.monotonic() - start < 35:
                    if stop.is_set() or page.url != url:
                        return 0
                    if await failure.first.is_visible():
                        if re.search(r"too many users|quota exceeded",await failure.first.inner_text(),re.I):
                            stop.set()
                        print("Drive displayed a preview error",flush=True)
                        return 0
                    for frame in page.frames:
                        try:
                            clocks = frame.get_by_text(CLOCK)
                            for n in range(min(await clocks.count(), 8)):
                                clock = clocks.nth(n)
                                if await clock.is_visible():
                                    ms = duration(await clock.inner_text(timeout=1000))
                                    if ms:
                                        return ms
                            # Read only loaded media metadata of the verified
                            # audio preview, never an inferred file length.
                            lengths = await frame.locator("audio,video").evaluate_all(
                                "(els) => els.filter(e => e.readyState >= 1 && e.currentSrc && Number.isFinite(e.duration) && e.duration > 0 && e.duration < 86400).map(e => Math.round(e.duration * 1000))")
                            if len(set(lengths)) == 1:
                                return lengths[0]
                            if not clicked and time.monotonic() - start > 2:
                                play = frame.get_by_role("button",name=re.compile(r"^(play|play audio|play audio file)$",re.I)).first
                                if await play.is_visible():
                                    await play.click(timeout=2000)
                                    clicked = True
                        except Error:
                            continue
                    await asyncio.sleep(0.5)
                return 0
            except (Error,ValueError,TypeError,IndexError,AttributeError):
                return 0
            finally:
                await page.close()
        passed = 0
        selected, next_cursor = control_batch(controls, state.get("controlCursor", 0))
        if len(selected) < 2:
            raise ValueError("Catalog lacks two distinct decoded-audio controls")
        state["controlCursor"] = next_cursor
        for x in selected:
            ms = await measure(x)
            if stop.is_set():
                state["resume"] = int(time.time())+86400
                checkpoint()
                return
            if ms:
                if abs(ms-x["durationMs"])>1500:
                    raise ValueError("Player control disagrees with decoded audio")
                passed += 1
                if passed == 2:
                    break
        if passed < 2:
            # No unverified duration is accepted. Preserve prior observations
            # and retry a different bounded control batch after cooldown.
            state["resume"] = int(time.time()) + 3600
            state["controlStatus"] = "deferred-unavailable"
            checkpoint()
            print(f"::warning::Public player validation deferred: {passed}/2 controls passed; {len(pending)} tracks remain pending", flush=True)
            await browser.close()
            return
        state["controlStatus"] = "verified"
        state.pop("resume", None)
        checkpoint()
        started = time.monotonic()
        empty = 0
        for idx in range(0,len(pending),2):
            if stop.is_set() or empty>=6 or time.monotonic()-started>5400:
                break
            batch = pending[idx:idx+2]
            values = await asyncio.gather(*(measure(row) for row in batch))
            for row,ms in zip(batch,values):
                attempted[identity(row)[2]] = int(time.time())
                if not ms:
                    empty += 1
                    continue
                empty = 0
                checked = int(time.time()*1000)
                rid,rev,digest = identity(row)
                saved.append(dict(source="bot",id=rid,revision=rev,catalogUrlSha256=digest,
                                  size=row["size"],durationMs=ms,checkedAt=checked,
                                  method="public-drive-viewer",
                                  fieldEvidence={"durationMs":[ms,"public-drive-viewer",checked]}))
            if empty>=6 and not stop.is_set():
                fresh, next_cursor = control_batch(controls, state["controlCursor"], 1)
                control = fresh[0]
                state["controlCursor"] = next_cursor
                check = await measure(control)
                if check and abs(check-control["durationMs"])>1500:
                    raise ValueError("Fresh player control disagrees with decoded audio")
                if check and not stop.is_set():
                    print("Fresh control passed; trying unrelated tracks",flush=True)
                    empty = 0
            if stop.is_set() or empty>=6:
                print("Provider stop" if stop.is_set() else "Player clocks unavailable")
                state["resume"] = int(time.time())+(86400 if stop.is_set() else 1800)
            checkpoint()
            await asyncio.sleep(4)
            print("Checked",idx+len(batch),"retained",len(saved),flush=True)
        await browser.close()


if __name__=="__main__":
    if "--self-test" in sys.argv:
        unittest.main(argv=[sys.argv[0]])
    else:
        asyncio.run(main())
