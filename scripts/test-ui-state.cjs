/* Runs the shipped app.js with a small non-rendering DOM adapter and an asynchronous
 * native bridge fixture. This checks real event/state behavior, not layout or Android. */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const test = require("node:test");

const assets = path.join(__dirname, "../app/src/main/assets");
const html = fs.readFileSync(path.join(assets, "index.html"), "utf8");
const script = fs.readFileSync(path.join(assets, "app.js"), "utf8");
const copy = value => JSON.parse(JSON.stringify(value));

function application(queryReply) {
  const elements = [], handlers = new Map(), timers = new Map();
  const commands = [], queries = [];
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
  class Element {
    constructor(tagName, attrs = {}) {
      this.tagName = tagName; this.attrs = attrs; this.dataset = {};
      this.classes = new Set((attrs.class || "").split(/\s+/).filter(Boolean));
      this.listeners = new Map(); this.children = new Map(); this.childNodes = [];
      this.type = attrs.type || ""; this.min = attrs.min || ""; this.max = attrs.max || "";
      this.value = attrs.value || ""; this.checked = false; this.hidden = Object.hasOwn(attrs, "hidden");
      this.textContent = ""; this.innerHTML = ""; this.style = {};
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
    get scrollHeight() { return this.childNodes.length === 2 ? 3 : 0; }
    setAttribute(name, value) { this.attrs[name] = String(value); }
    getAttribute(name) { return this.attrs[name] ?? null; }
    removeAttribute(name) { delete this.attrs[name]; }
    addEventListener(name, callback) {
      if (!this.listeners.has(name)) this.listeners.set(name, []);
      this.listeners.get(name).push(callback);
    }
    dispatch(name) {
      const event = {target: this, preventDefault() {}};
      for (const handler of this.listeners.get(name) || []) handler(event);
      if (name === "click") for (const handler of handlers.get(name) || []) handler(event);
    }
    closest(selector) { return matches(this, selector) ? this : null; }
    querySelector(selector) {
      if (!this.children.has(selector)) this.children.set(selector, new Element(selector));
      return this.children.get(selector);
    }
    appendChild(child) { this.childNodes.push(child); return register(child); }
    removeChild(child) { this.childNodes = this.childNodes.filter(value => value !== child); }
    insertAdjacentElement(_, child) { return register(child); }
    focus() {}
    showModal() { this.open = true; }
    close() { this.open = false; }
  }
  for (const tag of html.matchAll(/<([a-z][\w-]*)\b([^<>]*?)>/g)) {
    const attrs = {};
    for (const attr of tag[2].matchAll(/([\w-]+)(?:\s*=\s*"([^"]*)")?/g)) attrs[attr[1]] = attr[2] || "";
    register(new Element(tag[1], attrs));
  }
  const document = {
    hidden: false,
    getElementById: id => elements.find(element => element.id === id) || null,
    querySelector: selector => elements.find(element => matches(element, selector)) || null,
    querySelectorAll: selector => elements.filter(element => matches(element, selector)),
    createElement: tag => new Element(tag),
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
    catalogInfo: {query: "", total: 0, returned: 0, truncated: false},
    historyInfo: {query: "", total: 0, returned: 0, truncated: false},
  };
  const window = {
    scrollY: 0, scrollTo() {}, confirm: () => true,
    Native: {
      command: (action, payload) => commands.push({action, payload: JSON.parse(payload)}),
      snapshot: () => JSON.stringify(snapshot),
      snapshotWithQueries: (catalogQuery, libraryQuery) => {
        queries.push([catalogQuery, libraryQuery]);
        return JSON.stringify({...copy(snapshot),
          catalogInfo: {...snapshot.catalogInfo, query: catalogQuery},
          historyInfo: {...snapshot.historyInfo, query: libraryQuery},
          ...(queryReply ? queryReply(catalogQuery, libraryQuery) : {}),
        });
      },
    },
  };
  vm.runInNewContext(script, {window, document, console,
    setTimeout: (fn, delay) => { timers.set(++timerId, {fn, delay}); return timerId; },
    clearTimeout: id => timers.delete(id), setInterval: () => 0,
  }, {filename: "app.js"});
  return {
    element: id => document.getElementById(id), commands, queries,
    edit(id, value, event = "input") { const element = document.getElementById(id); element.value = value; element.dispatch(event); },
    click(id) { document.getElementById(id).dispatch("click"); },
    navigate(tab) { document.querySelector('[data-tab="' + tab + '"]').dispatch("click"); },
    dateMode(mode) { document.querySelector('[data-date-mode="' + mode + '"]').dispatch("click"); },
    publish(next) { snapshot = {...snapshot, ...copy(next)}; window.onNativeState(copy(snapshot)); },
    flushSearch() {
      for (const [id, timer] of [...timers]) if (timer.delay === 250) { timers.delete(id); timer.fn(); }
    },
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

test("a valid explicit range saves despite an unfinished hidden days field", () => {
  const app = application();
  app.edit("lookbackDays", ""); app.dateMode("range");
  app.edit("dateFrom", "2026-01-01"); app.edit("dateTo", "2026-01-31");
  app.click("save-settings");
  const saved = app.savedPayload();
  assert.equal(saved.dateMode, "range");
  assert.equal(saved.lookbackDays, 30);
  assert.equal(saved.dateFrom, "2026-01-01");
  assert.equal(saved.dateTo, "2026-01-31");
  app.publish({settings: saved});
  assert.equal(app.element("save-settings").classList.contains("dirty"), false);
  const saves = app.commands.filter(command => command.action === "saveSettings").length;
  app.dateMode("recent"); app.edit("lookbackDays", ""); app.click("save-settings");
  assert.equal(app.commands.filter(command => command.action === "saveSettings").length, saves);
});

test("native unavailable reason blocks retry, while saved and manually selected dates remain usable", () => {
  const app = application();
  app.publish({songs: [
    {id: "blocked", title: "Blocked", source: "drive", status: "error", downloadBlockedReason: "המקור כבוי"},
    {id: "manual", title: "Manual", source: "nigun", date: 1, status: "excluded"},
    {id: "saved", title: "Saved", status: "downloaded", localUri: "content://fixture/song", downloadBlockedReason: "הקובץ כבר נשמר"},
  ]});
  const rendered = app.element("catalog-list").innerHTML;
  assert.match(rendered, /המקור כבוי/);
  assert.doesNotMatch(rendered, /data-song-id="blocked"/);
  assert.match(rendered, /data-song-action="download" data-song-id="manual"/);
  assert.match(rendered, /data-song-action="openFile" data-song-id="saved"/);
});

test("debounced native search can return a song absent from the current page", () => {
  const archived = {id: "deep-result", title: "Deep archive", status: "new"};
  const app = application(query => query === "Deep" ? {
    songs: [archived], catalogInfo: {query, total: 1, returned: 1, truncated: false},
  } : {});
  const initialQueries = app.queries.length;
  app.edit("catalog-search", "Deep");
  assert.equal(app.queries.length, initialQueries);
  app.flushSearch();
  assert.deepEqual(app.queries.at(-1), ["Deep", ""]);
  assert.match(app.element("catalog-list").innerHTML, /data-song-id="deep-result"/);
  app.publish({songs: [], catalogInfo: {query: "", total: 0, returned: 0, truncated: false}, stats: {downloadedCount: 7}});
  assert.match(app.element("catalog-list").innerHTML, /data-song-id="deep-result"/);
  assert.equal(app.element("downloaded-count").textContent, "7");
  assert.equal(app.pendingSearches(), 1);
});

test("library navigation queries only its active scope and discloses the native cap", () => {
  const app = application((catalogQuery, libraryQuery) => libraryQuery === "older" ? {
    history: Array.from({length: 1500}, (_, i) => ({id: "older-" + i, title: "older " + i, status: "downloaded", localUri: "content://fixture/older/" + i})),
    historyInfo: {query: libraryQuery, total: 2001, returned: 1500, truncated: true},
  } : {});
  app.edit("catalog-search", "catalog query");
  app.edit("library-search", "older");
  app.navigate("library");
  assert.deepEqual(app.queries.at(-1), ["", "older"]);
  const note = app.element("library-search-note");
  assert.equal(note.hidden, false);
  assert.match(note.textContent, /1,500 מתוך 2,001/);
});

test("query clamp agrees with the native bridge and clear immediately reloads", () => {
  const app = application();
  app.edit("catalog-search", "x".repeat(300)); app.flushSearch();
  assert.equal(app.queries.at(-1)[0].length, 256);
  assert.equal(app.pendingSearches(), 0);
  app.click("clear-catalog-search");
  assert.deepEqual(app.queries.at(-1), ["", ""]);
});
