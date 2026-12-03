/* Runs the shipped app.js with a small non-rendering DOM adapter and an asynchronous
 * native bridge fixture. This checks real event/state behavior, not layout or Android. */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const crypto = require("node:crypto");
const os = require("node:os");
const path = require("node:path");
const {execFileSync} = require("node:child_process");
const vm = require("node:vm");
const test = require("node:test");

const assets = path.join(__dirname, "../app/src/main/assets");
const textGenerator = path.join(assets, "../text/generate.py");
const generated = fs.mkdtempSync(path.join(os.tmpdir(), "music-updater-web-"));
let html, textScript;
try {
  execFileSync("python3", [textGenerator, "--web-output", generated]);
  html = fs.readFileSync(path.join(generated, "index.html"), "utf8");
  textScript = fs.readFileSync(path.join(generated, "texts.js"), "utf8");
} finally {
  fs.rmSync(generated, {recursive: true, force: true});
}
const script = fs.readFileSync(path.join(assets, "app.js"), "utf8");
const copy = value => JSON.parse(JSON.stringify(value));

function application(queryReply, options = {}) {
  const elements = [], handlers = new Map(), windowHandlers = new Map(), timers = new Map();
  const commands = [], queries = [], journalQueries = [];
  let timerId = 0;
  function matches(element, selector) {
    const attr = selector.match(/^(?:([\w-]+))?\[([\w-]+)(?:="([^"]*)")?\]$/);
    if (attr) return (!attr[1] || element.tagName === attr[1]) &&
      Object.hasOwn(element.attrs, attr[2]) && (attr[3] === undefined || element.attrs[attr[2]] === attr[3]);
    if (selector[0] === ".") return element.classes.has(selector.slice(1));
    return element.tagName === selector;
  }
  function register(element) {
    if (!elements.includes(element)) elements.push(element);
    return element;
  }
  function unregister(element) {
    element.childNodes.forEach(unregister);
    const index = elements.indexOf(element);
    if (index !== -1) elements.splice(index, 1);
  }
  function attributes(markup) {
    const attrs = {};
    for (const attr of markup.matchAll(/([\w-]+)(?:\s*=\s*"([^"]*)")?/g)) {
      attrs[attr[1]] = (attr[2] || "").replace(/&quot;/g, '"').replace(/&#39;/g, "'")
        .replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");
    }
    return attrs;
  }
  class Element {
    constructor(tagName, attrs = {}) {
      this.tagName = tagName; this.attrs = attrs; this.dataset = {};
      this.classes = new Set((attrs.class || "").split(/\s+/).filter(Boolean));
      this.listeners = new Map(); this.children = new Map(); this.childNodes = [];
      this.type = attrs.type || ""; this.min = attrs.min || ""; this.max = attrs.max || "";
      this.value = attrs.value || ""; this.checked = Object.hasOwn(attrs, "checked"); this.disabled = Object.hasOwn(attrs, "disabled"); this.hidden = Object.hasOwn(attrs, "hidden");
      this.open = Object.hasOwn(attrs, "open");
      this.textContent = ""; this.innerHTML = ""; this.style = {};
      this.scrollTop = 0;
      for (const [key, value] of Object.entries(attrs)) {
        if (key.startsWith("data-")) this.dataset[key.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = value;
      }
      this.classList = {
        add: (...names) => names.forEach(name => this.classes.add(name)),
        remove: (...names) => names.forEach(name => this.classes.delete(name)),
        contains: name => this.classes.has(name),
        toggle: (name, force) => {
          const enabled = force === undefined ? !this.classes.has(name) : force;
          if (enabled) this.classes.add(name); else this.classes.delete(name);
          return enabled;
        },
      };
    }
    get id() { return this.attrs.id || ""; }
    set id(value) { this.attrs.id = value; }
    get className() { return [...this.classes].join(" "); }
    set className(value) { this.classes = new Set(value.split(/\s+/)); }
    get value() { return this._value; }
    set value(value) { this._value = String(value); }
    get innerHTML() { return this._html; }
    set innerHTML(value) {
      this._html = String(value);
      while (this.firstChild) this.removeChild(this.firstChild);
      // Only interactive nodes emitted by the shipped row renderer are needed.
      // This remains a state/event fixture, with no claim to browser layout.
      for (const tag of this._html.matchAll(/<(input|button|details|summary|article)\b([^<>]*?)>/g)) {
        if (!/data-(?:catalog-select|search-select|song-action|log-event|log-row|log-toggle)=/.test(tag[2])) continue;
        this.appendChild(new Element(tag[1], attributes(tag[2])));
      }
    }
    get scrollHeight() { return this.classes.has("select-menu") ? this.childNodes.length * 54 + 12 : this.childNodes.length === 2 ? 3 : 0; }
    get clientHeight() { return Math.min(this.scrollHeight, parseFloat(this.style.maxHeight) || 360); }
    get offsetTop() { return this.parentNode ? this.parentNode.childNodes.indexOf(this) * 54 + 6 : 0; }
    get offsetHeight() { return 48; }
    get firstChild() { return this.childNodes[0] || null; }
    setAttribute(name, value) { this.attrs[name] = String(value); }
    getAttribute(name) { return this.attrs[name] ?? null; }
    removeAttribute(name) { delete this.attrs[name]; }
    addEventListener(name, callback) {
      if (!this.listeners.has(name)) this.listeners.set(name, []);
      this.listeners.get(name).push(callback);
    }
    dispatch(name, details = {}) {
      const event = {...details, type: name, target: this, defaultPrevented: false, preventDefault() { this.defaultPrevented = true; }, stopPropagation() {}};
      for (const handler of this.listeners.get(name) || []) handler(event);
      for (const handler of handlers.get(name) || []) handler(event);
      return event;
    }
    dispatchEvent(event) { this.dispatch(event.type, event); return true; }
    contains(element) { return element === this || this.childNodes.some(child => child.contains(element)); }
    closest(selector) { return matches(this, selector) ? this : this.parentNode ? this.parentNode.closest(selector) : null; }
    querySelector(selector) {
      function find(node) {
        for (const child of node.childNodes) {
          if (matches(child, selector)) return child;
          const nested = find(child); if (nested) return nested;
        }
        return null;
      }
      const real = find(this); if (real) return real;
      if (!this.children.has(selector)) this.children.set(selector, new Element(selector));
      return this.children.get(selector);
    }
    appendChild(child) { child.parentNode = this; this.childNodes.push(child); return register(child); }
    removeChild(child) { this.childNodes = this.childNodes.filter(value => value !== child); unregister(child); }
    insertAdjacentElement(_, child) { return register(child); }
    focus() { document.activeElement = this; this.dispatch("focusin"); }
    blur() { if(document.activeElement===this)document.activeElement=document.body; }
    getBoundingClientRect() {
      if (this.bounds) return this.bounds;
      if (this.classes.has("bottom-nav")) return {left: 0, right: window.innerWidth, top: window.innerHeight - 80, bottom: window.innerHeight, width: window.innerWidth, height: 80};
      return {left: 22, right: window.innerWidth - 22, top: 240, bottom: 288, width: window.innerWidth - 44, height: 48};
    }
    showModal() { this.open = true; }
    close() { this.open = false; }
  }
  const parents = [], voidTags = new Set(["area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"]);
  for (const tag of html.matchAll(/<(\/?)([a-z][\w-]*)\b([^<>]*?)>/g)) {
    if (tag[1]) { if (parents.at(-1)?.tagName === tag[2]) parents.pop(); continue; }
    const node = register(new Element(tag[2], attributes(tag[3])));
    if (parents.length) parents.at(-1).appendChild(node);
    if (!voidTags.has(tag[2]) && !/\/\s*$/.test(tag[3])) parents.push(node);
  }
  for (const block of html.matchAll(/<select\b([^>]*)>([\s\S]*?)<\/select\s*>/g)) {
    const id = block[1].match(/\bid="([^"]+)"/)[1];
    const select = elements.find(element => element.id === id);
    select.options = [...block[2].matchAll(/<option\b([^>]*)>([\s\S]*?)<\/option>/g)].map(option => ({
      value: option[1].match(/\bvalue="([^"]*)"/)[1], textContent: option[2].trim(), disabled: /\bdisabled\b/.test(option[1]),
    }));
    select.value = select.options[0].value;
  }
  const document = {
    hidden: false,
    getElementById: id => elements.find(element => element.id === id) || null,
    querySelector: selector => elements.find(element => matches(element, selector)) || null,
    querySelectorAll: selector => elements.filter(element => matches(element, selector)),
    createElement: tag => new Element(tag),
    createEvent: () => ({initEvent(type) { this.type = type; }}),
    addEventListener: (name, callback) => {
      if (!handlers.has(name)) handlers.set(name, []);
      handlers.get(name).push(callback);
    },
  };
  document.body = document.querySelector("body");
  document.documentElement = document.querySelector("html");
  let snapshot = {
    settings: {theme: "dark", dailyLimitMb: 500, dateMode: "recent", dateFrom: "2026-11-01", dateTo: "2026-11-30", treeUri: "content://fixture/music", treeName: "Music"},
    stats: {}, sync: {}, songs: [], history: [], sources: [], folderExamples: {},
    catalogInfo: {query: "", filter: "new", total: 0, returned: 0, truncated: false},
    historyInfo: {query: "", total: 0, returned: 0, truncated: false},
    searchCompletionEvents: [], duplicateReview: null,
    duplicateLog: [], duplicateLogInfo: {query: "", total: 0, returned: 0, truncated: false},
    failureLog: [], failureLogInfo: {query: "", total: 0, returned: 0, truncated: false},
    filteredLog: [], filteredLogInfo: {query: "", total: 0, returned: 0, truncated: false},
  };
  const window = {
    scrollY: 0, innerWidth: 360, innerHeight: 640,
    scrollTo(_x, y) { window.scrollY = y; }, confirm: () => true,
    addEventListener(name, callback) {
      if (!windowHandlers.has(name)) windowHandlers.set(name, []);
      windowHandlers.get(name).push(callback);
    },
    Native: {
      command: (action, payload) => commands.push({action, payload: JSON.parse(payload)}),
      snapshot: () => JSON.stringify(snapshot),
      snapshotWithQueries: (catalogQuery, libraryQuery, catalogFilter) => {
        queries.push([catalogQuery, libraryQuery, catalogFilter]);
        return JSON.stringify({...copy(snapshot),
          catalogInfo: {...snapshot.catalogInfo, query: catalogQuery, filter: catalogFilter},
          historyInfo: {...snapshot.historyInfo, query: libraryQuery},
          ...(queryReply ? queryReply(catalogQuery, libraryQuery, catalogFilter) : {}),
        });
      },
      snapshotWithAllQueries: (catalogQuery, libraryQuery, catalogFilter, logQuery) => {
        queries.push([catalogQuery, libraryQuery, catalogFilter]); journalQueries.push(logQuery);
        return JSON.stringify({...copy(snapshot),
          catalogInfo: {...snapshot.catalogInfo, query: catalogQuery, filter: catalogFilter},
          historyInfo: {...snapshot.historyInfo, query: libraryQuery},
          duplicateLogInfo: {...snapshot.duplicateLogInfo, query: logQuery},
          failureLogInfo: {...snapshot.failureLogInfo, query: logQuery},
          filteredLogInfo: {...snapshot.filteredLogInfo, query: logQuery},
          ...(queryReply ? queryReply(catalogQuery, libraryQuery, catalogFilter, logQuery) : {}),
        });
      },
    },
  };
  if (options.calendar) {
    window.Native.calendarDate = iso => JSON.stringify(options.calendar.calendarDate(iso));
    window.Native.resolveHebrewDate = (year, month, day) => JSON.stringify(options.calendar.resolveHebrewDate(year, month, day));
    snapshot.calendarDefaults = copy(options.calendar.defaults);
  }
  function FixtureRegExp(pattern, flags) {
    if (options.legacyRegex && /\\p\{/.test(pattern)) throw new SyntaxError("Unicode property classes unavailable in this fixture");
    return new RegExp(pattern, flags);
  }
  vm.runInNewContext(textScript, {window}, {filename: "texts.js"});
  vm.runInNewContext(script, {window, document, console, RegExp: FixtureRegExp,
    setTimeout: (fn, delay) => { timers.set(++timerId, {fn, delay}); return timerId; },
    clearTimeout: id => timers.delete(id), setInterval: () => 0,
  }, {filename: "app.js"});
  return {
    element: id => document.getElementById(id), commands, queries, journalQueries,
    theme: () => document.documentElement.getAttribute("data-theme"),
    inputMode: () => document.documentElement.getAttribute("data-input-mode"),
    scroll(y) {
      window.scrollY = y;
      document.documentElement.scrollTop = y; document.body.scrollTop = y;
      document.querySelector(".app-shell").scrollTop = y;
    },
    scrollState: () => [window.scrollY, document.documentElement.scrollTop, document.body.scrollTop, document.querySelector(".app-shell").scrollTop],
    edit(id, value, event = "input") { const element = document.getElementById(id); element.value = value; element.dispatch(event); },
    toggle(id, checked) { const element = document.getElementById(id); element.checked = checked; element.dispatch("change"); },
    click(id) { document.getElementById(id).dispatch("click"); },
    key(id, key, details = {}) { return document.getElementById(id).dispatch("keydown", {key, ...details}); },
    pointer(id, type = "pointerdown") { document.getElementById(id).dispatch(type); },
    focusedId: () => document.activeElement && document.activeElement.id,
    focusedLogRow: () => document.activeElement && document.activeElement.dataset.logRow,
    focusedLogKey: () => document.activeElement && document.activeElement.dataset.logKey,
    back: () => window.onNativeBack(),
    resize(width, height) {
      window.innerWidth = width; window.innerHeight = height;
      for (const handler of windowHandlers.get("resize") || []) handler();
    },
    navigate(tab) { document.querySelector('[data-tab="' + tab + '"]').dispatch("click"); },
    dateMode(mode) { document.querySelector('[data-date-mode="' + mode + '"]').dispatch("click"); },
    songMode(value) { document.querySelector('[data-song-mode="' + value + '"]').dispatch("click"); },
    chooseSong(id, checked = true, scope = "search") {
      const input = elements.find(element => element.dataset[scope + "Select"] === id);
      assert.ok(input, "The rendered " + scope + " row must expose a checkbox for " + id);
      input.checked = checked; input.dispatch("change");
    },
    rowAction(id, action) {
      const button = elements.find(element => element.dataset.songId === id && element.dataset.songAction === action);
      assert.ok(button, "The rendered row must expose action " + action + " for " + id);
      button.dispatch("click");
    },
    logAction(eventId, kind) {
      const button = elements.find(element => element.dataset.logEvent === String(eventId) && element.dataset.logAction === kind);
      assert.ok(button, "The rendered log must expose the expected explicit retry action"); button.dispatch("click");
    },
    openActivityLog() { document.querySelector('[data-tab="journal"]').dispatch("click"); },
    submitSearch(query) {
      document.getElementById("music-search-query").value = query;
      document.getElementById("music-search-form").dispatch("submit");
    },
    nativeMessage(text, error) { window.onNativeMessage(text, error); },
    publish(next) { snapshot = {...snapshot, ...copy(next)}; window.onNativeState(copy(snapshot)); },
    deliver(next) { window.onNativeState(copy(next)); },
    flushSearch() {
      for (const [id, timer] of [...timers]) if (timer.delay === 250) { timers.delete(id); timer.fn(); }
    },
    flushAutoSave() { for (const [id,timer] of [...timers]) if (timer.delay === 650) { timers.delete(id); timer.fn(); } },
    pendingSearches: () => [...timers.values()].filter(timer => timer.delay === 250).length,
    savedPayload: () => commands.filter(command => command.action === "saveSettings").at(-1).payload,
  };
}

test("save acknowledgement retains edits made after Save, including native theme preview", () => {
  const app = application();
  app.edit("dailyLimitMb", "1000"); app.click("save-settings");
  const firstSave = copy(app.savedPayload());
  app.edit("theme", "light", "change");
  const previewsBeforeAck = app.commands.filter(command => command.action === "previewTheme").length;
  app.publish({settings: firstSave});
  assert.equal(app.element("theme").value, "light");
  assert.equal(app.element("dailyLimitMb").value, "1000");
  assert.equal(app.element("save-settings").classList.contains("dirty"), true);
  assert.equal(app.commands.filter(command => command.action === "previewTheme").length, previewsBeforeAck + 1);
  assert.equal(app.commands.at(-1).payload.theme, "light");
  app.click("save-settings"); app.publish({settings: app.savedPayload()});
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  assert.equal(app.element("theme").value, "light");
});

test("ordinary save acknowledgement still clears the unsaved state", () => {
  const app = application();
  app.edit("lookbackDays", "90"); app.click("save-settings");
  app.publish({settings: app.savedPayload()});
  assert.equal(app.element("lookbackDays").value, "90");
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
});

test("automatic updates start disabled and both controls reflect pause and resume", () => {
  const app = application();
  const home = app.element("home-auto-toggle").querySelector("span");
  assert.equal(home.textContent, "הפעלת עדכון אוטומטי");
  assert.equal(app.element("autoEnabled").checked, false);
  app.click("home-auto-toggle");
  assert.deepEqual(app.commands.at(-1), {action: "toggleAutomatic", payload: {enabled: true}});
  app.publish({settings: {autoEnabled: true, autoEverEnabled: true, treeUri: "content://fixture/music"}});
  assert.equal(home.textContent, "השהיית עדכון אוטומטי");
  assert.equal(app.element("autoEnabled").checked, true);
  app.navigate("settings");
  app.toggle("autoEnabled", false);
  assert.deepEqual(app.commands.at(-1), {action: "toggleAutomatic", payload: {enabled: false}});
  app.publish({settings: {autoEnabled: false, autoEverEnabled: true, treeUri: "content://fixture/music"}});
  assert.equal(home.textContent, "חידוש עדכון אוטומטי");
  assert.equal(app.element("autoEnabled").checked, false);
});

test("the date and day inputs save one start date and reject unfinished edits", () => {
  const app = application();
  app.edit("lookbackDays", ""); app.dateMode("range");
  app.edit("dateFrom", "2026-01-01"); app.edit("dateTo", "2026-01-31");
  app.click("save-settings");
  const saved = app.savedPayload();
  assert.equal(saved.dateMode, "range");
  assert.ok(Number(app.element("lookbackDays").value) > 0);
  assert.equal(saved.dateFrom, "2026-01-01");
  assert.equal(saved.dateTo, "2026-01-31");
  app.publish({settings: saved});
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  const saves = app.commands.filter(command => command.action === "saveSettings").length;
  app.edit("lookbackDays", ""); app.click("save-settings");
  assert.equal(app.commands.filter(command => command.action === "saveSettings").length, saves);
  app.edit("lookbackDays", "7");
  const start = app.element("dateFrom").value;
  assert.match(start, /^\d{4}-\d{2}-\d{2}$/);
  app.edit("dateFrom", start);
  assert.equal(app.element("lookbackDays").value, "7");
  app.click("save-settings");
  assert.equal(app.savedPayload().dateMode, "range");
  assert.equal(app.savedPayload().dateFrom, start);
});

test("native unavailable reason blocks retry, while saved and manually selected dates remain usable", () => {
  const app = application();
  app.publish({searchInfo: searchInfo(), searchSongs: [
    {id: "blocked", title: "Blocked", source: "drive", status: "error", downloadBlockedReason: "המקור כבוי"},
    {id: "manual", title: "Manual", source: "nigun", date: 1, status: "excluded"},
    {id: "saved", title: "Saved", status: "downloaded", localUri: "content://fixture/song", downloadBlockedReason: "הקובץ כבר נשמר"},
  ]});
  const rendered = app.element("music-search-list").innerHTML;
  assert.match(rendered, /המקור כבוי/);
  assert.doesNotMatch(rendered, /data-song-id="blocked"/);
  assert.match(rendered, /data-song-action="downloadSearch" data-song-id="manual"/);
  assert.match(rendered, /data-song-action="openFile" data-song-id="saved"/);
});


test("library navigation queries only its active scope and discloses the native cap", () => {
  const app = application((catalogQuery, libraryQuery) => libraryQuery === "older" ? {
    history: Array.from({length: 1500}, (_, i) => ({id: "older-" + i, title: "older " + i, status: "downloaded", localUri: "content://fixture/older/" + i})),
    historyInfo: {query: libraryQuery, total: 2001, returned: 1500, truncated: true},
  } : {});
  app.edit("library-search", "older");
  app.navigate("library");
  assert.deepEqual(app.queries.at(-1), ["", "older", "new"]);
  const note = app.element("library-search-note");
  assert.equal(note.hidden, false);
  assert.match(note.textContent, /1,500 מתוך 2,001/);
});

test("library query clamp agrees with the native bridge and clearing reloads all library rows", () => {
  const app = application();
  app.navigate("library");
  app.edit("library-search", "x".repeat(300)); app.flushSearch();
  assert.equal(app.queries.at(-1)[1].length, 256);
  assert.equal(app.pendingSearches(), 0);
  app.edit("library-search", ""); app.flushSearch();
  assert.deepEqual(app.queries.at(-1), ["", "", "new"]);
});

function catalogInfo(total, extra = {}) {
  return {
    query: "", filter: "new", total, returned: total, truncated: false,
    matchingCount: total, totalAvailable: total, eligibleCount: total,
    undatedCount: 0, includedUndatedCount: 0, outsideRangeCount: 0, includeUndated: false,
    rangeStart: Date.UTC(2026, 10, 1), rangeEnd: Date.UTC(2026, 11, 1) - 1,
    byStatus: {all: total, new: total, downloaded: 0}, ...extra,
  };
}

test("saving30 days to1 day updates the range count and an older publication cannot revert it", () => {
  const app = application();
  const earlier = {
    snapshotSequence: 10,
    settings: {lookbackDays: 30, treeUri: "content://fixture/music"},
    songs: [{id: "older", title: "Earlier", status: "new"}, {id: "today", title: "Today", status: "new"}],
    catalogInfo: catalogInfo(2, {filter: "new"}),
  };
  app.publish(earlier);
  assert.equal(app.element("catalog-count").textContent, "2 שירים");
  assert.match(app.element("catalog-list").innerHTML, /Earlier/);
  app.edit("lookbackDays", "1"); app.click("save-settings");
  app.publish({stats: {todayBytes: 512}});
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Earlier|Today/,
    "Rows for the previous saved range must disappear while the new settings are awaiting acknowledgement");
  app.publish({
    snapshotSequence: 11, settings: app.savedPayload(),
    songs: [{id: "today", title: "Today", status: "new"}],
    catalogInfo: catalogInfo(1, {filter: "all", rangeStart: Date.UTC(2026, 10, 30), totalAvailable: 2, outsideRangeCount: 1}),
  });
  assert.equal(app.element("catalog-count").textContent, "מעדכן את הנתונים…");
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Earlier|Today/,
    "A save acknowledgement with the default all-status page must wait for the correct pending page without reviving the old range");
  assert.match(app.element("catalog-list").innerHTML, /מעדכן את רשימת השירים/);
  assert.equal(app.pendingSearches(), 1);
  app.publish({
    snapshotSequence: 12, settings: app.savedPayload(),
    songs: [{id: "today", title: "Today", status: "new"}],
    catalogInfo: catalogInfo(1, {filter: "new", rangeStart: Date.UTC(2026, 10, 30), totalAvailable: 2, outsideRangeCount: 1}),
  });
  assert.equal(app.element("catalog-count").textContent, "1 שיר");
  assert.match(app.element("catalog-list").innerHTML, /Today/);
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Earlier/);
  const currentRange = app.element("catalog-range-note").textContent;
  app.deliver(earlier);
  assert.equal(app.element("lookbackDays").value, "1");
  assert.equal(app.element("catalog-count").textContent, "1 שיר");
  assert.equal(app.element("catalog-range-note").textContent, currentRange);
  assert.match(app.element("catalog-list").innerHTML, /Today/);
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Earlier/);
});

test("Home displays the paginated pending status view while Library retains saved files and Search retains selection", () => {
  const app = application();
  const rows = Array.from({length: 85}, (_, index) => selectable("update-" + index));
  rows[0] = selectable("escaped", {title: "<Update title>", artist: "Artist & name"});
  rows[1].status = "queued";
  rows[2].status = "deferred_quota"; rows[3].status = "downloading";
  rows[4].status = "error"; rows[4].error = "Source unavailable";
  const saved = selectable("saved-library", {title: "Saved library item", status: "downloaded", localUri: "content://fixture/saved"});
  app.publish({songs: rows, catalogInfo: catalogInfo(120, {filter: "new", returned: rows.length, truncated: true,
    matchingCount: 300, byStatus: {all: 300, new: 120, downloaded: 180}}), history: [saved],
    historyInfo: {query: "", total: 1, returned: 1, truncated: false}});
  const renderedCount = () => (app.element("catalog-list").innerHTML.match(/<article class="song-row catalog-row/g) || []).length;
  assert.equal(app.element("catalog-count").textContent, "120 שירים");
  assert.equal(renderedCount(), 40); assert.equal(app.element("catalog-more").hidden, false);
  let content = app.element("catalog-list").innerHTML;
  assert.match(content, /&lt;Update title&gt;/); assert.match(content, /Artist &amp; name/);
  assert.match(content, /ממתין להורדה/); assert.match(content, /ממתין לחידוש המכסה/);
  assert.match(content, /ההורדה מתבצעת/); assert.match(content, /Source unavailable/);
  assert.doesNotMatch(content, /Saved library item|<input|<button|data-song-action|data-search-select|data-catalog-select/);
  assert.match(app.element("catalog-list-note").textContent, /85 מתוך 120/);
  assert.equal(app.element("catalog-list-note").hidden, false);
  app.click("catalog-more"); assert.equal(renderedCount(), 80);
  app.click("catalog-more"); assert.equal(renderedCount(), 85); assert.equal(app.element("catalog-more").hidden, true);
  app.navigate("library");
  assert.match(app.element("library-list").innerHTML, /Saved library item/);
  app.rowAction("saved-library", "openFile");
  assert.deepEqual(app.commands.at(-1), {action: "openFile", payload: {id: "saved-library"}});
  showSearch(app, [selectable("manual-only")]); app.chooseSong("manual-only");
  app.navigate("home"); content = app.element("catalog-list").innerHTML;
  assert.equal(renderedCount(), 85); assert.match(content, /&lt;Update title&gt;/);
  assert.doesNotMatch(content, /manual-only|<input|<button|data-song-action/);
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  assert.equal(batchCommands(app).length, 0);
  app.publish({songs: [], catalogInfo: catalogInfo(0, {filter: "new"})});
  assert.match(app.element("catalog-list").innerHTML, /אין כרגע שירים שממתינים להורדה/);
  assert.equal(app.element("catalog-more").hidden, true);
  assert.equal(app.element("catalog-list-note").hidden, true);
});

test("Home requests only pending rows before the cap and never displays completed or blocked rows", () => {
  const saved = selectable("saved-before-cap", {title: "Saved before cap", status:"downloaded", localUri:"content://fixture/saved"});
  const blocked = selectable("blocked-before-cap", {title:"Blocked before cap", status:"error", technicalFailures:3, autoBlocked:true});
  let waiting = [selectable("waiting-after-cap", {title:"Waiting after cap"}), selectable("quota-after-cap", {title:"Quota after cap", status:"deferred_quota"})];
  let total = 1003;
  const app = application((_query, libraryQuery, filter) => ({
    songs: filter === "new" ? waiting : [saved,blocked],
    catalogInfo: catalogInfo(total, {filter, returned:waiting.length, truncated:true, matchingCount:3000, byStatus:{all:3000,new:total,downloaded:1996}}),
    history:[saved], historyInfo:{query:libraryQuery,total:1,returned:1,truncated:false},
  }));
  assert.deepEqual(app.queries.at(-1), ["","","new"]);
  assert.equal(app.element("catalog-count").textContent, "1,003 שירים");
  assert.match(app.element("catalog-list").innerHTML, /Waiting after cap.*Quota after cap/);
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Saved before cap|Blocked before cap/);
  const prior = app.element("catalog-list").innerHTML;
  app.deliver({songs:[saved,blocked],catalogInfo:catalogInfo(3000,{filter:"all"}),sync:{running:true,phase:"downloading"}});
  assert.equal(app.element("catalog-list").innerHTML, prior);
  waiting = waiting.slice(1); total--; app.flushSearch();
  assert.equal(app.element("catalog-count").textContent, "1,002 שירים");
  app.navigate("library"); app.edit("library-search","saved"); app.flushSearch();
  assert.match(app.element("library-list").innerHTML, /Saved before cap/);
  app.navigate("home");
  assert.deepEqual(app.queries.at(-1), ["","","new"]);
  assert.match(app.element("catalog-list").innerHTML, /Quota after cap/);
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /Saved before cap|Blocked before cap/);
});

test("unknown dates are excluded from range/source counts until explicitly included", () => {
  const app = application();
  app.publish({
    catalogInfo: catalogInfo(3, {totalAvailable: 2676, undatedCount: 2673}),
    sources: [{id: "news", status: "ok", message: "2676 שירים במקור", count: 2676,
      totalAvailable: 2676, matchingCount: 3, eligibleCount: 3, undatedCount: 2673}],
  });
  assert.equal(app.element("catalog-count").textContent, "3 שירים");
  assert.match(app.element("catalog-undated-note").textContent, /2,673.*לא נכללים/);
  assert.match(app.element("source-counts-news").textContent, /^3 שירים בטווח שנבחר/);
  assert.doesNotMatch(app.element("source-counts-news").textContent, /2,676|2676/);
  app.publish({
    settings: {includeUndated: true},
    catalogInfo: catalogInfo(2676, {totalAvailable: 2676, undatedCount: 2673, includedUndatedCount: 2673, includeUndated: true}),
    sources: [{id: "news", status: "ok", totalAvailable: 2676, matchingCount: 2676, eligibleCount: 2676, undatedCount: 2673}],
  });
  assert.equal(app.element("catalog-count").textContent, "2,676 שירים");
  assert.match(app.element("catalog-undated-note").textContent, /2,673.*ללא תאריך.*אי אפשר לדעת/);
  assert.match(app.element("source-counts-news").textContent, /כולל 2,673 שירים ללא תאריך/);
});


test("ShirBot archive month is visible without inventing a publication day", () => {
  const app = application();
  const song = selectable("archive-song", {source: "bot", title: "Monthly source track", date: 1794261600000,
    dateEnd: 1796853599999, dateKind: "archive-month", archiveMonthId: "5787-2", archiveMonthLabel: "כסלו תשפ״ז"});
  app.publish({songs: [song], catalogInfo: catalogInfo(1), searchSongs: [song], searchInfo: searchInfo()});
  assert.match(app.element("catalog-list").innerHTML, /חודש הארכיון: כסלו תשפ״ז/);
  assert.match(app.element("music-search-list").innerHTML, /חודש הארכיון: כסלו תשפ״ז/);
  assert.doesNotMatch(app.element("catalog-list").innerHTML, /תוספת שזוהתה/);
  const newlyObserved = {...song, observedNew: true, firstSeenAt: 1796036400000};
  app.publish({songs: [newlyObserved], catalogInfo: catalogInfo(1)});
  assert.match(app.element("catalog-list").innerHTML, /חודש הארכיון: כסלו תשפ״ז.*תוספת שזוהתה/);
});

test("undated toggle does not claim legacy ShirBot catalog is included", () => {
  const app = application();
  app.publish({settings: {includeUndated: true},
    catalogInfo: catalogInfo(2, {totalAvailable: 2675, undatedCount: 2673, includedUndatedCount: 0, includeUndated: true}),
    sources: [{id: "bot", status: "ok", totalAvailable: 2675, matchingCount: 2, eligibleCount: 2,
      undatedCount: 2673, includedUndatedCount: 0}]});
  assert.equal(app.element("catalog-count").textContent, "2 שירים");
  assert.match(app.element("source-counts-bot").textContent, /מחודשי הארכיון שבטווח/);
  assert.match(app.element("source-counts-bot").textContent, /רשומות ישנות שטרם שויכו לחודש/);
  assert.doesNotMatch(app.element("source-counts-bot").textContent, /ללא תאריך/);
  assert.doesNotMatch(app.element("source-counts-bot").textContent, /כולל 2,673/);
  assert.equal(app.element("catalog-undated-note").hidden, true);
});

test("duplicate prevention combines methods and exposes a preference rather than a method switch", () => {
  const app = application();
  assert.equal(app.element("duplicate-caption"), null);
  assert.equal(app.element("duplicateMode"), null);
  app.edit("duplicatePriority", "size", "change"); app.click("save-settings");
  assert.equal(app.savedPayload().duplicateMode, "smart");
  assert.equal(app.savedPayload().duplicatePriority, "size");
  app.publish({settings: app.savedPayload()});
  assert.equal(app.element("duplicatePriority").value, "size");
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
});

test("every provider has a visible source label independent of the artist name", () => {
  const app = application();
  const labels = {nigun: "שיר חדש", news: "חדשות המוזיקה", bot: "שיר בוט", shmil: "מיוזיק שמיל", drive: "Google Drive", local: "קיים בספרייה"};
  app.publish({searchInfo: searchInfo(), searchSongs: Object.keys(labels).map(source => ({
    id: "provider-" + source, source, title: "Track", artist: "Artist", status: "new",
  }))});
  const rows = app.element("music-search-list").innerHTML.split("</article>").filter(Boolean);
  assert.equal(rows.length, 6);
  Object.values(labels).forEach((label, i) => {
    assert.ok(rows[i].includes('class="song-source"'));
    assert.ok(rows[i].includes("<bdi>" + label + "</bdi>"));
    assert.match(rows[i], /class="song-subtitle" dir="rtl">Artist<\/p>/);
  });
});

test("the header, footer and launcher preserve the original packaged bitmap artwork", () => {
  assert.equal((html.match(/<img\b[^>]*src="brand-logo\.png"/g) || []).length, 2);
  assert.doesNotMatch(html, /id="i-logo"|href="#i-logo"|<img\b[^>]*src="https?:/);
  assert.match(html, /class="brand-hebrew">מעדכן<\/span>/);
  assert.match(html, /class="brand-latin" dir="ltr">music<\/bdi>/);
  const resources = path.join(assets, "../res");
  const approved = fs.readFileSync(path.join(resources, "mipmap-xxxhdpi/ic_launcher.png"));
  for (const filename of [path.join(assets,"brand-logo.png"),path.join(resources,"drawable-nodpi/brand_icon.png")])
    assert.deepEqual(fs.readFileSync(filename), approved);
  for (const name of ["drawable/ic_launcher.xml"]) {
    const drawable = fs.readFileSync(path.join(resources, name), "utf8");
    assert.match(drawable, /<bitmap\b[^>]*android:src="@drawable\/brand_icon"/);
    assert.doesNotMatch(drawable, /<vector\b|https?:\/\/(?!schemas\.android\.com)/);
  }
  // Scale the original bitmap using Android resource layout, not a regenerated bitmap.
  const foreground = fs.readFileSync(path.join(resources,"drawable/launcher_foreground.xml"),"utf8");
  assert.match(foreground, /android:drawable="@drawable\/brand_icon"/);
  assert.match(foreground, /android:inset="10%"/);
  assert.equal(fs.existsSync(path.join(resources,"drawable-nodpi/launcher_foreground.png")),false);
  assert.equal(fs.existsSync(path.join(resources, "mipmap-anydpi/ic_launcher.xml")), false);
  for (const [density, size] of [["mdpi", 48], ["hdpi", 72], ["xhdpi", 96], ["xxhdpi", 144], ["xxxhdpi", 192]]) {
    const png = fs.readFileSync(path.join(resources, "mipmap-" + density, "ic_launcher.png"));
    assert.equal(png.subarray(0, 8).toString("hex"), "89504e470d0a1a0a");
    assert.deepEqual([png.readUInt32BE(16), png.readUInt32BE(20)], [size, size]);
  }
  const adaptive = fs.readFileSync(path.join(resources, "mipmap-anydpi-v26/ic_launcher.xml"), "utf8");
  assert.match(adaptive, /<foreground android:drawable="@drawable\/launcher_foreground"/);
  assert.match(adaptive, /<background android:drawable="@drawable\/launcher_background"/);
  assert.match(fs.readFileSync(path.join(resources, "drawable/launcher_background.xml"), "utf8"), /android:color="#050925"/);
  assert.equal(fs.existsSync(path.join(resources, "mipmap-anydpi-v33/ic_launcher.xml")), false);
  const activity = fs.readFileSync(path.join(assets, "../java/com/musicupdater/app/MainActivity.java"), "utf8");
  assert.ok(activity.includes('"fonts/GveretLevin-Regular.ttf"'));
  assert.match(activity, /ASSETS\s*=.*"brand-logo\.png"/);
  assert.match(activity, /name\.endsWith\("\.png"\)\s*\?\s*"image\/png"/);
});

test("approved local wordmark is used twice and fails closed to original branding", () => {
  const wordmark = fs.readFileSync(path.join(assets, "brand-wordmark.webp"));
  assert.equal(crypto.createHash("sha256").update(wordmark).digest("hex"),
    "e1f567c367b8dee5418d7adaff0984d9db3e98be0917b1454c002a86e4cce82a");
  assert.equal((html.match(/<img\b[^>]*src="brand-wordmark\.webp"/g) || []).length, 4);
  assert.doesNotMatch(html, /brand-wordmark-spaced\.webp/);
  const activity = fs.readFileSync(path.join(assets, "../java/com/musicupdater/app/MainActivity.java"), "utf8");
  assert.match(activity, /ASSETS\s*=.*"brand-wordmark\.webp"/);
  assert.match(activity, /name\.endsWith\("\.webp"\)\s*\?\s*"image\/webp"/);
  const app = application();
  for (const id of ["home-brand-banner", "settings-brand-banner"]) {
    const banner = app.element(id);
    const parent = banner.parentNode;
    const word = banner.querySelector(".brand-word-image");
    const logo = banner.querySelector(".brand-logo-image");
    assert.equal(parent.classList.contains("brand-art-ready"), false);
    word.naturalWidth=420;word.naturalHeight=141;word.dispatch("load");
    assert.equal(parent.classList.contains("brand-art-ready"), false);
    logo.naturalWidth=420;logo.naturalHeight=141;logo.dispatch("load");
    assert.equal(parent.classList.contains("brand-art-ready"), true);
    logo.naturalWidth=1;logo.naturalHeight=1;logo.dispatch("load");
    assert.equal(parent.classList.contains("brand-art-ready"), false);
    logo.naturalWidth=420;logo.naturalHeight=141;logo.dispatch("load");
    word.dispatch("error");
    assert.equal(parent.classList.contains("brand-art-ready"), false);
  }
});

const firstDriveUrl = "https://drive.google.com/drive/folders/first-folder-123";
const secondDriveUrl = "https://drive.google.com/drive/folders/second-folder-456";

test("legacy Drive settings become one editable source while an explicit empty list stays empty", () => {
  const app = application();
  app.publish({settings: {driveEnabled: true, driveFolderUrl: firstDriveUrl}});
  assert.equal(app.element("drive-source-url-0").value, firstDriveUrl);
  assert.equal(app.element("drive-source-enabled-0").checked, true);
  assert.equal(app.element("driveAlbums").checked, true);
  app.edit("drive-source-name-0", "תיקיית האלבומים"); app.click("save-sources");
  const saved = app.savedPayload();
  assert.deepEqual(saved.driveSources.map(({url, name, enabled}) => ({url, name, enabled})), [
    {url: firstDriveUrl, name: "תיקיית האלבומים", enabled: true},
  ]);
  app.publish({settings: {...saved, driveSources: saved.driveSources.map(row => ({...row, id: "native-folder-id"}))}});
  assert.equal(app.element("save-sources").classList.contains("dirty"), false);
  app.publish({settings: {driveFolderUrl: firstDriveUrl, driveSources: [], driveEnabled: false}});
  assert.equal(app.element("drive-source-url-0"), null);
  assert.equal(app.element("drive-sources-empty").hidden, false);
});

test("multiple Drive sources retain disabled rows and edits newer than a normalized save acknowledgement", () => {
  const app = application();
  app.toggle("driveEnabled", true);
  app.click("add-drive-source"); app.edit("drive-source-url-0", " " + firstDriveUrl + " ");
  app.edit("drive-source-name-0", " אלבומים ");
  app.click("add-drive-source"); app.edit("drive-source-url-1", secondDriveUrl);
  app.edit("drive-source-name-1", "סינגלים"); app.toggle("drive-source-enabled-1", false);
  app.toggle("driveAlbums", false); app.toggle("driveRecursive", true);
  app.edit("driveApiKey", "global-fixture-key"); app.click("save-sources");
  const saved = copy(app.savedPayload());
  assert.equal(saved.driveSources.length, 2);
  assert.equal(saved.driveSources[0].name, "אלבומים");
  assert.equal(saved.driveSources[0].url, firstDriveUrl);
  assert.equal(saved.driveSources[1].enabled, false);
  assert.equal(saved.driveApiKey, "global-fixture-key");
  assert.equal(saved.driveAlbums, false); assert.equal(saved.driveRecursive, true);
  app.edit("drive-source-name-1", "שם שנערך אחרי השמירה");
  app.publish({settings: {...saved, driveSources: saved.driveSources.map((row, i) => ({...row, id: "derived-" + i}))}});
  assert.equal(app.element("drive-source-name-1").value, "שם שנערך אחרי השמירה");
  assert.equal(app.element("drive-source-enabled-1").checked, false);
  assert.equal(app.element("save-sources").classList.contains("dirty"), true);
  app.click("save-sources");
  const secondSave = copy(app.savedPayload());
  app.publish({settings: {...secondSave, driveSources: secondSave.driveSources.map((row, i) => ({...row, id: "derived-" + i}))}});
  assert.equal(app.element("save-sources").classList.contains("dirty"), false);
  const existingInput = app.element("drive-source-url-1");
  app.publish({stats: {downloadedCount: 5}});
  assert.equal(app.element("drive-source-url-1"), existingInput, "An unchanged poll must keep the same editing controls");
});

test("removing Drive folders preserves the remaining row and clearing all cannot resurrect the legacy URL", () => {
  const app = application();
  app.publish({settings: {driveEnabled: true, driveFolderUrl: firstDriveUrl, driveSources: [
    {id: "first", url: firstDriveUrl, name: "ראשונה", enabled: true},
    {id: "second", url: secondDriveUrl, name: "שנייה", enabled: false},
  ]}});
  app.click("drive-source-remove-0");
  assert.equal(app.element("drive-source-name-0").value, "שנייה");
  assert.equal(app.element("drive-source-enabled-0").checked, false);
  assert.equal(app.element("drive-source-url-1"), null);
  app.click("save-sources");
  assert.equal(app.savedPayload().driveSources.length, 1);
  assert.equal(app.savedPayload().driveFolderUrl, secondDriveUrl);
  app.publish({settings: app.savedPayload()});
  app.click("drive-source-remove-0"); app.click("save-sources");
  assert.deepEqual(app.savedPayload().driveSources, []);
  assert.equal(app.savedPayload().driveFolderUrl, "");
  assert.equal(app.savedPayload().driveEnabled, false);
  app.publish({settings: app.savedPayload()});
  assert.equal(app.element("save-sources").classList.contains("dirty"), false);
  assert.equal(app.element("drive-source-url-0"), null);
});

test("Drive folder health uses scoped counts and songs show an escaped friendly source name", () => {
  const app = application();
  app.publish({settings: {driveEnabled: true, includeUndated: false, driveSources: [
    {id: "first", url: firstDriveUrl, name: "האלבומים שלי", enabled: true},
    {id: "second", url: secondDriveUrl, name: "תיקייה שנייה", enabled: true},
  ]}, sources: [{id: "drive", status: "partial", folders: [
    {id: "first", label: "האלבומים שלי", status: "ok", count: 2676, matchingCount: 2, eligibleCount: 1, undatedCount: 7},
    {id: "second", label: "תיקייה שנייה", status: "error", message: "צריך לבדוק את הרשאת השיתוף", matchingCount: 0, eligibleCount: 0, undatedCount: 0},
  ]}], searchInfo: searchInfo(), searchSongs: [
    {id: "from-first", title: "Track", source: "drive", driveSourceId: "first", driveSourceName: "האלבומים <שלי>", status: "new"},
    {id: "without-name", title: "Another", source: "drive", status: "new"},
  ]});
  assert.equal(app.element("drive-source-status-0").textContent, "התיקייה זמינה.");
  assert.match(app.element("drive-source-counts-0").textContent, /^2 שירים בטווח שנבחר.*1 שעדיין לא נשמר/);
  assert.match(app.element("drive-source-counts-0").textContent, /7 שירים ללא תאריך לא נכללים/);
  assert.doesNotMatch(app.element("drive-source-counts-0").textContent, /2676|2,676/);
  assert.match(app.element("drive-source-status-1").textContent, /הרשאת השיתוף/);
  const rendered = app.element("music-search-list").innerHTML;
  assert.match(rendered, /Google Drive · האלבומים &lt;שלי&gt;/);
  assert.match(rendered, /<bdi>Google Drive<\/bdi>/);
  app.edit("drive-source-url-0", "https://drive.google.com/drive/folders/replacement-789");
  assert.equal(app.element("drive-source-counts-0").hidden, true);
  assert.match(app.element("drive-source-status-0").textContent, /אחרי שמירת המקורות/);
});

test("the Drive editor enforces20 folders and refuses to silently save an unfinished empty link", () => {
  const app = application();
  app.click("add-drive-source"); app.click("save-sources");
  assert.equal(app.commands.filter(command => command.action === "saveSettings").length, 0);
  assert.equal(app.element("drive-source-url-0").value, "");
  for (let i = 1; i < 20; i++) app.click("add-drive-source");
  assert.equal(app.element("add-drive-source").disabled, true);
  assert.notEqual(app.element("drive-source-url-19"), null);
  app.click("add-drive-source");
  assert.equal(app.element("drive-source-url-20"), null);
  app.click("drive-source-remove-19");
  assert.equal(app.element("add-drive-source").disabled, false);
  assert.equal(app.element("drive-source-url-19"), null);
});

test("the themed in-page menu commits real select values and immediately previews the native theme", () => {
  const app = application();
  assert.deepEqual(app.element("theme").options.map(option => option.value), ["dark", "dim", "light"]);
  assert.equal(app.element("theme").hidden, true);
  assert.equal(app.element("theme").getAttribute("aria-hidden"), "true");
  assert.equal(app.element("theme-trigger").getAttribute("role"), "combobox");
  assert.equal(app.element("theme-trigger").getAttribute("aria-controls"), "theme-menu");
  assert.equal(app.element("theme-menu").getAttribute("role"), "listbox");
  app.click("theme-trigger");
  assert.equal(app.element("theme-menu").hidden, false);
  assert.equal(app.element("theme-trigger").getAttribute("aria-expanded"), "true");
  assert.equal(app.element("theme-option-0").getAttribute("aria-selected"), "true");
  ["כהה", "אפור כהה", "בהירה"].forEach((label, index) => {
    assert.equal(app.element("theme-option-" + index).getAttribute("aria-label"), label, "CSS selection checkmarks must not enter the accessible option name");
  });
  app.click("theme-option-2");
  assert.equal(app.element("theme").value, "light");
  assert.equal(app.element("theme-value").textContent, "בהירה");
  assert.equal(app.element("theme-option-2").getAttribute("aria-label"), "בהירה");
  assert.equal(app.element("theme-option-2").getAttribute("aria-selected"), "true");
  assert.equal(app.element("theme-menu").hidden, true);
  assert.equal(app.focusedId(), "theme-trigger");
  assert.equal(app.commands.at(-1).action, "previewTheme");
  assert.equal(app.commands.at(-1).payload.theme, "light");
  app.click("save-settings");
  assert.equal(app.savedPayload().theme, "light");
  app.publish({settings: app.savedPayload()});
  assert.equal(app.element("theme-value").textContent, "בהירה");
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
});

test("independent display preferences hydrate and save without changing update settings", () => {
  const app = application();
  app.publish({settings:{textScale:"110",displayScale:"90",listDensity:"compact"}});
  assert.equal(app.element("textScale").value,"110");
  assert.equal(app.element("displayScale").value,"90");
  assert.equal(app.element("listDensity").value,"compact");
  app.edit("textScale","120","change");
  app.edit("displayScale","110","change");
  app.edit("listDensity","spacious","change");
  app.click("save-settings");
  const saved=app.savedPayload();
  assert.equal(saved.textScale,"120");assert.equal(saved.displayScale,"110");assert.equal(saved.listDensity,"spacious");
});

test("the intermediate theme restores from native state and preserves a newer unsaved appearance change", () => {
  const app = application();
  app.publish({settings: {theme: "dim"}});
  assert.equal(app.theme(), "dim");
  assert.equal(app.element("theme-value").textContent, "אפור כהה");
  assert.equal(app.commands.at(-1).payload.theme, "dim");
  app.click("theme-trigger"); app.key("theme-trigger", "Home"); app.key("theme-trigger", "Enter");
  app.click("save-settings");
  const saved = app.savedPayload();
  app.click("theme-trigger"); app.key("theme-trigger", "ArrowDown"); app.key("theme-trigger", "Enter");
  assert.equal(app.element("theme").value, "dim");
  app.publish({settings: saved});
  assert.equal(app.theme(), "dim");
  assert.equal(app.element("theme-value").textContent, "אפור כהה");
  assert.equal(app.element("save-settings").classList.contains("dirty"), true);
  app.click("save-settings"); app.publish({settings: app.savedPayload()});
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  assert.equal(app.savedPayload().theme, "dim");
});

test("pointer and touch activations avoid a keyboard outline while keyboard navigation restores it", () => {
  const app = application();
  assert.equal(app.inputMode(), "pointer");
  app.click("theme-trigger");
  assert.equal(app.inputMode(), "pointer", "UI Automation invoke alone should keep the pointer default");
  app.key("theme-trigger", "ArrowDown");
  assert.equal(app.inputMode(), "keyboard");
  app.key("theme-trigger", "Escape");
  assert.equal(app.focusedId(), "theme-trigger");
  assert.equal(app.inputMode(), "keyboard");
  for (const event of ["pointerdown", "mousedown", "touchstart"]) {
    app.pointer("theme-trigger", event);
    assert.equal(app.inputMode(), "pointer");
    app.key("theme-trigger", "Tab");
    assert.equal(app.inputMode(), "keyboard");
  }
});

test("every screen navigation starts at the top while same-screen polls, appearance previews and saves preserve scroll", () => {
  const app = application();
  app.navigate("settings"); app.scroll(580);
  app.element("screen-settings").scrollTop = 580;
  app.navigate("home");
  assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  app.scroll(330); app.navigate("settings");
  assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  assert.equal(app.element("screen-settings").scrollTop, 0);
  app.scroll(260);
  app.publish({stats: {todayBytes: 1024}});
  assert.deepEqual(app.scrollState(), [260, 260, 260, 260]);
  app.edit("theme", "dim", "change");
  assert.deepEqual(app.scrollState(), [260, 260, 260, 260]);
  app.click("save-settings"); app.publish({settings: app.savedPayload()});
  assert.deepEqual(app.scrollState(), [260, 260, 260, 260]);
  assert.equal(app.back(), true);
  assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  app.navigate("library"); app.scroll(190); app.edit("library-search", "song"); app.flushSearch();
  assert.deepEqual(app.scrollState(), [190, 190, 190, 190]);
});

test("menu keyboard navigation commits on Enter and cancels on Escape, Tab, outside click or native Back", () => {
  const app = application();
  app.publish({folderExamples: {hebrew: "כסלו תשפ״ז", gregorian: "11-2026", none: ""}});
  app.key("folderMode-trigger", " "); app.key("folderMode-trigger", "End");
  assert.equal(app.element("folderMode-trigger").getAttribute("aria-activedescendant"), "folderMode-option-2");
  app.key("folderMode-trigger", "ArrowUp"); app.key("folderMode-trigger", "Enter");
  assert.equal(app.element("folderMode").value, "hebrew");
  assert.equal(app.element("folderMode-value").textContent, "חודשים עבריים");
  assert.match(app.element("folder-example").querySelector("span").textContent, /כסלו תשפ״ז/);
  app.click("folderMode-trigger"); app.key("folderMode-trigger", "Home"); app.key("folderMode-trigger", "Escape");
  assert.equal(app.element("folderMode").value, "hebrew");
  assert.equal(app.element("folderMode-menu").hidden, true);
  assert.equal(app.focusedId(), "folderMode-trigger");
  app.click("folderMode-trigger");
  assert.equal(app.key("folderMode-trigger", "Tab").defaultPrevented, false);
  assert.equal(app.element("folderMode-menu").hidden, true);
  app.click("folderMode-trigger"); app.click("dailyLimitMb");
  assert.equal(app.element("folderMode-menu").hidden, true);
  app.click("folderMode-trigger");
  assert.equal(app.back(), true);
  assert.equal(app.element("folderMode-menu").hidden, true);
  app.click("duplicatePriority-trigger"); app.key("duplicatePriority-trigger", "End"); app.key("duplicatePriority-trigger", "Enter");
  app.click("save-settings");
  assert.equal(app.savedPayload().folderMode, "hebrew");
  assert.equal(app.savedPayload().duplicatePriority, "size");
});

test("an unchanged native poll preserves the highlighted menu option and only one menu can remain open", () => {
  const app = application();
  app.click("theme-trigger"); app.key("theme-trigger", "ArrowDown");
  const before = app.element("theme-trigger").getAttribute("aria-activedescendant");
  assert.equal(before, "theme-option-1");
  app.publish({stats: {todayBytes: 512}});
  assert.equal(app.element("theme-trigger").getAttribute("aria-activedescendant"), before);
  assert.equal(app.element("theme").value, "dark");
  app.click("duplicatePriority-trigger");
  assert.equal(app.element("theme-menu").hidden, true);
  assert.equal(app.element("duplicatePriority-menu").hidden, false);
  app.navigate("sources");
  assert.equal(app.element("duplicatePriority-menu").hidden, true);
});

test("menu positioning stays inside narrow and wide viewports and moves upward near the bottom", () => {
  const app = application();
  for (const width of [320, 360, 412, 800, 1280]) {
    app.resize(width, 600);
    app.element("folderMode-trigger").bounds = {left: 22, right: width - 22, top: 410, bottom: 458, width: width - 44, height: 48};
    app.click("folderMode-trigger");
    const menu = app.element("folderMode-menu");
    const left = parseFloat(menu.style.left), renderedWidth = parseFloat(menu.style.width), top = parseFloat(menu.style.top);
    assert.ok(left >= 12 && left + renderedWidth <= width - 12);
    assert.ok(top >= 12 && top < 410, "The menu should open above the lower control");
    assert.ok(parseFloat(menu.style.maxHeight) <= 360);
    app.key("folderMode-trigger", "Escape");
  }
});

test("repaired stored settings display their notice without making it editable and mobile data is allowed by default", () => {
  const app = application();
  assert.equal(app.element("wifiOnly").checked, false);
  const repairWarning = "הוסרו קישורי Drive לא תקינים. צריך לבדוק את המקורות ולשמור.";
  app.publish({settings: {repairWarning, driveSources: []}});
  assert.equal(app.element("settings-repair-notice").hidden, false);
  assert.equal(app.element("settings-repair-message").textContent, repairWarning);
  app.click("save-settings");
  assert.equal(Object.hasOwn(app.savedPayload(), "repairWarning"), false);
  assert.equal(app.savedPayload().wifiOnly, false);
  app.publish({settings: app.savedPayload()});
  assert.equal(app.element("settings-repair-notice").hidden, true);
});

test("battery troubleshooting keeps the real Android action and is hidden only for the Gesher runtime", () => {
  const app = application();
  app.publish({platform: {gesher: false}});
  assert.equal(app.element("background-updates-card").hidden, false);
  app.click("open-battery-settings");
  assert.equal(app.commands.at(-1).action, "openBatterySettings");
  app.publish({platform: {gesher: true}});
  assert.equal(app.element("background-updates-card").hidden, true);
  app.publish({platform: {gesher: false}});
  assert.equal(app.element("background-updates-card").hidden, false);
});

test("library reset waits for native confirmation and explicit scanning can display retained files again", () => {
  const app = application();
  const saved = {id: "saved-library-song", title: "Previously saved music", artist: "Artist", source: "local", status: "existing", localUri: "content://fixture/song"};
  app.publish({history: [saved], stats: {downloadedCount: 1}, historyInfo: {query: "", total: 1, returned: 1, truncated: false}});
  app.navigate("library");
  const before = app.element("library-list").innerHTML;
  app.click("library-reset");
  assert.equal(app.commands.at(-1).action, "resetLibrary");
  assert.equal(Boolean(app.element("confirm-dialog").open), false, "Reset confirmation belongs to Android");
  assert.equal(app.element("library-list").innerHTML, before, "Canceling the native dialog must not already clear the list");
  app.publish({history: [], stats: {downloadedCount: 0}, historyInfo: {query: "", total: 0, returned: 0, truncated: false}});
  assert.doesNotMatch(app.element("library-list").innerHTML, /Previously saved music/);
  assert.equal(app.element("library-total").textContent, "0");
  app.click("library-index");
  assert.equal(app.element("confirm-dialog").open, true);
  app.click("dialog-confirm");
  assert.equal(app.commands.at(-1).action, "indexFolder");
  app.publish({history: [saved], stats: {downloadedCount: 1}, historyInfo: {query: "", total: 1, returned: 1, truncated: false}});
  assert.match(app.element("library-list").innerHTML, /Previously saved music/);
  assert.equal(app.element("library-total").textContent, "1");
});

test("library reset remains unavailable during starting, indexing or downloading and returns afterward", () => {
  const app = application();
  for (const phase of ["starting", "indexing", "downloading"]) {
    app.publish({sync: {running: true, phase}});
    assert.equal(app.element("library-reset").disabled, true);
    assert.equal(app.element("library-action-note").hidden, false);
    const count = app.commands.filter(command => command.action === "resetLibrary").length;
    app.click("library-reset");
    assert.equal(app.commands.filter(command => command.action === "resetLibrary").length, count);
  }
  app.publish({sync: {running: false, phase: "idle"}});
  assert.equal(app.element("library-reset").disabled, false);
  assert.equal(app.element("library-action-note").hidden, true);
  app.click("library-reset");
  assert.equal(app.commands.at(-1).action, "resetLibrary");
});


function selectable(id, extra = {}) {
  return {id, title: "Track " + id, artist: "Artist", source: "nigun", status: "new", selectionEligible: true, ...extra};
}
function batchCommands(app, action = "downloadSearchSelected") { return app.commands.filter(command => command.action === action); }
function searchInfo(extra = {}) {
  return {mode: "name", query: "Artist", requestKey: "opaque-artist-request", status: "complete", total: 1, returned: 1, truncated: false, ...extra};
}
function showSearch(app, songs, info = {}) {
  const details = searchInfo({total: songs.length, returned: songs.length, ...info});
  app.navigate("search");
  if (details.mode === "dates") {
    app.songMode("dates"); app.edit("music-search-date-from", details.dateFrom); app.edit("music-search-date-to", details.dateTo);
  }
  app.submitSearch(details.query);
  app.publish({searchInfo: details, searchSongs: songs});
}

test("source order and fresh-update preference round-trip while an older save cannot erase newer reordering", () => {
  const app = application();
  assert.equal(app.element("source-order-up-nigun").disabled, true);
  assert.equal(app.element("source-order-down-drive").disabled, true);
  app.click("source-order-up-drive"); app.click("source-order-up-drive"); app.click("source-order-up-drive");
  app.navigate("settings"); app.click("freshUpdatesPolicy-trigger"); app.key("freshUpdatesPolicy-trigger", "End"); app.key("freshUpdatesPolicy-trigger", "Enter");
  app.click("save-sources");
  const first = copy(app.savedPayload());
  assert.deepEqual(first.sourceOrder, ["nigun", "drive", "news", "shmil", "bot"]);
  assert.equal(first.freshUpdatesPolicy, "newFirst");
  app.click("source-order-up-drive");
  app.publish({settings: first});
  assert.equal(app.element("source-order-up-drive").disabled, true);
  assert.equal(app.element("save-sources").classList.contains("dirty"), true);
  app.click("save-sources");
  assert.deepEqual(app.savedPayload().sourceOrder, ["drive", "nigun", "news", "shmil", "bot"]);
  app.publish({settings: copy(app.savedPayload())});
  assert.equal(app.element("save-sources").classList.contains("dirty"), false);
  const button = app.element("source-order-down-drive");
  app.publish({stats: {todayBytes: 1024}});
  assert.equal(app.element("source-order-down-drive"), button, "Ordinary polls retain the reorder controls and focus");
});

test("legacy or partial source order becomes a complete unique order without changing the default queue policy", () => {
  const app = application();
  app.publish({settings: {sourceOrder: ["drive", "drive", "unknown", "news"]}});
  assert.equal(app.element("source-order-up-drive").disabled, true);
  app.click("save-sources");
  assert.deepEqual(app.savedPayload().sourceOrder, ["drive", "news", "nigun", "shmil", "bot"]);
  assert.equal(app.savedPayload().freshUpdatesPolicy, "newFirst");
});

test("Music Shmil can be the sole enabled provider and keeps its saved switch and priority", () => {
  const app = application();
  assert.equal(app.element("sourceShmil").checked, true);
  app.toggle("sourceNigun", false); app.toggle("sourceNews", false); app.toggle("sourceBot", false);
  app.click("source-order-up-shmil"); app.click("save-sources");
  const saved = copy(app.savedPayload());
  assert.equal(saved.sourceShmil, true);
  assert.deepEqual(saved.sourceOrder, ["nigun", "shmil", "news", "bot", "drive"]);
  app.publish({settings: saved, sources: [{id: "shmil", status: "ok", matchingCount: 2, eligibleCount: 1, totalAvailable: 2}]});
  assert.match(app.element("source-counts-shmil").textContent, /2/);
  app.toggle("sourceNigun", true); app.toggle("sourceShmil", false); app.click("save-sources");
  const disabled = copy(app.savedPayload());
  assert.equal(disabled.sourceShmil, false);
  app.publish({settings: disabled});
  assert.equal(app.element("sourceShmil").checked, false);
  app.publish({settings: {...disabled, sourceShmil: true}, searchInfo: searchInfo(), searchSongs: [
    selectable("shmil-upload", {source: "shmil", dateKind: "source-upload", date: Date.UTC(2026, 10, 22)})
  ]});
  assert.match(app.element("music-search-list").innerHTML, /הועלה למקור:/);
  assert.doesNotMatch(app.element("music-search-list").innerHTML, /חודש הארכיון:/);
});

test("search selections dispatch only checked IDs with the opaque request key and empty selection never starts updates", () => {
  const app = application();
  showSearch(app, [selectable("one"), selectable("two"), selectable("saved", {status: "downloaded", localUri: "content://fixture/saved", selectionEligible: false})]);
  app.click("search-download-selected");
  assert.equal(batchCommands(app).length, 0);
  assert.equal(app.commands.some(command => command.action === "sync" || command.action === "downloadSelected"), false);
  app.chooseSong("two");
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  assert.match(app.element("music-search-list").innerHTML, /data-song-action="downloadSearch" data-song-id="one"/);
  assert.doesNotMatch(app.element("music-search-list").innerHTML, /data-search-select="saved"/);
  app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["two"], requestKey: "opaque-artist-request"});
  assert.equal(app.element("search-download-selected").disabled, true);
  app.click("search-download-selected");
  assert.equal(batchCommands(app).length, 1);
  app.nativeMessage("The request was rejected", true);
  assert.equal(app.element("search-download-selected").disabled, false);
  app.click("search-clear-selection"); app.click("search-download-selected");
  assert.equal(batchCommands(app).length, 1);
  assert.doesNotMatch(app.element("music-search-summary").textContent, /opaque-artist-request/);
});

test("select visible includes only rendered eligible rows and preserves choices across screens and polls", () => {
  const app = application(), rows = Array.from({length: 45}, (_, i) => selectable(String(i)));
  showSearch(app, rows); app.click("search-select-visible");
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 40 שירים");
  app.navigate("library"); app.navigate("search");
  app.publish({stats: {downloadedCount: 7}});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 40 שירים");
  app.click("music-search-more"); app.chooseSong("44");
  app.click("search-download-selected");
  const ids = batchCommands(app)[0].payload.ids;
  assert.equal(ids.length, 41); assert.ok(ids.includes("44")); assert.equal(ids.includes("40"), false);
});

test("queued, failed and quota selections survive while completed, stale and inactive-source states are handled separately", () => {
  const app = application();
  showSearch(app, [selectable("offpage"), selectable("queued"), selectable("failed"), selectable("quota"), selectable("disabled", {source: "news"})]);
  app.publish({snapshotSequence: 10}); app.click("search-select-visible");
  app.publish({snapshotSequence: 11, searchSongs: [
    selectable("queued", {status: "queued", downloadBlockedReason: "ממתין בתור", selectionEligible: true}),
    selectable("failed", {status: "error", error: "Network"}), selectable("quota", {status: "deferred_quota"}),
  ], searchCompletionEvents: [{id: "offpage", sequence: 1}], sync: {running: true, phase: "downloading"}});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 4 שירים");
  assert.equal(app.element("search-download-selected").disabled, true);
  assert.match(app.element("search-selection-help").textContent, /הבחירה נשמרת/);
  app.publish({snapshotSequence: 12, settings: {treeUri: "content://fixture/music", sourceNews: false}, sync: {running: false}});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 3 שירים");
  app.deliver({snapshotSequence: 9, searchCompletionEvents: [{id: "queued", sequence: 1}, {id: "failed", sequence: 1}, {id: "quota", sequence: 1}], searchSongs: []});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 3 שירים");
  app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload.ids, ["queued", "failed", "quota"]);
});

test("search does not require a folder and choosing a destination preserves its selected songs", () => {
  const app = application(); app.publish({settings: {treeUri: ""}});
  showSearch(app, [selectable("wanted"), selectable("other")]);
  assert.equal(app.commands.some(command => command.action === "pickFolder"), false);
  app.rowAction("wanted", "downloadSearch");
  assert.equal(app.commands.at(-1).action, "pickFolder");
  assert.equal(batchCommands(app).length, 0);
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  app.publish({settings: {treeUri: "content://fixture/chosen"}}); app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["wanted"], requestKey: "opaque-artist-request"});
});

test("search selection enforces the 5000-ID cap even if native returns more eligible rows", () => {
  const app = application(); showSearch(app, []);
  for (let i = 0; i < 125; i++) app.click("music-search-more");
  const songs = Array.from({length: 5001}, (_, i) => selectable(String(i)));
  app.publish({searchSongs: songs, searchInfo: searchInfo({total: 5001, returned: 5001})});
  app.click("search-select-visible");
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 5,000 שירים");
  assert.equal(app.element("search-select-visible").disabled, true);
  app.chooseSong("5000"); app.click("search-download-selected");
  const ids = batchCommands(app)[0].payload.ids;
  assert.equal(ids.length, 5000); assert.equal(new Set(ids).size, 5000); assert.equal(ids.includes("5000"), false);
});

test("the exact Search screen contains the only selection list, resets navigation scroll and keeps Library rows compact without checkboxes", () => {
  const app = application();
  assert.equal(app.element("screen-home").hidden, false); assert.equal(app.element("screen-search").hidden, true);
  assert.match(html, /<h1 id="search-title">חיפוש<\/h1>/);
  assert.ok(app.element("catalog-list")); assert.equal(app.element("catalog-search"), null);
  const home = html.slice(html.indexOf('id="screen-home"'), html.indexOf('id="screen-search"'));
  assert.doesNotMatch(home, /selection-tools|data-search-select|data-song-mode|type="(?:search|date)"|data-tab="search"|data-open-activity-log/);
  assert.equal(app.element("screen-library").contains(app.element("catalog-list")), false);
  assert.equal(app.element("screen-home").contains(app.element("catalog-list")), true);
  assert.match(home, /class="home-catalog"[\s\S]*שירים חדשים להורדה[\s\S]*id="catalog-list"/);
  assert.doesNotMatch(home, /data-filter="downloaded"/);
  const library = html.slice(html.indexOf('id="screen-library"'), html.indexOf('id="screen-journal"'));
  assert.doesNotMatch(library, /catalog-list|data-filter=|library-pending|data-song-mode|music-search-form/);
  assert.match(library, /id="library-total"[\s\S]*id="library-search"[\s\S]*הורדות אחרונות[\s\S]*id="library-list"[\s\S]*id="library-index"[\s\S]*id="library-reset"/);
  app.scroll(400); app.navigate("search");
  assert.equal(app.element("screen-search").hidden, false); assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  app.scroll(300); app.songMode("dates");
  assert.equal(app.element("search-name-fields").hidden, true); assert.equal(app.element("search-date-fields").hidden, false);
  assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  app.scroll(120); app.publish({stats: {todayBytes: 5}}); assert.deepEqual(app.scrollState(), [120, 120, 120, 120]);
  assert.equal(app.back(), true); assert.equal(app.element("screen-home").hidden, false);
  app.publish({history: [selectable("local", {status: "existing", localUri: "content://fixture/local"})]}); app.navigate("library");
  assert.match(app.element("library-list").innerHTML, /song-row library-row/);
  assert.doesNotMatch(app.element("library-list").innerHTML, /data-search-select/);
  app.edit("library-search", "local"); app.flushSearch(); assert.deepEqual(app.queries.at(-1), ["", "local", "new"]);
});

test("name search starts only on submit and displays scoped source failures without applying update dates", () => {
  const app = application(); app.navigate("search");
  app.edit("music-search-query", "Old artist");
  assert.equal(batchCommands(app, "searchSongs").length, 0);
  app.submitSearch(" Old artist ");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {query: "Old artist"});
  app.publish({sync: {running: true, phase: "searching"}, searchInfo: searchInfo({query: "Old artist", status: "running", total: 0}), searchSongs: []});
  assert.equal(app.element("music-search-stop").hidden, false); assert.equal(app.element("music-search-submit").disabled, true);
  app.publish({sync: {running: false}, searchInfo: searchInfo({query: "Old artist", status: "partial", total: 2, returned: 2, requestKey: "name-result-token", message: "מקור אחד לא היה זמין"}),
    searchSongs: [selectable("old", {date: 1}), selectable("undated", {date: null})],
    searchSources: [{id: "nigun", status: "ok", count: 2}, {id: "bot", status: "error", message: "המקור לא היה זמין"}]});
  assert.equal(app.element("music-search-source-details").hidden, false);
  assert.match(app.element("music-search-sources").innerHTML, /המקור לא היה זמין/);
  assert.match(app.element("music-search-list").innerHTML, /data-search-select="old"/);
  assert.match(app.element("music-search-list").innerHTML, /data-search-select="undated"/);
  app.chooseSong("old"); app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["old"], requestKey: "name-result-token"});
  assert.equal(app.commands.some(command => command.action === "sync" || command.action === "downloadSelected"), false);
});

// Fixed bridge replies exercise UI coordination; actual Hebrew calendar arithmetic is tested on Android ICU.
function calendarBridgeFixture() {
  const names = ["תשרי", "חשוון", "כסלו", "טבת", "שבט", "אדר א", "אדר ב", "ניסן", "אייר", "סיוון", "תמוז", "אב", "אלול"];
  const spans = [
    [5787, 1, "2026-10-12", 30], [5787, 2, "2026-11-11", 30], [5787, 3, "2026-12-11", 29],
    [5787, 5, "2027-02-08", 30], [5787, 6, "2027-03-10", 29], [5786, 6, "2026-02-18", 29],
  ];
  function months(year) {
    return names.map((label, value) => ({value, label: year === 5786 && value === 6 ? "אדר" : label,
      days: spans.find(row => row[0] === year && row[1] === value)?.[3] || (value % 2 ? 29 : 30)}))
      .filter(item => year !== 5786 || item.value !== 5);
  }
  function resolve(year, month, day) {
    const result = {ok: false, minYear: 5500, maxYear: 6200};
    if (year < 5500 || year > 6200) return {...result, error: "שנה לא תקינה"};
    Object.assign(result, {year, yearLabel: year === 5787 ? "תשפ״ז" : "תשפ״ו", months: months(year)});
    const current = result.months.find(item => item.value === month);
    if (!current) return {...result, error: "החודש אינו קיים בשנה הזאת"};
    Object.assign(result, {month, monthLength: current.days});
    if (!Number.isInteger(day) || day < 1 || day > current.days) return {...result, error: "יום לא תקין לחודש שנבחר"};
    const span = spans.find(row => row[0] === year && row[1] === month);
    if (!span) return {...result, error: "תאריך מחוץ לנתוני הבדיקה"};
    const iso = new Date(Date.parse(span[2] + "T12:00:00Z") + (day - 1) * 86400000).toISOString().slice(0, 10);
    return {...result, ok: true, iso, day, monthLabel: current.label, label: day + " " + current.label + " " + result.yearLabel};
  }
  function describe(iso) {
    for (const span of spans) {
      const day = Math.round((Date.parse(iso + "T12:00:00Z") - Date.parse(span[2] + "T12:00:00Z")) / 86400000) + 1;
      if (day >= 1 && day <= span[3]) return resolve(span[0], span[1], day);
    }
    return {ok: false, error: "תאריך מחוץ לנתוני הבדיקה"};
  }
  return {calendarDate: describe, resolveHebrewDate: resolve,
    defaults: {ok: true, defaultCalendar: "hebrew", today: "2026-11-30", hebrewMonthStart: "2026-11-11", todayInfo: describe("2026-11-30")}};
}

test("Hebrew is the default date-search calendar and its initial range starts at the native current Hebrew month", () => {
  const app = application(null, {calendar: calendarBridgeFixture()});
  app.publish({settings: {dateMode: "range", dateFrom: "2026-10-12", dateTo: "2026-10-20", treeUri: "content://fixture/music"},
    searchInfo: searchInfo({mode: "dates", query: "", dateFrom: "2026-10-12", dateTo: "2026-10-20", requestKey: "previous-date-result"})});
  app.navigate("search"); app.songMode("dates");
  assert.equal(app.element("search-calendar-hebrew").getAttribute("aria-pressed"), "true");
  assert.equal(app.element("music-search-date-from-hebrew").hidden, false);
  assert.equal(app.element("music-search-date-from-gregorian").hidden, true);
  assert.equal(app.element("music-search-date-from").value, "2026-11-11");
  assert.equal(app.element("music-search-date-to").value, "2026-11-30");
  assert.equal(app.element("music-search-date-from-hebrew-day").value, "1");
  assert.equal(app.element("dateFrom").value, "2026-10-12", "Saved update range must be independent of the search default");
  app.submitSearch("");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {mode: "dates", dateFrom: "2026-11-11", dateTo: "2026-11-30"});
  assert.equal(batchCommands(app, "saveSettings").length, 0);
});

test("untouched date-search defaults follow a native day or Hebrew-month change before the first search", () => {
  const app = application(null, {calendar: calendarBridgeFixture()});
  app.publish({calendarDefaults: {...calendarBridgeFixture().defaults, today: "2026-12-11", hebrewMonthStart: "2026-12-11"}});
  app.navigate("search"); app.songMode("dates");
  assert.equal(app.element("music-search-date-from").value, "2026-12-11");
  assert.equal(app.element("music-search-date-to").value, "2026-12-11");
  assert.equal(app.element("music-search-date-from-hebrew-month").value, "3");
  app.submitSearch("");
  app.publish({calendarDefaults: {...calendarBridgeFixture().defaults, today: "2026-12-12", hebrewMonthStart: "2026-12-11"}});
  assert.equal(app.element("music-search-date-to").value, "2026-12-11", "An explicitly submitted range must remain stable");
});

test("an empty Gregorian endpoint remains visibly empty and invalid when switching to Hebrew, and can be completed there", () => {
  const app = application(null, {calendar: calendarBridgeFixture()}); app.navigate("search"); app.songMode("dates");
  app.click("search-calendar-gregorian"); app.edit("music-search-date-from", ""); app.click("search-calendar-hebrew");
  assert.equal(app.element("music-search-date-from-hebrew-year").value, "");
  assert.equal(app.element("music-search-date-from-hebrew-day").value, "");
  assert.equal(app.element("search-calendar-error").hidden, false);
  app.submitSearch(""); assert.equal(batchCommands(app, "searchSongs").length, 0);
  assert.equal(app.focusedId(), "music-search-date-from-hebrew-year-trigger");
  app.edit("music-search-date-from-hebrew-year", "5787", "change");
  app.edit("music-search-date-from-hebrew-month", "2", "change");
  app.edit("music-search-date-from-hebrew-day", "5", "change"); app.submitSearch("");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {mode: "dates", dateFrom: "2026-11-15", dateTo: "2026-11-30"});
});

test("calendar switching preserves exact bounds and Gregorian edits round-trip to Hebrew controls", () => {
  const app = application(null, {calendar: calendarBridgeFixture()}); app.navigate("search"); app.songMode("dates");
  app.click("search-calendar-gregorian");
  assert.equal(app.element("music-search-date-from-gregorian").hidden, false);
  assert.equal(app.element("music-search-date-from").value, "2026-11-11");
  app.edit("music-search-date-from", "2026-11-15"); app.edit("music-search-date-to", "2026-11-20");
  app.click("search-calendar-hebrew");
  assert.equal(app.element("music-search-date-from-hebrew-day").value, "5");
  assert.equal(app.element("music-search-date-to-hebrew-day").value, "10");
  assert.equal(app.element("music-search-date-from-hebrew-month").value, "2");
  app.publish({calendarDefaults: {...calendarBridgeFixture().defaults, today: "2026-12-11", hebrewMonthStart: "2026-12-11"}});
  assert.equal(app.element("music-search-date-from").value, "2026-11-15", "A new snapshot must not overwrite an edited search");
  app.submitSearch("");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {mode: "dates", dateFrom: "2026-11-15", dateTo: "2026-11-20"});
});

test("Hebrew month changes constrain days and an explicit common-year change maps Adar I to the actual Adar", () => {
  const app = application(null, {calendar: calendarBridgeFixture()}); app.navigate("search"); app.songMode("dates");
  const id = "music-search-date-from";
  app.edit(id + "-hebrew-month", "5", "change"); app.edit(id + "-hebrew-day", "30", "change");
  assert.equal(app.element(id).value, "2027-03-09");
  app.edit(id + "-hebrew-month", "6", "change");
  assert.equal(app.element(id + "-hebrew-day").value, "29");
  assert.equal(app.element(id).value, "2027-04-07");
  assert.equal(app.element(id + "-hebrew-day-menu").childNodes.length, 29);
  app.edit(id + "-hebrew-month", "5", "change"); app.edit(id + "-hebrew-year", "5786", "change");
  assert.equal(app.element(id + "-hebrew-month").value, "6");
  assert.equal(app.element(id).value, "2026-03-18");
  assert.equal(app.element(id + "-hebrew-month-menu").childNodes.length, 12);
  assert.equal(app.element("toast").hidden, true);
});

test("an unfinished Hebrew endpoint blocks dispatch and survives edits to the other endpoint", () => {
  const app = application(null, {calendar: calendarBridgeFixture()}); app.navigate("search"); app.songMode("dates");
  app.edit("music-search-date-from-hebrew-year", "", "change");
  app.edit("music-search-date-to-hebrew-day", "21", "change");
  assert.equal(app.element("music-search-date-from-hebrew-year").value, "");
  app.submitSearch(""); assert.equal(batchCommands(app, "searchSongs").length, 0);
  assert.equal(app.element("search-calendar-error").hidden, false);
  assert.equal(app.focusedId(), "music-search-date-from-hebrew-year-trigger");
  app.edit("music-search-date-from-hebrew-year", "5787", "change"); app.submitSearch("");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {mode: "dates", dateFrom: "2026-11-11", dateTo: "2026-12-01"});
});

test("the existing update range opens on the current month, with Hebrew years and no separate preset", () => {
  const app = application(null, {calendar: calendarBridgeFixture()});
  app.publish({settings: {dateMode: "new"}});
  app.navigate("settings"); app.dateMode("range");
  assert.equal(app.element("settings-current-hebrew-month"), null);
  assert.equal(app.element("dateFrom-hebrew-year").value, "5787");
  assert.equal(app.element("dateFrom").value, "2026-11-11");
  assert.equal(app.element("dateTo").value, "2026-11-30");
  app.click("settings-calendar-gregorian"); app.click("save-settings");
  const saved = app.savedPayload();
  assert.equal(saved.dateCalendar, "gregorian"); assert.equal(saved.dateMode, "range");
  assert.equal(saved.dateFrom, "2026-11-11"); assert.equal(saved.dateTo, "2026-11-30");
  assert.equal(app.element("search-calendar-hebrew").getAttribute("aria-pressed"), "true");
  app.publish({settings: saved}); app.click("settings-calendar-hebrew"); app.edit("dateFrom-hebrew-year", "", "change"); app.click("save-settings");
  assert.equal(batchCommands(app, "saveSettings").length, 1, "Invalid Hebrew draft must not save its prior canonical date silently");
});

test("date search uses independent inclusive bounds and never saves or changes automatic-update settings", () => {
  const app = application();
  app.publish({settings: {dateMode: "range", dateFrom: "2026-11-01", dateTo: "2026-11-30", treeUri: "content://fixture/music"}});
  app.navigate("search"); app.songMode("dates");
  assert.equal(app.element("music-search-date-from").value, "2026-11-01");
  assert.equal(app.element("music-search-date-to").value, "2026-11-30");
  app.edit("music-search-date-from", "2025-01-31"); app.edit("music-search-date-to", "2025-01-31"); app.submitSearch("");
  assert.deepEqual(batchCommands(app, "searchSongs")[0].payload, {mode: "dates", dateFrom: "2025-01-31", dateTo: "2025-01-31"});
  assert.equal(app.element("dateFrom").value, "2026-11-01"); assert.equal(app.element("dateTo").value, "2026-11-30");
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  assert.equal(batchCommands(app, "saveSettings").length, 0);
  app.publish({searchInfo: searchInfo({mode: "dates", query: "", dateFrom: "2025-01-31", dateTo: "2025-01-31", requestKey: "opaque-date-token"}), searchSongs: [selectable("on-end")]});
  assert.doesNotMatch(app.element("music-search-summary").textContent, /opaque-date-token|dates:/);
  assert.match(app.element("music-search-summary").textContent, /31.*2025/);
  app.chooseSong("on-end"); app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["on-end"], requestKey: "opaque-date-token"});
  app.publish({settings: {dateMode: "range", dateFrom: "2026-10-01", dateTo: "2026-10-30", treeUri: "content://fixture/music"}});
  assert.equal(app.element("music-search-date-from").value, "2025-01-31", "A poll or settings change must not overwrite edited search dates");
});

test("invalid search ranges and empty name searches never invoke the native search or any update action", () => {
  const app = application(); app.navigate("search"); app.submitSearch("   ");
  assert.equal(batchCommands(app, "searchSongs").length, 0);
  app.songMode("dates"); app.edit("music-search-date-from", "2026-11-30"); app.edit("music-search-date-to", "2026-11-01"); app.submitSearch("");
  assert.equal(batchCommands(app, "searchSongs").length, 0);
  assert.equal(app.commands.some(command => command.action === "sync"), false);
});

test("a different submitted search clears choices and a delayed result cannot replace its rows or prune its selection", () => {
  const app = application(); showSearch(app, [selectable("first"), selectable("failed")]); app.click("search-select-visible");
  app.navigate("settings"); app.navigate("search"); assert.equal(app.element("search-selection-count").textContent, "נבחרו 2 שירים");
  app.publish({searchSongs: [selectable("failed", {status: "error"})], searchCompletionEvents: [{id: "first", sequence: 1}]});
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  app.edit("music-search-query", "Second"); assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  app.submitSearch("Second"); assert.equal(app.element("search-selection-count").textContent, "בחירת שירים");
  assert.doesNotMatch(app.element("music-search-list").innerHTML, /data-search-select="failed"/);
  app.publish({searchInfo: searchInfo({query: "Second", requestKey: "second-token"}), searchSongs: [selectable("second")], searchCompletionEvents: []});
  app.chooseSong("second");
  app.deliver({searchInfo: searchInfo(), searchSongs: [selectable("old-reply")], searchCompletionEvents: [{id: "second", sequence: 99}]});
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  assert.match(app.element("music-search-list").innerHTML, /data-search-select="second"/);
  assert.doesNotMatch(app.element("music-search-list").innerHTML, /old-reply/);
  app.click("search-download-selected"); assert.deepEqual(batchCommands(app)[0].payload, {ids: ["second"], requestKey: "second-token"});
});

test("date criteria seed from the native local range only once and all six screen navigations reset scroll", () => {
  const app = application(); app.publish({catalogInfo: catalogInfo(2, {rangeStart: new Date(2026, 10, 1).getTime(), rangeEnd: new Date(2026, 11, 1).getTime() - 1})});
  app.navigate("search"); app.songMode("dates");
  assert.equal(app.element("music-search-date-from").value, "2026-11-01"); assert.equal(app.element("music-search-date-to").value, "2026-11-30");
  app.edit("music-search-date-from", "2024-06-01"); app.edit("music-search-date-to", "2024-06-30");
  app.songMode("name"); app.songMode("dates");
  assert.equal(app.element("music-search-date-from").value, "2024-06-01");
  for (const tab of ["home", "search", "library", "journal", "sources", "settings"]) {
    app.scroll(250); app.navigate(tab);
    assert.equal(app.element("screen-" + tab).hidden, false); assert.deepEqual(app.scrollState(), [0, 0, 0, 0]);
  }
});

test("download destination follows the actual name/date result even when the user switches the form mode", () => {
  const app = application(); showSearch(app, [selectable("name-result")]); app.chooseSong("name-result");
  assert.equal(app.element("search-download-label").textContent, "הורדה לתיקיית שירים מחיפוש");
  app.songMode("dates");
  assert.equal(app.element("search-download-label").textContent, "הורדה לתיקיית שירים מחיפוש");
  assert.match(app.element("search-destination-text").textContent, /חיפוש לפי שם.*שירים מחיפוש/);
  app.edit("music-search-date-from", "2026-10-01"); app.edit("music-search-date-to", "2026-10-31"); app.submitSearch("");
  const dateKey = "\u001edates:2026-10-01:2026-10-31";
  app.publish({searchInfo: searchInfo({mode: "dates", query: "", dateFrom: "2026-10-01", dateTo: "2026-10-31", requestKey: dateKey}), searchSongs: [selectable("date-result")]});
  app.chooseSong("date-result");
  assert.equal(app.element("search-download-label").textContent, "הורדת השירים שנבחרו");
  assert.match(app.element("search-destination-text").textContent, /תיקיות החודשים של העדכונים/);
  app.songMode("name");
  assert.equal(app.element("search-download-label").textContent, "הורדת השירים שנבחרו");
  assert.doesNotMatch(app.element("search-selection-help").textContent, /שירים מחיפוש/);
  assert.doesNotMatch(app.element("music-search-summary").textContent, /dates:|\u001e/);
  app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["date-result"], requestKey: dateKey});
});

function duplicateEntry(eventId, extra = {}) {
  return {...selectable("duplicate-" + eventId), eventId, createdAt: Date.UTC(2026, 10, 30, 12), kind: "metadata",
    reason: "התאמה בשם השיר ובשם האמן", origin: "auto", resolution: "skipped", retryAvailable: true,
    existing: {name: "Original-file.mp3", title: "Original title", artist: "Existing artist", album: "Existing album", displayPath: "/Music/11-2026/Original-file.mp3"}, ...extra};
}
function logInfo(total, extra = {}) { return {query: "", total, returned: total, truncated: false, limit: 500, ...extra}; }

test("journal entries are permanently visible and keep retry focus across native updates", () => {
  const app = application(), row = duplicateEntry(17, {title: "A song with a full comparison", origin: "sync"});
  app.publish({duplicateLog: [row], duplicateLogInfo: logInfo(1)}); app.openActivityLog();
  const list = app.element("activity-log-list"), rowSelector = '[data-log-row="duplicates:17"]';
  assert.equal(list.querySelector(rowSelector).tagName, "article");
  assert.doesNotMatch(list.innerHTML, /<details|<summary|פרטים ופעולות|סגירת הפרטים|עדכון ידני|activity-reason|activity-origin/);
  assert.match(list.innerHTML, /Original-file\.mp3/); assert.match(list.innerHTML, /\/Music\/11-2026/);
  assert.equal(app.element("activity-log-count").textContent, "1 רשומה");
  list.querySelector('[data-log-event="17"]').focus();
  app.publish({duplicateLog: [{...row, existing: {...row.existing, name: "Updated matching file.mp3"}, reason: "Updated native comparison"}]});
  assert.equal(app.focusedLogKey(), "duplicates:17");
  assert.match(list.innerHTML, /Updated matching file\.mp3/);
  assert.doesNotMatch(list.innerHTML, /Updated native comparison/);
  app.publish({duplicateLog: [{...row, resolution: "downloaded", retryAvailable: false}]});
  assert.equal(app.focusedLogRow(), "duplicates:17", "Completing an action returns focus to its retained row");
  assert.doesNotMatch(list.innerHTML, /data-log-event="17"/);
  assert.match(list.innerHTML, /הורד בכל זאת/);
});

test("duplicate journal displays exactly two comparison rows without expansion", () => {
  const app = application();
  const row = duplicateEntry(42, {song: {title: "Only once song", artist: "Only once artist", album: "Requested <album>", fileName: "Requested & song.mp3", source: "nigun"}});
  app.publish({duplicateLog: [row], duplicateLogInfo: logInfo(1)});
  app.openActivityLog();
  const list = app.element("activity-log-list");
  const content = list.innerHTML, sections = content.split("</header>");
  assert.equal((content.match(/Only once song/g) || []).length, 1);
  assert.equal((content.match(/Only once artist/g) || []).length, 1);
  assert.equal((content.match(/class="duplicate-comparison-card existing"/g) || []).length, 1);
  assert.doesNotMatch(content, /השיר שביקשתם להוריד/);
  assert.match(sections[0], /activity-summary-extra[\s\S]*Requested &lt;album&gt;[\s\S]*Requested &amp; song\.mp3/);
  assert.match(sections[1], /Original-file\.mp3/);
  assert.match(sections[1], /Existing album/);
  assert.doesNotMatch(sections[1], /Only once song|Only once artist|Requested &lt;album&gt;/);
  assert.doesNotMatch(content, /התאמה בשם השיר ובשם האמן|עדכון אוטומטי|<details|<summary|activity-origin/);
  app.logAction(42, "duplicate");
  assert.deepEqual(app.commands.at(-1), {action: "retryDuplicate", payload: {eventId: 42}});
  // A separate interactive duplicate-review dialog still compares two songs.
  app.publish({duplicateReview: review("still-two"), sync: {running: true}});
  assert.equal((app.element("duplicate-review-comparison").innerHTML.match(/class="duplicate-comparison-card/g) || []).length, 2);
});

test("journal categories with the same event ID always display their own details", () => {
  const app = application();
  app.publish({duplicateLog: [duplicateEntry(9)], duplicateLogInfo: logInfo(1), failureLog: [
    {...selectable("failed-9"), eventId: 9, createdAt: Date.now(), attempts: 3, resolution: "failed", retryAvailable: true},
  ], failureLogInfo: logInfo(1)});
  app.openActivityLog();
  assert.match(app.element("activity-log-list").innerHTML, /Original-file\.mp3/);
  app.click("activity-failures-tab");
  assert.equal(app.element("activity-log-list").querySelector('[data-log-row="failures:9"]').tagName, "article");
  assert.doesNotMatch(app.element("activity-log-list").innerHTML, /Original-file\.mp3|<details|<summary/);
  assert.match(app.element("activity-log-list").innerHTML, /נעצר אחרי 3 ניסיונות/);
  app.logAction(9, "failure");
  assert.deepEqual(app.commands.at(-1), {action: "retryFailure", payload: {eventId: 9}});
});

function review(token = "review-a", extra = {}) {
  return {token, song: selectable("requested", {title: "Requested title", artist: "Requested artist", album: "Requested album"}),
    existing: {name: "existing.mp3", title: "Existing title", artist: "Existing artist", album: "Existing album", displayPath: "/Music/existing.mp3"},
    kind: "acoustic", reason: "נמצאה התאמה בתוכן השמע", ...extra};
}

test("the sixth Journal screen owns its log and keeps its filters and native query separate from Library", () => {
  const failure = {...selectable("retry-song", {title: "Retry song"}), eventId: 8, createdAt: Date.now(),
    attempts: 3, reason: "Server unavailable", origin: "sync", resolution: "failed", retryAvailable: true};
  const app = application((_catalog, library, _filter, journal) => ({
    history: library === "Saved" ? [selectable("saved", {title: "Saved track", status: "existing", localUri: "content://fixture/saved"})] : [],
    historyInfo: {query: library, total: library === "Saved" ? 1 : 0, returned: library === "Saved" ? 1 : 0, truncated: false},
    failureLog: journal === "Retry" ? [failure] : [],
    failureLogInfo: logInfo(journal === "Retry" ? 1 : 0, {query: journal}),
  }));
  const bottomNav = html.slice(html.indexOf('<nav class="bottom-nav"'));
  assert.deepEqual([...bottomNav.matchAll(/data-tab="([^"]+)"/g)].map(match => match[1]),
    ["home", "search", "library", "journal", "sources", "settings"]);
  assert.equal(app.element("nav-journal").getAttribute("aria-label"), "יומן");
  assert.equal(app.element("screen-journal").contains(app.element("activity-log-panel")), true);
  assert.equal(app.element("screen-library").contains(app.element("activity-log-panel")), false);
  assert.doesNotMatch(html, /data-open-activity-log|data-library-mode|id="library-activity-tab"|id="library-files-tab"/);
  app.navigate("library"); app.edit("library-search", "Saved"); app.flushSearch();
  assert.deepEqual(app.queries.at(-1), ["", "Saved", "new"]); assert.equal(app.journalQueries.at(-1), "");
  app.click("nav-journal");
  assert.equal(app.element("screen-journal").hidden, false); assert.equal(app.element("screen-library").hidden, true);
  assert.equal(app.element("nav-journal").getAttribute("aria-current"), "page");
  assert.deepEqual(app.queries.at(-1), ["", "", "new"]);
  app.click("activity-failures-tab"); app.edit("activity-log-search", "Retry"); app.flushSearch();
  assert.equal(app.journalQueries.at(-1), "Retry"); assert.match(app.element("activity-log-list").innerHTML, /Retry song/);
  app.navigate("library");
  assert.equal(app.element("library-search").value, "Saved"); assert.deepEqual(app.queries.at(-1), ["", "Saved", "new"]);
  assert.equal(app.journalQueries.at(-1), ""); assert.match(app.element("library-list").innerHTML, /Saved track/);
  app.navigate("journal");
  assert.equal(app.element("activity-log-search").value, "Retry"); assert.equal(app.journalQueries.at(-1), "Retry");
  assert.equal(app.element("activity-failures-tab").getAttribute("aria-pressed"), "true");
  assert.match(app.element("activity-log-list").innerHTML, /Retry song/);
  app.logAction(8, "failure"); assert.deepEqual(app.commands.at(-1), {action: "retryFailure", payload: {eventId: 8}});
  assert.equal(app.back(), true); assert.equal(app.element("screen-home").hidden, false);
  assert.equal(app.element("screen-journal").hidden, true); assert.equal(app.element("nav-journal").getAttribute("aria-current"), null);
});

test("authoritative completion sequences are consumed once so saved and duplicate search rows can be intentionally reselected", () => {
  const app = application();
  const saved = selectable("saved-review", {status: "downloaded", localUri: "content://fixture/saved", selectionEligible: true});
  const duplicate = selectable("duplicate-review", {status: "duplicate", selectionEligible: true});
  showSearch(app, [saved, duplicate]);
  app.publish({searchCompletionEvents: [{id: saved.id, sequence: 10}, {id: duplicate.id, sequence: 20}]});
  app.chooseSong(saved.id); app.chooseSong(duplicate.id);
  app.publish({history: [{...saved, selectionEligible: false}], searchCompletionEvents: [{id: saved.id, sequence: 10}, {id: duplicate.id, sequence: 20}], searchCompletedIds: [saved.id, duplicate.id]});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 2 שירים", "Repeated events and legacy IDs must not undo a new selection");
  app.publish({searchCompletionEvents: [{id: saved.id, sequence: 11}, {id: duplicate.id, sequence: 20}]});
  assert.equal(app.element("search-selection-count").textContent, "נבחר שיר אחד");
  app.chooseSong(saved.id);
  app.publish({searchCompletionEvents: [{id: saved.id, sequence: 11}, {id: duplicate.id, sequence: 19}]});
  assert.equal(app.element("search-selection-count").textContent, "נבחרו 2 שירים");
  app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload.ids, [duplicate.id, saved.id]);
});

test("manual duplicate review shows both files and sends only one explicit token-bound decision", () => {
  const app = application(); app.navigate("search"); app.element("music-search-submit").focus();
  app.publish({snapshotSequence: 20, sync: {running: true, phase: "review"}, duplicateReview: review("token-20", {song: selectable("requested", {title: "<Requested>", artist: "Requested artist"})})});
  assert.equal(app.element("duplicate-review-overlay").hidden, false);
  assert.equal(app.element("duplicate-review-dialog").getAttribute("role"), "dialog");
  assert.equal(app.element("duplicate-review-dialog").getAttribute("aria-modal"), "true");
  assert.equal(app.focusedId(), "duplicate-review-dialog");
  const content = app.element("duplicate-review-comparison").innerHTML;
  assert.match(content, /&lt;Requested&gt;/); assert.match(content, /Requested artist/);
  assert.match(content, /Existing title/); assert.match(content, /Existing artist/); assert.match(content, /existing\.mp3/);
  assert.match(content, /\/Music\/existing\.mp3/); assert.doesNotMatch(content, /<Requested>|token-20/);
  assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  app.click("duplicate-review-download"); app.click("duplicate-review-skip");
  assert.deepEqual(batchCommands(app, "resolveDuplicate"), [{action: "resolveDuplicate", payload: {token: "token-20", decision: "download"}}]);
  assert.equal(app.element("duplicate-review-download").disabled, true); assert.equal(app.element("duplicate-review-skip").disabled, true);
  app.publish({snapshotSequence: 21, stats: {todayBytes: 2}});
  assert.equal(app.element("duplicate-review-download").disabled, true);
  app.publish({snapshotSequence: 22, duplicateReview: null, sync: {running: false}});
  assert.equal(app.element("duplicate-review-overlay").hidden, true); assert.equal(app.focusedId(), "music-search-submit");
  app.deliver({snapshotSequence: 19, duplicateReview: review("stale")});
  assert.equal(app.element("duplicate-review-overlay").hidden, true);
  app.publish({snapshotSequence: 23, sync: {running: true}, duplicateReview: review("token-23")});
  app.click("duplicate-review-skip");
  assert.deepEqual(batchCommands(app, "resolveDuplicate").at(-1).payload, {token: "token-23", decision: "skip"});
});

test("duplicate review traps focus, Escape and native Back stop without silently skipping or forcing", () => {
  const app = application(); app.element("main-sync-button").focus();
  app.publish({duplicateReview: review(), sync: {running: true}});
  app.key("duplicate-review-dialog", "Tab"); assert.equal(app.focusedId(), "duplicate-review-skip");
  app.key("duplicate-review-skip", "Tab"); assert.equal(app.focusedId(), "duplicate-review-download");
  app.key("duplicate-review-download", "Tab"); assert.equal(app.focusedId(), "duplicate-review-stop");
  app.key("duplicate-review-stop", "Tab"); assert.equal(app.focusedId(), "duplicate-review-skip");
  app.key("duplicate-review-skip", "Tab", {shiftKey: true}); assert.equal(app.focusedId(), "duplicate-review-stop");
  app.element("save-settings").focus(); assert.equal(app.focusedId(), "duplicate-review-dialog");
  assert.equal(app.key("duplicate-review-dialog", "Escape").defaultPrevented, true);
  assert.equal(app.commands.at(-1).action, "stop");
  assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  assert.equal(app.element("duplicate-review-overlay").hidden, false, "Only native clears the waiting token");
  app.back(); assert.equal(batchCommands(app, "stop").length, 1);
  app.publish({duplicateReview: {}, sync: {running: false}});
  assert.equal(app.element("duplicate-review-overlay").hidden, true); assert.equal(app.focusedId(), "main-sync-button");
});

test("download-history comparisons show their original date without asserting a current file or exposing stale paths", () => {
  const app = application();
  const historical = {evidence: "history", downloadedAt: Date.UTC(2026, 9, 12, 8, 30), name: "Original download.mp3",
    title: "<Historical song>", artist: "Historical artist", album: "Original album", displayPath: "/stale/location.mp3", uri: "history:123"};
  app.publish({duplicateReview: review("history-token", {existing: historical, reason: ""}), sync: {running: true}});
  assert.equal(app.element("duplicate-review-title").textContent, "נמצאה התאמה להורדה קודמת");
  let content = app.element("duplicate-review-comparison").innerHTML;
  assert.match(content, /הורדה קודמת/); assert.match(content, /&lt;Historical song&gt;/); assert.match(content, /Historical artist/);
  assert.match(content, /Original download\.mp3/); assert.match(content, /מועד ההורדה:[\s\S]*2026/);
  assert.match(content, /לא מעיד שהקובץ עדיין נמצא בתיקייה/);
  assert.doesNotMatch(content, /הקובץ שכבר קיים|הקובץ שנמצא בבדיקה|\/stale\/location|history:123|<Historical song>/);
  assert.match(app.element("duplicate-review-reason").textContent, /בהיסטוריית ההורדות/);
  assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  app.click("duplicate-review-skip");
  assert.deepEqual(batchCommands(app, "resolveDuplicate").at(-1).payload, {token: "history-token", decision: "skip"});
  app.publish({duplicateReview: null, sync: {running: false}, duplicateLog: [duplicateEntry(30, {existing: historical, reason: ""})], duplicateLogInfo: logInfo(1)});
  app.openActivityLog(); content = app.element("activity-log-list").innerHTML;
  assert.match(content, /דולג לפי היסטוריית ההורדות/); assert.match(content, /מועד ההורדה:[\s\S]*2026/);
  assert.doesNotMatch(content, /\/stale\/location|history:123|כבר קיים בתיקייה/);
  app.logAction(30, "duplicate"); assert.deepEqual(app.commands.at(-1), {action: "retryDuplicate", payload: {eventId: 30}});
  app.publish({duplicateReview: review("legacy-history", {existing: {...historical, downloadedAt: 0}, reason: ""}), sync: {running: true}});
  assert.match(app.element("duplicate-review-comparison").innerHTML, /מועד ההורדה הקודמת לא ידוע/);
  assert.doesNotMatch(app.element("duplicate-review-comparison").innerHTML, /1970/);
  app.publish({duplicateReview: review("file-token")});
  assert.equal(app.element("duplicate-review-title").textContent, "נמצא קובץ שעשוי להתאים");
  assert.match(app.element("duplicate-review-comparison").innerHTML, /הקובץ שנמצא בבדיקה/);
  assert.match(app.element("duplicate-review-comparison").innerHTML, /\/Music\/existing\.mp3/);
  assert.doesNotMatch(app.element("duplicate-review-comparison").innerHTML, /מועד ההורדה הקודמת/);
  assert.match(html, /איפוס הרשימה אינו מוחק את הקבצים או את זיכרון ההורדות/);
  assert.match(html, /הבדיקה כוללת גם שירים שהורדו בהצלחה בעבר/);
});

test("automatic duplicate log entries never open a review and journal retry waits for native confirmation", () => {
  const app = application(); const row = duplicateEntry(17);
  app.publish({duplicateLog: [row], duplicateLogInfo: logInfo(1), duplicateReview: null}); app.openActivityLog();
  assert.equal(app.element("screen-library").hidden, true); assert.equal(app.element("screen-journal").hidden, false);
  assert.equal(app.element("activity-log-panel").hidden, false);
  const content = app.element("activity-log-list").innerHTML;
  assert.match(content, /דולג ככפול/); assert.doesNotMatch(content, /עדכון אוטומטי|activity-origin|activity-reason/);
  assert.match(content, /Original-file\.mp3/); assert.match(content, /Existing artist/); assert.match(content, /שיר חדש/);
  assert.equal(app.element("duplicate-review-overlay").hidden, true);
  assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  app.logAction(17, "duplicate");
  assert.deepEqual(app.commands.at(-1), {action: "retryDuplicate", payload: {eventId: 17}});
  assert.equal(app.element("activity-log-list").innerHTML, content, "Native cancellation must not mark an entry downloaded");
  assert.equal(Boolean(app.element("confirm-dialog").open), false);
  app.publish({duplicateLog: [{...row, resolution: "downloaded", retryAvailable: false}]});
  assert.match(app.element("activity-log-list").innerHTML, /הורד בכל זאת/);
  assert.doesNotMatch(app.element("activity-log-list").innerHTML, /data-log-event="17"/);
  assert.equal(app.element("activity-log-count").textContent, "1 רשומה", "Resolved overrides remain in the historical log");
});

test("technical failures are separate from duplicates and retryFailure never requests a duplicate override", () => {
  const app = application();
  app.publish({duplicateLog: [duplicateEntry(1)], duplicateLogInfo: logInfo(1), failureLog: [
    {...selectable("failure-song"), eventId: 1, createdAt: Date.now(), attempts: 3, maxAttempts: 3, reason: "השרת החזיר קובץ לא תקין", origin: "sync", resolution: "failed", retryAvailable: true},
    {...selectable("resolved-song"), eventId: 2, createdAt: Date.now(), attempts: 3, reason: "תקלה קודמת", origin: "auto", resolution: "existing", retryAvailable: false},
  ], failureLogInfo: logInfo(2)});
  app.openActivityLog(); app.click("activity-failures-tab");
  const content = app.element("activity-log-list").innerHTML;
  assert.match(content, /נעצר אחרי 3 ניסיונות/); assert.match(content, /דולג לאחר בדיקת כפילות/); assert.match(content, /השרת החזיר קובץ לא תקין/);
  assert.doesNotMatch(content, /Original-file\.mp3|data-log-action="duplicate"|data-log-event="2"/);
  app.logAction(1, "failure");
  assert.deepEqual(app.commands.at(-1), {action: "retryFailure", payload: {eventId: 1}});
  assert.equal(batchCommands(app, "retryDuplicate").length, 0); assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  app.publish({sync: {running: true}}); app.logAction(1, "failure");
  assert.equal(batchCommands(app, "retryFailure").length, 1, "A busy snapshot prevents repeated dispatch");
  app.click("activity-duplicates-tab");
  assert.match(app.element("activity-log-list").innerHTML, /Original-file\.mp3/); assert.doesNotMatch(app.element("activity-log-list").innerHTML, /failure-song/);
});

test("activity search runs before the native cap and wrong-query publications cannot overwrite its results", () => {
  const found = duplicateEntry(999, {title: "Unrelated visible title", existing: {name: "matching.mp3", title: "Other", artist: "Different", album: "Rare album"}});
  const app = application((catalog, library, filter, query) => query === "Rare album" ? {
    duplicateLog: [found], duplicateLogInfo: logInfo(701, {query, returned: 500, truncated: true}),
    failureLog: [], failureLogInfo: logInfo(0, {query}),
  } : {});
  app.openActivityLog(); const count = app.journalQueries.length;
  app.edit("activity-log-search", "Rare album"); assert.equal(app.journalQueries.length, count);
  app.flushSearch(); assert.equal(app.journalQueries.at(-1), "Rare album");
  assert.match(app.element("activity-log-search-note").textContent, /500 מתוך 701/);
  assert.match(app.element("activity-log-list").innerHTML, /matching\.mp3/, "Native matches on additional indexed fields must remain visible");
  app.deliver({duplicateLog: [], duplicateLogInfo: logInfo(0), stats: {downloadedCount: 8}});
  assert.match(app.element("activity-log-list").innerHTML, /matching\.mp3/); assert.equal(app.pendingSearches(), 1);
  app.navigate("library"); assert.equal(app.journalQueries.at(-1), "");
  assert.equal(app.element("library-files-panel").hidden, false);
});

test("title-filter journal retries only the chosen song without removing exclusions or forcing duplicates", () => {
  const app = application();
  const blocked = {...selectable("filtered-song", {title: "Live Song", artist: "Test artist", source: "drive", driveSourceName: "Music collection", date: "2026-11-25"}),
    eventId: 1, createdAt: Date.UTC(2026, 10, 30, 12), word: "<Live>", reason: "שם השיר כולל מילה מרשימת הסינון", origin: "auto", resolution: "blocked", retryAvailable: true};
  app.publish({settings: {excludedTitleWords: ["Live"]}, duplicateLog: [duplicateEntry(1)], duplicateLogInfo: logInfo(1), filteredLog: [blocked,
    {...blocked, id: "filter-existing", eventId: 2, resolution: "existing", retryAvailable: false},
    {...blocked, id: "filter-downloaded", eventId: 3, resolution: "downloaded", retryAvailable: false},
  ], filteredLogInfo: logInfo(3)});
  app.openActivityLog(); app.click("activity-filtered-tab");
  const content = app.element("activity-log-list").innerHTML;
  assert.match(content, /Live Song/); assert.match(content, /Test artist/); assert.match(content, /Google Drive · Music collection/);
  assert.match(content, /מילת הסינון: <bdi>&lt;Live&gt;<\/bdi>/); assert.match(content, /נחסם בסינון/);
  assert.match(content, /דולג לאחר בדיקת כפילות/); assert.match(content, /הורד בכל זאת/);
  assert.doesNotMatch(content, /data-log-action="duplicate"|data-log-event="[23]"|Original-file\.mp3/);
  assert.match(app.element("activity-log-intro").textContent, /מילת סינון או מגבלת גודל קובץ.*בדיקת הכפילויות עדיין חלה/);
  const before = app.commands.length; app.logAction(1, "filtered");
  assert.deepEqual(app.commands.slice(before), [{action: "retryFiltered", payload: {eventId: 1}}]);
  assert.equal(app.element("activity-log-list").innerHTML, content, "Only a native outcome can resolve the historical row");
  app.publish({sync: {running: true}}); app.logAction(1, "filtered");
  assert.equal(batchCommands(app, "retryFiltered").length, 1, "Busy state blocks another retry");
  assert.equal(batchCommands(app, "retryDuplicate").length, 0); assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
  app.publish({sync: {running: false}}); app.click("save-settings");
  assert.deepEqual(app.savedPayload().excludedTitleWords, ["Live"], "Retry never removes the configured exclusion");
  app.click("activity-duplicates-tab"); assert.match(app.element("activity-log-list").innerHTML, /Original-file\.mp3/);
  assert.doesNotMatch(app.element("activity-log-list").innerHTML, /Live Song/);
});

test("filtered journal search uses native totals and rejects stale queries without hiding matching rows", () => {
  const row = {...selectable("filtered-match", {title: "Matched title"}), eventId: 71, createdAt: Date.now(), word: "Live", reason: "Filtered title", origin: "sync", resolution: "blocked", retryAvailable: true};
  const app = application((catalog, library, filter, query) => query === "Archived term" ? {
    filteredLog: [row], filteredLogInfo: logInfo(780, {query, returned: 500, truncated: true}),
  } : {});
  app.openActivityLog(); app.click("activity-filtered-tab");
  app.edit("activity-log-search", "Archived term"); app.flushSearch();
  assert.equal(app.journalQueries.at(-1), "Archived term");
  assert.match(app.element("activity-log-search-note").textContent, /500 מתוך 780/);
  assert.match(app.element("activity-log-list").innerHTML, /Matched title/, "Native matching may include archived indexed fields");
  app.deliver({filteredLog: [], filteredLogInfo: logInfo(0), stats: {downloadedCount: 9}});
  assert.match(app.element("activity-log-list").innerHTML, /Matched title/); assert.equal(app.pendingSearches(), 1);
  app.click("activity-failures-tab"); assert.doesNotMatch(app.element("activity-log-list").innerHTML, /Matched title/);
  app.click("activity-filtered-tab"); assert.equal(app.element("activity-log-search").value, "Archived term");
  assert.match(app.element("activity-log-list").innerHTML, /Matched title/);
});

test("technical auto-block remains manually selectable and the row explains the bounded attempts", () => {
  const app = application(); showSearch(app, [selectable("blocked-auto", {status: "error", technicalFailures: 3, autoBlocked: true, selectionEligible: true})]);
  assert.match(app.element("music-search-list").innerHTML, /נעצר אחרי 3 ניסיונות/);
  app.chooseSong("blocked-auto"); app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["blocked-auto"], requestKey: "opaque-artist-request"});
  assert.equal(batchCommands(app, "resolveDuplicate").length, 0);
});

test("editable title exclusions persist by array value while an older acknowledgement preserves newer chip edits", () => {
  const app = application();
  assert.equal(app.element("excluded-word-remove-0"), null, "Examples must not become preset exclusions");
  app.edit("excluded-word-input", " לייב "); app.click("excluded-word-add");
  app.edit("excluded-word-input", "ווקאלי"); app.key("excluded-word-input", "Enter");
  app.click("save-settings"); const first = copy(app.savedPayload());
  assert.deepEqual(first.excludedTitleWords, ["לייב", "ווקאלי"]);
  app.click("excluded-word-remove-0"); app.edit("excluded-word-input", "Live Show"); app.click("excluded-word-add");
  app.publish({settings: first});
  assert.equal(app.element("save-settings").classList.contains("dirty"), true);
  app.click("save-settings");
  assert.deepEqual(app.savedPayload().excludedTitleWords, ["ווקאלי", "Live Show"]);
  app.publish({settings: copy(app.savedPayload())});
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  const chip = app.element("excluded-word-remove-1"); app.publish({stats: {todayBytes: 3}});
  assert.equal(app.element("excluded-word-remove-1"), chip, "Unchanged snapshots retain chip controls and focus");
  app.edit("excluded-word-input", "  Choir   Live  "); app.click("save-settings");
  assert.deepEqual(app.savedPayload().excludedTitleWords, ["ווקאלי", "Live Show", "Choir   Live"], "Saving also commits an unfinished valid term without altering its display spelling");
});

test("title exclusions reject semantic duplicates, blank terms and over-limit input with the older-WebView regex fallback", () => {
  for (const legacyRegex of [false, true]) {
    const app = application(undefined, {legacyRegex});
    app.edit("excluded-word-input", "לַיְיב"); app.click("excluded-word-add");
    app.edit("excluded-word-input", "לייב"); app.click("excluded-word-add");
    assert.equal(app.element("excluded-word-remove-1"), null); assert.match(app.element("excluded-word-error").textContent, /כבר נמצאים/);
    app.edit("excluded-word-input", "LIVE-SHOW"); app.click("excluded-word-add");
    app.edit("excluded-word-input", "live show"); app.click("excluded-word-add");
    assert.equal(app.element("excluded-word-remove-2"), null);
    app.edit("excluded-word-input", "! ?"); app.click("excluded-word-add"); assert.match(app.element("excluded-word-error").textContent, /אותיות או ספרות/);
    app.edit("excluded-word-input", "x".repeat(65)); app.click("excluded-word-add"); assert.match(app.element("excluded-word-error").textContent, /64/);
    app.edit("excluded-word-input", "");
    app.click("save-settings"); assert.equal(app.savedPayload().excludedTitleWords.length, 2);
    app.publish({settings: {...app.savedPayload(), excludedTitleWords: Array.from({length: 100}, (_, i) => "term " + i)}});
    // This publication differs from the pending save, so settle that acknowledgement
    // before testing a clean external configuration update.
    app.publish({settings: app.savedPayload()});
    app.publish({settings: {...app.savedPayload(), excludedTitleWords: Array.from({length: 100}, (_, i) => "term " + i)}});
    assert.equal(app.element("excluded-word-add").disabled, true);
    app.edit("excluded-word-input", "one more"); app.click("excluded-word-add"); assert.match(app.element("excluded-word-error").textContent, /100/);
    assert.equal(app.element("excluded-word-remove-100"), null);
  }
});

test("an update title exclusion is visible in manual search but never blocks the intentional selected download", () => {
  const app = application();
  app.publish({settings: {excludedTitleWords: ["לייב"], treeUri: "content://fixture/music"}});
  showSearch(app, [selectable("live-song", {title: "שיר לייב", updateBlockedByWord: "לייב", selectionEligible: true})]);
  assert.match(app.element("music-search-list").innerHTML, /מסונן מעדכונים: לייב/);
  app.chooseSong("live-song"); app.click("search-download-selected");
  assert.deepEqual(batchCommands(app)[0].payload, {ids: ["live-song"], requestKey: "opaque-artist-request"});
});

test("word-filtered totals remain separate from the update count and are explained in existing range/source text", () => {
  const app = application();
  app.publish({catalogInfo: catalogInfo(2, {wordFilteredCount: 3, totalAvailable: 5}),
    sources: [{id: "nigun", status: "ok", matchingCount: 2, eligibleCount: 2, wordFilteredCount: 3}]});
  assert.equal(app.element("catalog-count").textContent, "2 שירים");
  assert.match(app.element("catalog-range-note").textContent, /3 שירים סוננו לפי המילים/);
  assert.match(app.element("source-counts-nigun").textContent, /^2 שירים בטווח שנבחר.*3 שירים סוננו לפי המילים/);
});

test("home shows both download volumes and only warns above 75 percent for active limits", () => {
  const app = application();
  for (const mode of ["daily", "monthly", "both", "none"]) {
    app.publish({settings: {quotaMode: mode, dailyLimitMb: 4, monthlyLimitMb: 5},
      stats: {todayBytes: 3 * 1048576, monthBytes: 4 * 1048576, dailyLimitBytes: 4 * 1048576, monthlyLimitBytes: 5 * 1048576, downloadedThisMonth: 17}});
    assert.equal(app.element("daily-quota-fields").hidden, !["daily","both"].includes(mode));
    assert.equal(app.element("monthly-quota-fields").hidden, !["monthly","both"].includes(mode));
    assert.equal(app.element("daily-quota-warning").hidden, true);
    assert.equal(app.element("monthly-usage").hidden, !["monthly","both"].includes(mode));
    assert.equal(app.element("monthly-quota-fill").style.width, "80%");
    assert.equal(app.element("quota-fill").style.width, "75%");
    assert.equal(app.element("downloaded-month-count").textContent, "17");
  }
  app.publish({settings:{quotaMode:"daily",dailyLimitMb:4},stats:{todayBytes:4*1048576,dailyLimitBytes:4*1048576}});
  assert.equal(app.element("daily-quota-warning").hidden, false);
});

 test("monthly quota input converts GB to the existing MB storage and saves a Gregorian renewal day", () => {
  const app = application();
  app.publish({settings: {dateMode:"recent", quotaMode:"both", dailyLimitMb:500, monthlyLimitMb:5120, quotaResetDay:15}});
  assert.equal(app.element("monthlyLimitMb").value, "5");
  assert.equal(app.element("quotaResetDay").value, "15");
  assert.equal(app.element("quotaCalendar"), null);
  app.edit("monthlyLimitMb", "12.5"); app.edit("quotaResetDay", "23"); app.click("save-settings");
  const saved = app.savedPayload();
  assert.equal(saved.monthlyLimitMb, 12800); assert.equal(saved.dailyLimitMb, 500); assert.equal(saved.quotaResetDay, 23);
  app.publish({settings:saved}); assert.equal(app.element("monthlyLimitMb").value,"12.5");
  const count=batchCommands(app,"saveSettings").length;
  app.edit("quotaResetDay","32"); app.click("save-settings"); assert.equal(batchCommands(app,"saveSettings").length,count);
});

 test("completed edits save automatically and general and download quotas stay independent", () => {
  const app = application(); app.edit("generalMonthlyLimitMb", "7.5", "change");
  app.flushAutoSave(); assert.equal(app.savedPayload().generalMonthlyLimitMb,7680); assert.equal(app.savedPayload().dailyLimitMb,500);
  app.publish({settings:app.savedPayload()}); app.edit("maxFileMb","30","change"); app.flushAutoSave();
  assert.equal(app.savedPayload().maxFileMb,30);
});

 test("skipped duplicate candidates are never library or home results", () => {
  const app = application();
  const skipped = selectable("skipped-music", {title:"Skipped recording", status:"duplicate", localUri:"content://fixture/other"});
  const saved = selectable("saved-music", {title:"Saved recording",status:"downloaded",localUri:"content://fixture/saved"});
  app.publish({songs:[skipped,saved],history:[skipped,saved]});
  assert.doesNotMatch(app.element("catalog-list").innerHTML,/Skipped recording/);
  app.navigate("library");
  assert.doesNotMatch(app.element("library-list").innerHTML,/Skipped recording/);
  assert.match(app.element("library-list").innerHTML,/Saved recording/);
});


test("Home uses the short delivery summary sent by Android and retains messages from older installs", () => {
  const app = application();
  const saved = "נשמרו 3 שירים חדשים", skipped = ". דילגנו על 4 שירים שכבר קיימים";
  for (const [phase, message, homeMessage, expected] of [
    ["done", saved + skipped, undefined, saved],
    ["partial", saved + skipped + ". 2 הורדות לא הצליחו. אפשר לנסות שוב", saved + ". פרטי הכשל ביומן הפעילות."],
    ["quota", saved + skipped, saved + ". אין מספיק נפח במכסה להמשך ההורדה."],
    ["error", "אין גישה לתיקייה. בחרו אותה מחדש"]
  ]) {
    app.publish({sync: {running: false, phase, message, homeMessage}});
    assert.equal(app.element("hero-message").textContent, expected ?? homeMessage ?? message);
  }
});


test("continuous update UI shows future wording, explicit folder and measured pending size without a library size", () => {
 const app=application();
 app.publish({settings:{continuousUpdates:true,dateMode:"new",treeUri:"content://fixture/music",treeName:"Music"},catalogInfo:catalogInfo(1,{matchingCount:1,eligibleCount:1,eligibleBytes:3145728,unknownSizeCount:0,rangeStart:1700000000000,rangeEnd:1800000000000})});
 assert.match(app.element("catalog-range-note").textContent,/עדכונים עתידיים בלבד/);
 assert.doesNotMatch(app.element("catalog-range-note").textContent,/טווח העדכון השמור/);
 assert.match(app.element("folder-banner-title").textContent,/תיקיית שמירה: Music/);
 assert.match(app.element("catalog-pending-size").textContent,/3 MB/);
});


test("all search boxes can be cleared with one click", () => {
  const app = application();
  for (const [tab,id] of [["search","music-search-query"],["library","library-search"],["journal","activity-log-search"]]) {
    app.navigate(tab); app.edit(id, "Example");
    app.click(id + "-clear"); assert.equal(app.element(id).value, "");
  }
});

test("data graphics reflect the actual numbers and settings details hide the root branding", () => {
  const app=application();
  app.publish({stats:{todayBytes:100,monthBytes:400,downloadedCount:20,downloadedThisMonth:5}});
  assert.equal(app.element("today-graphic-fill").style.width,"25%");
  assert.equal(app.element("month-graphic-fill").style.width,"100%");
  assert.equal(app.element("library-month-graphic-fill").style.width,"25%");
  assert.equal(app.element("library-summary-month-fill").style.width,"25%");
  assert.equal(app.element("library-summary-total-fill").style.width,"100%");
  app.publish({stats:{todayBytes:0,monthBytes:0,downloadedCount:0,downloadedThisMonth:0}});
  assert.equal(app.element("today-graphic-fill").style.width,"0%");
  app.navigate("settings");
  assert.equal(app.element("settings-brand-footer").hidden,false);
});

 test("manual search progress never replaces the home update state", () => {
  const app = application(); app.navigate("search");
  app.publish({sync:{running:false,phase:"done",message:"עדכון קודם"},operationBusy:true,searchActive:true,
    searchInfo:searchInfo({status:"running",total:1,message:"סורק מקור בדיקה"}),searchSongs:[selectable("partial")]});
  assert.equal(app.element("hero-message").textContent,"עדכון קודם");
  assert.equal(app.element("sync-progress-wrap").hidden,true);
  assert.equal(app.element("main-sync-button").dataset.action,"sync");
  assert.equal(app.element("main-sync-button").disabled,true);
  assert.equal(app.element("music-search-stop").hidden,false);
  assert.equal(app.element("music-search-status").textContent,"סורק מקור בדיקה");
});


test("late file sizes fill existing search rows without blocking search selection or affecting the home", () => {
  const app = application(); app.navigate("search");
  const info = searchInfo({status:"complete",total:1,returned:1,message:"נמצא שיר אחד"});
  const sizes = {requestKey:info.requestKey,total:1,checked:0,active:true};
  app.publish({sync:{running:false,phase:"done",message:"עדכון קודם"},operationBusy:false,searchActive:false,
    searchInfo:info,searchSizes:sizes,searchSongs:[selectable("partial",{size:0})]});
  assert.equal(app.element("music-search-size-status").hidden,false);
  assert.equal(app.element("music-search-submit").disabled,false);
  assert.equal(app.element("main-sync-button").disabled,false);
  assert.match(app.element("music-search-list").innerHTML,/נפח טרם ידוע/);
  app.chooseSong("partial");
  assert.equal(app.element("search-download-selected").disabled,false);
  app.publish({searchInfo:info,searchSizes:{...sizes,checked:1,active:false},searchSongs:[selectable("partial",{size:2097152})]});
  assert.equal(app.element("music-search-size-status").hidden,true);
  assert.doesNotMatch(app.element("music-search-list").innerHTML,/נפח טרם ידוע/);
  assert.equal(app.element("search-download-selected").disabled,false);
  assert.equal(app.element("hero-message").textContent,"עדכון קודם");
});


test("clearing a search field does not focus it or launch a search", () => {
  const app=application(); app.navigate("search");
  app.edit("music-search-query","Example"); app.click("music-search-query-clear");
  assert.equal(app.element("music-search-query").value,"");
  assert.notEqual(app.focusedId(),"music-search-query");
  assert.equal(batchCommands(app,"searchSongs").length,0);
});
test("result source details omit disabled providers and reset clears current view", () => {
  const app=application(); showSearch(app,[selectable("visible")]);
  app.publish({searchSources:[{id:"nigun",label:"Enabled",status:"ok",count:1},{id:"drive",label:"Disabled provider",status:"disabled",count:0}]});
  assert.match(app.element("music-search-sources").innerHTML,/Enabled/);
  assert.doesNotMatch(app.element("music-search-sources").innerHTML,/Disabled provider/);
  app.click("music-search-clear-results");
  assert.equal(app.commands.at(-1).action,"clearSearch");
  assert.doesNotMatch(app.element("music-search-list").innerHTML,/data-search-select="visible"/);
});


test("result rows show one native preferred copy and disclose alternate file details", () => {
  const app=application();
  showSearch(app,[selectable("preferred",{title:"Preferred",sizeEstimate:2097152,durationMs:120000,catalogAlternatives:[{id:"other",source:"bot",title:"Alternate",size:1048576,durationMs:120000}]})]);
  const html=app.element("music-search-list").innerHTML;
  assert.equal((html.match(/<article class="song-row/g)||[]).length,1);
  assert.match(html,/song-alternatives/);
  assert.match(html,/Alternate/);
  assert.doesNotMatch(html,/data-search-select="other"/);
  assert.match(html,/class="song-file-facts"/);
  assert.match(html,/dir="rtl"/);
});
