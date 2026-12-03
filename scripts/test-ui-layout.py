#!/usr/bin/env python3
"""Exercise the packaged UI with real layout and local, deterministic catalog rows."""
import mimetypes
import os
import shutil
import subprocess
import tempfile
from pathlib import Path
from urllib.parse import urlparse
import xml.etree.ElementTree as ET

from playwright.sync_api import sync_playwright

ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
GENERATE_TEXT = ASSETS.parent / "text/generate.py"
STRINGS = ASSETS.parent / "res/values/strings.xml"
ORIGIN = "https://music-updater.local"
SONGS = [dict(id=f"layout-{n}", title=f"שיר לבדיקה {n}", artist="אמן לבדיקה", source="nigun",
              status="new", selectionEligible=True) for n in range(95)]


def serve(route, generated):
    name = urlparse(route.request.url).path.lstrip("/") or "index.html"
    root = generated if name in ("index.html", "texts.js") else ASSETS
    path = (root / name).resolve()
    if not path.is_relative_to(root) or not path.is_file():
        route.fulfill(status=404)
        return
    route.fulfill(body=path.read_bytes(), content_type=mimetypes.guess_type(name)[0] or "application/octet-stream")


def capture(page, name, width):
    output = os.environ.get("LAYOUT_EVIDENCE_DIR")
    if output and width in (360, 1280):
        directory = Path(output)
        directory.mkdir(parents=True, exist_ok=True)
        page.screenshot(path=directory / f"{name}-{width}.png", animations="disabled")


def check_scroll(page, selector, button):
    box = page.locator(selector)
    assert box.evaluate("e => e.scrollHeight > e.clientHeight && getComputedStyle(e).overflowY === 'auto'"), selector
    before = page.evaluate("window.scrollY")
    box.evaluate("e => e.scrollTop = e.scrollHeight")
    assert box.evaluate("e => e.scrollTop > 0")
    assert page.evaluate("window.scrollY") == before
    bounds = page.locator(button).evaluate("""b => {
        const r=b.getBoundingClientRect(), p=b.parentElement.getBoundingClientRect();
        return [r.top, r.bottom, p.top, p.bottom];
    }""")
    top, bottom, panel_top, panel_bottom = bounds
    assert top >= panel_top - 1 and bottom <= panel_bottom + 1, (button, bounds)
    page.locator(button).click()


def panels(page):
    return [page.locator(s).bounding_box() for s in
            (".music-search-card", ".music-search-results")]


def check_panels(page):
    form, results = panels(page)
    assert form["x"] > results["x"], (form, results)
    for key in ("height", "width", "y"):
        assert abs(form[key] - results[key]) <= 1, (key, form, results)


def verify_wordmark(page, selector):
    image = page.locator(selector)
    image.wait_for(state="visible")
    assert image.evaluate("""e => [...e.querySelectorAll('img')].length===2 &&
        [...e.querySelectorAll('img')].every(i=>i.complete && i.naturalWidth===420 &&
        i.naturalHeight===141 && new URL(i.src).origin===location.origin &&
        new URL(i.src).pathname==='/brand-wordmark.webp')""")
    assert image.evaluate("""e=>{
        const a=e.querySelector('.brand-part-word').getBoundingClientRect(),b=e.querySelector('.brand-part-logo').getBoundingClientRect();
        const r=e.getBoundingClientRect();
        return r.width>0 && r.height>0 &&
            Math.abs(r.height-r.width*141/438)<1.5 &&
            Math.abs(a.width-r.width*308/438)<1.5 &&
            Math.abs(b.width-r.width*112/438)<1.5 &&
            Math.abs(b.left-a.right-r.width*18/438)<1.5 &&
            Math.abs(a.height-r.height)<1 && Math.abs(b.height-r.height)<1;
    }""")
    assert image.evaluate("""e => {
        const r=e.getBoundingClientRect();
        return r.width>0 && r.height>0 && r.left>=-1 && r.right<=innerWidth+1;
    }""")
    assert image.evaluate("e => e.parentElement.classList.contains('brand-art-ready')")
    assert image.evaluate("""e => {
        const p=e.parentElement,s=getComputedStyle(p),r=p.getBoundingClientRect();
        if(!s.backgroundImage.includes('rgb(17, 3, 91)') || !s.backgroundImage.includes('rgb(5, 4, 34)')) return false;
        if(innerWidth>540) return true;
        const host=p.parentElement,hs=getComputedStyle(host),hr=host.getBoundingClientRect();
        const available=host.clientWidth-parseFloat(hs.paddingLeft||0)-parseFloat(hs.paddingRight||0);
        return Math.abs(r.width-available)<=2 && Math.abs(e.getBoundingClientRect().width-(r.width-parseFloat(s.paddingLeft)-parseFloat(s.paddingRight)))<=2;
    }"""), "Approved continuous gradient and full available width must survive layout changes"


def verify_appearance(browser, generated):
    page = browser.new_page(viewport={"width":360,"height":640},locale="he-IL")
    page.route(ORIGIN + "/**", lambda request: serve(request, generated))
    page.goto(ORIGIN + "/index.html")
    baseline = None
    for tab in ("search","library","journal","sources","settings"):
        page.locator(".bottom-nav [data-tab="+tab+"]").click()
        head = page.locator("#screen-"+tab+" h1")
        symbol = page.locator("#screen-"+tab+" .heading-icon").bounding_box()
        box = head.bounding_box()
        metrics = (box["y"],head.evaluate("e=>parseFloat(getComputedStyle(e).fontSize)"),symbol["width"],symbol["height"])
        if baseline is None: baseline=metrics
        else: assert all(abs(a-b)<1 for a,b in zip(metrics,baseline)), (tab,metrics,baseline)
    page.locator("[data-settings-open=appearance]").click()
    assert not page.locator("#settings-root-symbol").is_visible()
    assert not page.locator("#settings-brand-footer").is_visible()
    assert page.locator("#settings-back").bounding_box()["x"] > page.locator("#settings-title").bounding_box()["x"]
    for key in ("textScale","displayScale","listDensity"):
        assert page.locator("#"+key+"-trigger").is_visible()
    for settings in ({"textScale":"120","displayScale":"90","listDensity":"compact"},
                     {"textScale":"90","displayScale":"110","listDensity":"spacious"}):
        page.evaluate("window.onNativeState", {"settings":settings})
        assert page.locator("html").get_attribute("data-font-scale")==settings["textScale"]
        assert page.locator("html").get_attribute("data-ui-scale")==settings["displayScale"]
        assert page.locator("html").get_attribute("data-list-density")==settings["listDensity"]
        for tab in ("home","search","library","journal","sources","settings"):
            page.locator(".bottom-nav [data-tab="+tab+"]").click()
            assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1"),(tab,settings)
    page.locator("[data-settings-open=appearance]").click()
    capture(page,"appearance",360)
    page.close()
    print("Verified uniform headings and independent display preferences")


def verify_panel_themes(browser, generated):
    page=browser.new_page(viewport={"width":360,"height":800},locale="he-IL")
    page.route(ORIGIN+"/**", lambda request: serve(request,generated))
    page.goto(ORIGIN+"/index.html")
    for theme in ("dark","dim","light"):
        page.evaluate("window.onNativeState", {"settings":{"theme":theme},"stats":{"todayBytes":1048576,"monthBytes":4194304,"downloadedCount":20,"downloadedThisMonth":5}})
        assert page.locator("html").get_attribute("data-theme")==theme
        page.locator(".bottom-nav [data-tab=home]").click()
        assert page.locator(".quota-stat").evaluate("e=>getComputedStyle(e).backgroundImage")==page.locator(".library-stat").evaluate("e=>getComputedStyle(e).backgroundImage")
        assert page.locator("#home-auto-toggle").evaluate("""e=> {
          const c=getComputedStyle(e),parent=getComputedStyle(e.closest('.hero-card'));
          return c.backgroundColor!==parent.backgroundColor && c.borderTopStyle==='solid' && parseFloat(c.borderTopWidth)>=1;
        }""")
        capture(page,"home-"+theme,360)
        page.locator(".bottom-nav [data-tab=search]").click()
        assert page.locator(".music-search-card").evaluate("e=>getComputedStyle(e).backgroundImage")==page.locator(".music-search-results").evaluate("e=>getComputedStyle(e).backgroundImage")
        assert page.locator(".search-field:visible").first.evaluate("e=>getComputedStyle(e).borderTopStyle==='solid'")
        page.locator(".bottom-nav [data-tab=settings]").click()
        for section in ("schedule","quotas","filter","storage","appearance"):
            page.locator("[data-settings-open="+section+"]").click()
            assert not page.locator("#settings-brand-footer").is_visible()
            assert not page.locator("#settings-root-symbol").is_visible()
            assert page.locator("#settings-back").evaluate("""e=>{
                const b=e.getBoundingClientRect(),h=document.getElementById('settings-title').getBoundingClientRect();
                return b.left-h.right>=8 && getComputedStyle(e).direction==='rtl';
            }""")
            assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
            page.locator("#settings-back").click()
            assert page.locator("#settings-root-symbol").is_visible()
            assert page.locator("#settings-brand-footer").is_visible()
        page.locator(".bottom-nav [data-tab=library]").click()
        assert page.locator("#library-summary-art").get_attribute("data-visual-state")=="ready"
        capture(page,"library-"+theme,360)
    page.close()
    print("Verified paired cards, distinct controls and compact RTL detail headings in all three themes")


def verify_wordmark_fallback(browser, generated):
    page = browser.new_page(viewport={"width": 360, "height": 640})
    page.route(ORIGIN + "/**", lambda request: serve(request, generated))
    page.route(ORIGIN + "/brand-wordmark.webp", lambda route: route.fulfill(status=200,content_type="text/html",body="<html>Image unavailable</html>"))
    page.goto(ORIGIN + "/index.html")
    assert page.locator("#home-brand-banner .brand-word-image").evaluate("e => e.complete && e.naturalWidth === 0")
    assert not page.locator("#home-brand-banner").is_visible()
    assert page.locator(".brand-word").first.is_visible()
    page.locator(".bottom-nav [data-tab=settings]").click()
    assert not page.locator("#settings-brand-banner").is_visible()
    assert page.locator(".footer-wordmark").is_visible()
    page.close()
    print("Verified readable fallback when the wordmark request fails")


def exercise(browser, generated, width, height):
    page = browser.new_page(viewport={"width": width, "height": height}, locale="he-IL")
    errors = []
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    page.route(ORIGIN + "/**", lambda request: serve(request, generated))
    page.goto(ORIGIN + "/index.html")
    page.evaluate("document.fonts.ready")
    page.evaluate("window.onNativeState", {"songs": SONGS, "catalogInfo": {
        "query": "", "filter": "new", "total": 95, "returned": 95, "matchingCount": 95, "eligibleCount": 95}})
    wide = width >= 760
    assert page.locator("#catalog-list article").count() == 40
    assert page.locator(".home-catalog h2").text_content() == "שירים חדשים להורדה"
    verify_wordmark(page, "#home-brand-banner")
    assert page.locator("#screen-home .heading-icon").count() == 0
    assert page.locator("#screen-home .home-refresh").is_visible()
    assert page.locator("#home-title").evaluate("e=>e.getBoundingClientRect().width<=1")
    assert not page.locator(".brand-word").first.is_visible()
    capture(page, "home", width)
    if wide:
        right = page.locator(".home-overview").bounding_box()
        left = page.locator(".home-catalog").bounding_box()
        for key in ("height", "width", "y"):
            assert abs(right[key]-left[key]) <= 1, (key,right,left)
        assert page.locator("#catalog-filter-downloaded").count() == 0
        check_scroll(page, ".catalog-scroll", "#catalog-more")
        assert page.locator("#catalog-list article").count() == 80
    page.evaluate("window.onNativeState", {"stats":{"todayBytes":1024,"monthBytes":4096,"downloadedCount":20,"downloadedThisMonth":5}})
    assert page.locator("#today-graphic-fill").evaluate("e=>e.style.width") == "25%"
    assert page.locator("#month-graphic-fill").evaluate("e=>e.style.width") == "100%"
    assert page.locator("#library-month-graphic-fill").evaluate("e=>e.style.width") == "25%"
    cards = page.locator(".stat-grid > *")
    assert cards.count() == 2
    assert cards.nth(0).evaluate("e=>getComputedStyle(e).backgroundImage") == cards.nth(1).evaluate("e=>getComputedStyle(e).backgroundImage")
    assert abs(cards.nth(0).bounding_box()["height"] - cards.nth(1).bounding_box()["height"]) <= 1
    page.locator(".bottom-nav [data-tab=search]").click()
    assert not page.locator(".topbar").is_visible()
    assert page.locator("#search-form-title").is_visible()
    assert page.locator("#search-form-title").text_content() == "אפשרויות חיפוש"
    assert page.locator("#screen-search .page-heading .subheading").is_visible()
    assert page.locator("#screen-search .page-heading .subheading").text_content() == "חיפוש ידני של שירים במקורות לפי שם או טווח תאריכים."
    assert not page.locator("#music-search-query-clear").is_visible()
    page.locator("#music-search-query").fill("test")
    assert page.locator("#music-search-query-clear").is_visible()
    page.locator("#music-search-query-clear").click()
    assert page.locator("#music-search-query").input_value() == ""
    assert not page.locator("#music-search-query-clear").is_visible()
    if wide:
        check_panels(page)
    assert page.locator(".music-search-card").evaluate("e=>getComputedStyle(e).backgroundImage") == page.locator(".music-search-results").evaluate("e=>getComputedStyle(e).backgroundImage")
    page.evaluate("window.onNativeState", {"searchSongs": SONGS, "searchInfo": {
        "mode": "name", "query": "אמן", "requestKey": "layout-search", "status": "complete",
        "total": len(SONGS), "returned": len(SONGS), "truncated": False}})
    assert page.locator("#music-search-list article").count() == 40
    assert page.locator("#search-results-art").get_attribute("data-visual-state") == "ready"
    capture(page, "search", width)
    page.locator("#music-search-list .song-select").first.click()
    if wide:
        check_panels(page)
        check_scroll(page, ".search-results-scroll", "#music-search-more")
        assert page.locator("#music-search-list article").count() == 80
    assert page.locator("#music-search-list input[type=checkbox]").first.is_checked()
    page.locator(".bottom-nav [data-tab=settings]").click()
    verify_wordmark(page, "#settings-brand-banner")
    assert not page.locator(".footer-wordmark").is_visible()
    page.locator(".app-footer").scroll_into_view_if_needed()
    capture(page, "settings-branding", width)
    assert page.locator("[data-settings-open]").count() == 5
    page.locator("[data-settings-open=quotas]").click()
    assert page.locator("#settings-title").text_content() == "מכסות ונפח גלישה"
    assert not page.locator(".topbar").is_visible()
    quota_page = page.locator("[data-settings-page=quotas]")
    assert quota_page.is_visible() and page.locator("#settings-back").is_visible()
    assert not page.locator("#settings-brand-footer").is_visible()
    assert not page.locator("#settings-root-symbol").is_visible()
    assert page.locator("#settings-back").bounding_box()["x"] > page.locator("#settings-title").bounding_box()["x"]
    page.evaluate("window.onNativeState", {"stats": {"networkUsage": {
        "today": {"total": 2048, "breakdown": {"scan": 1024, "failed": 1024}},
        "cycle": {"total": 8192, "breakdown": {"scan": 4096, "saved": 4096}},
    }}})
    assert page.locator("#traffic-total").text_content() == "8 KB"
    page.locator("[data-traffic-period=today]").click()
    assert page.locator("#traffic-total").text_content() == "2 KB"
    assert page.locator("#traffic-scan").text_content() == "1 KB"
    assert page.locator("#traffic-failed").text_content() == "1 KB"
    assert page.locator("#traffic-scan-graphic").evaluate("e=>e.style.width") == "50%"
    assert page.locator("#traffic-failed-graphic").evaluate("e=>e.style.width") == "50%"
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), (width, height)
    capture(page, "traffic-quotas", width)
    page.locator(".bottom-nav [data-tab=settings]").click()
    assert page.locator("#settings-menu").is_visible()
    page.locator(".bottom-nav [data-tab=sources]").click()
    page.locator(".source-priority-card > summary").click()
    assert not page.locator("#deferFileMb").is_visible()
    assert not page.locator(".topbar").is_visible()
    page.locator(".bottom-nav [data-tab=settings]").click()
    page.locator("[data-settings-open=schedule]").click()
    assert page.locator("#autoEnabled").is_visible()
    assert page.locator("#scanIntervalMinutes-trigger").is_visible()
    assert not page.locator("#freshUpdatesPolicy-trigger").is_visible()
    assert page.locator("#windowStart-hour-trigger").is_visible()
    page.locator("#windowStart-hour-trigger").click()
    assert page.locator("#windowStart-hour-option-12").is_visible()
    page.locator("#windowStart-hour-option-12").click()
    assert page.locator("#windowStart").input_value().startswith("12:")
    assert not page.locator(".topbar").is_visible()
    page.locator("[data-date-mode=range]").click()
    assert page.locator("#dateFrom-hebrew").is_visible() or page.locator("#dateFrom-gregorian").is_visible()
    assert page.locator("#dateTo-hebrew").count() == 0
    assert page.locator("#dateTo-gregorian").count() == 0
    for card in page.locator("[data-settings-page=schedule] .settings-card:visible").all():
        assert card.locator(".setting-card-heading h2").count() == 1
    capture(page, "update-scheduling", width)
    page.locator(".bottom-nav [data-tab=settings]").click()
    page.locator("[data-settings-open=filter]").click()
    assert page.locator("#freshUpdatesPolicy-trigger").is_visible()
    assert page.locator("#deferFileMb").is_visible()
    page.locator(".bottom-nav [data-tab=sources]").click()
    assert page.locator("#driveRecursive").is_visible()
    page.locator(".bottom-nav [data-tab=library]").click()
    assert page.locator("#library-index").evaluate("e => !!e.closest(\".note-panel\")")
    page.evaluate("window.onNativeState", {"stats":{"downloadedCount":20,"downloadedThisMonth":5}})
    assert page.locator("#library-summary-month-fill").evaluate("e=>e.style.width") == "25%"
    assert page.locator("#library-summary-art").get_attribute("data-visual-state") == "ready"
    assert page.locator("#library-summary-total-fill").evaluate("e=>e.style.width") == "100%"
    page.evaluate("window.onNativeState", {"history":[dict(id=f"saved-{n}",title=f"שיר בספרייה {n}",artist="אמן",status="downloaded",source="nigun") for n in range(4)],"historyInfo":{"query":"","total":20,"returned":4,"truncated":True}})
    capture(page,"library",width)
    page.locator(".bottom-nav [data-tab=journal]").click()
    title = "שם ארוך של יצירה " * 25
    rows = [{"eventId": i + 1, "song": {"title": text, "artist": "אמן", "source": "nigun"},
             "existing": {"name": "קובץ קיים.mp3"}, "retryAvailable": True}
            for i, text in enumerate(("שם קצר", title))]
    page.evaluate("window.onNativeState", {"duplicateLog": rows, "duplicateLogInfo": {"total": 2, "query": ""}})
    records = page.locator(".activity-log-row")
    assert records.count() == 2
    assert abs(records.nth(0).bounding_box()["height"] - records.nth(1).bounding_box()["height"]) <= 1
    records.nth(1).locator("[data-journal-details]").click()
    assert page.locator("#journal-detail-dialog").is_visible()
    assert page.locator("#journal-detail-title").text_content() == title
    page.locator("#journal-detail-dialog button").click()
    assert records.first.locator("[data-log-action]").is_enabled()
    assert not errors, errors
    print(f"Verified Home, Search, settings and fonts at {width} x {height}")
    page.close()


def verify_editable_text(browser, directory):
    tree = ET.parse(STRINGS)
    changed = "נוסח חדש <b>לטקסט</b> & מוזיקה"
    tree.find("./string[@name='home_update_now']").text = changed
    # Edit the file used by both the static template and the dynamic buttons.
    edited = directory / "strings.xml"
    tree.write(edited, encoding="utf-8", xml_declaration=True)
    generated = directory / "edited"
    subprocess.run(["python3", GENERATE_TEXT, "--strings", edited, "--web-output", generated], check=True)
    assert "&lt;b&gt;" in (generated / "index.html").read_text(encoding="utf-8")
    page = browser.new_page()
    page.route(ORIGIN + "/**", lambda request: serve(request, generated))
    page.goto(ORIGIN + "/index.html")
    assert page.locator("#main-sync-button span").text_content() == changed
    assert page.locator("#main-sync-button b").count() == 0
    page.close()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory, sync_playwright() as playwright:
        generated = Path(directory)
        subprocess.run(["python3", GENERATE_TEXT, "--web-output", generated], check=True)
        chrome = shutil.which("google-chrome") or shutil.which("chromium")
        browser = playwright.chromium.launch(executable_path=chrome)
        for viewport in ((360, 640), (760, 540), (1024, 600), (1280, 800)):
            exercise(browser, generated, *viewport)
        verify_appearance(browser, generated)
        verify_panel_themes(browser, generated)
        verify_wordmark_fallback(browser, generated)
        verify_editable_text(browser, generated)
        browser.close()
