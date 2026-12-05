"""Summarize PSS, not RSS sums. Candidate renderers are cross-checkable in raw dumps."""
import pathlib
import re
import sys
root = pathlib.Path(sys.argv[1])

def metrics(path):
    text = path.read_text(errors="replace")
    pss = re.search(r"TOTAL PSS:\s+(\d+)", text)
    rss = re.search(r"TOTAL RSS:\s+(\d+)", text)
    swap = re.search(r"TOTAL SWAP(?: PSS)?\s*\(KB\):\s+(\d+)", text)
    if pss is None:
        return None, None, None
    return int(pss[1]), int(rss[1]) if rss else None, int(swap[1]) if swap else None

def mib(kib):
    return "n/a" if kib is None else f"{kib / 1024:.2f}"

print("API", (root / "api.txt").read_text().strip())
print("scenario,stage,main_pss_mib,main_rss_mib,main_swap_mib,new_renderer_count,new_renderer_pss_mib,combined_candidate_pss_mib,50_mib_gate")
for d in sorted(root.glob("*/*")):
    if not d.is_dir() or not (d / "main.txt").exists():
        continue
    pss, rss, swap = metrics(d / "main.txt")
    renderer = [metrics(p)[0] for p in d.glob("renderer-*.txt")]
    renderer_pss = None if any(p is None for p in renderer) else sum(renderer)
    combined = None if pss is None or renderer_pss is None else pss + renderer_pss
    # A non-WebView measurement with renderer candidates needs manual attribution.
    attribution_unknown = (d.parent.name == "web" and len(renderer) != 1) or (d.parent.name != "web" and len(renderer) != 0)
    gate = "UNVERIFIED" if combined is None or attribution_unknown else ("PASS" if combined <= 51200 else "FAIL")
    print(f"{d.parent.name},{d.name},{mib(pss)},{mib(rss)},{mib(swap)},{len(renderer)},{mib(renderer_pss)},{mib(combined)},{gate}")
