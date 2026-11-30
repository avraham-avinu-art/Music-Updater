(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const defaults = {
    autoEnabled: false,
    wifiOnly: true,
    chargingOnly: false,
    windowStart: "01:00",
    windowEnd: "07:00",
    dailyLimitMb: 500,
    lookbackDays: 30,
    dateMode: "recent",
    dateFrom: "",
    dateTo: "",
    includeUndated: false,
    folderMode: "gregorian",
    sourceNigun: true,
    sourceNews: true,
    sourceBot: true,
    driveEnabled: false,
    driveFolderUrl: "",
    driveApiKey: "",
    driveRecursive: false,
    treeUri: "",
    treeName: "",
  };
  let state = {
    settings: Object.assign({}, defaults),
    stats: {},
    sync: {},
    songs: [],
    history: [],
    sources: [],
  };
  let activeTab = "home",
    filter = "all",
    dirty = false,
    hydrated = false,
    dateMode = "recent";
  let catalogLimit = 40,
    libraryLimit = 40,
    toastTimer = 0,
    pendingSave = false,
    pendingSaveAt = 0;
  let pendingSettings = null;
  let confirmCallback = null,
    savedScroll = {},
    lastCatalogSignature = "",
    lastLibrarySignature = "";
  const sourceLabels = {
    nigun: "שיר חדש",
    news: "חדשות המוזיקה",
    bot: "שיר בוט",
    drive: "Google Drive",
    local: "מהתיקייה שלך",
  };
  const downloadStates = new Set([
    "downloaded",
    "complete",
    "completed",
    "saved",
    "local",
    "existing",
  ]);
  const busyStates = new Set(["downloading", "queued", "pending", "running"]);
  const duplicateStates = new Set(["duplicate", "skipped", "exists"]);
  const icon = (name, className) =>
    "<svg" +
    (className ? ' class="' + className + '"' : "") +
    ' aria-hidden="true"><use href="#i-' +
    name +
    '"/></svg>';
  const escape = (value) =>
    String(value == null ? "" : value).replace(
      /[&<>"']/g,
      (ch) =>
        ({
          "&": "&amp;",
          "<": "&lt;",
          ">": "&gt;",
          '"': "&quot;",
          "'": "&#39;",
        })[ch],
    );
  const normalize = (s) =>
    String(s || "")
      .normalize("NFKD")
      .replace(/[\u0591-\u05c7]/g, "")
      .toLocaleLowerCase()
      .trim();
  function bytes(value) {
    let n = Math.max(0, Number(value) || 0);
    if (n >= 1073741824)
      return {
        number: (n / 1073741824).toFixed(n >= 10737418240 ? 0 : 1),
        unit: "GB",
      };
    return {
      number: n === 0 ? "0" : (n / 1048576).toFixed(n < 10485760 ? 1 : 0),
      unit: "MB",
    };
  }
  function formatBytes(value) {
    const b = bytes(value);
    return b.number + " " + b.unit;
  }
  function nativeAvailable() {
    return window.Native && typeof window.Native.command === "function";
  }
  function command(action, payload) {
    if (!nativeAvailable()) {
      if (action !== "refresh")
        message("הפעולה זמינה מתוך אפליקציית Android.", false);
      return;
    }
    try {
      window.Native.command(action, JSON.stringify(payload || {}));
    } catch (error) {
      message("לא ניתן להשלים את הפעולה. נסו שוב.", true);
    }
  }
  function message(text, error) {
    const toast = $("toast");
    clearTimeout(toastTimer);
    toast.classList.toggle("error", !!error);
    toast.querySelector("span").textContent = String(text || "");
    toast
      .querySelector("svg use")
      .setAttribute("href", "#i-" + (error ? "error" : "check"));
    toast.hidden = false;
    toastTimer = setTimeout(
      () => {
        toast.hidden = true;
      },
      error ? 9000 : 5000,
    );
  }
  window.onNativeMessage = function (text, error) {
    if (error && pendingSave) {
      pendingSave = false;
      pendingSettings = null;
      markDirty(true);
    }
    message(text, error);
  };
  function parseDate(value) {
    if (!value) return null;
    let v = value;
    if (typeof v === "number" && v < 100000000000) v *= 1000;
    const d = new Date(v);
    return isNaN(d.getTime()) ? null : d;
  }
  function dateLabel(value) {
    const d = parseDate(value);
    if (!d) return "ללא תאריך";
    try {
      return d.toLocaleDateString("he-IL", {
        day: "numeric",
        month: "short",
        year: "numeric",
      });
    } catch (_) {
      return d.getDate() + "/" + (d.getMonth() + 1) + "/" + d.getFullYear();
    }
  }
  function syncLabel(value) {
    const d = parseDate(value);
    if (!d) return "טרם בוצע עדכון";
    return (
      "עדכון אחרון: " +
      dateLabel(value) +
      ", " +
      d.toLocaleTimeString("he-IL", { hour: "2-digit", minute: "2-digit" })
    );
  }
  function statusOf(song) {
    return String(song.status || "").toLowerCase();
  }
  function isSaved(song) {
    return !!song.localUri || downloadStates.has(statusOf(song));
  }
  function isDuplicate(song) {
    return duplicateStates.has(statusOf(song));
  }
  function statusMarkup(song) {
    const status = statusOf(song);
    if (
      (song.error && status !== "excluded" && status !== "deferred_quota") ||
      status === "failed" ||
      status === "error"
    )
      return (
        '<span class="song-meta error" title="' +
        escape(song.error) +
        '">' +
        icon("error") +
        escape(
          song.error
            ? String(song.error).slice(0, 90)
            : "ההורדה לא הושלמה — אפשר לנסות שוב",
        ) +
        "</span>"
      );
    if (status === "excluded")
      return (
        '<span class="song-meta">' +
        icon("date") +
        (song.date ? "מחוץ לטווח התאריכים" : "ללא תאריך · לא נכלל בעדכון") +
        "</span>"
      );
    if (status === "deferred_quota")
      return (
        '<span class="song-meta">' +
        icon("clock") +
        "ממתין למכסה היומית הבאה</span>"
      );
    if (isDuplicate(song))
      return (
        '<span class="song-meta duplicate">' +
        icon("shield") +
        "זוהה עותק קיים</span>"
      );
    if (isSaved(song))
      return (
        '<span class="song-meta success">' +
        icon("check") +
        "נשמר במכשיר" +
        (song.size ? " · " + escape(formatBytes(song.size)) : "") +
        "</span>"
      );
    if (busyStates.has(status))
      return (
        '<span class="song-meta">' +
        icon("clock") +
        (status === "downloading" ? "מורידים למכשיר…" : "ממתין להורדה") +
        "</span>"
      );
    return (
      '<span class="song-meta">' +
      escape(dateLabel(song.date)) +
      (song.size
        ? " · <bdi>" + escape(formatBytes(song.size)) + "</bdi>"
        : "") +
      "</span>"
    );
  }
  function songRow(song, index) {
    const saved = isSaved(song),
      busy = busyStates.has(statusOf(song)),
      duplicate = isDuplicate(song),
      excluded = statusOf(song) === "excluded";
    const action = saved
      ? "openFile"
      : busy || duplicate || excluded
        ? ""
        : "download";
    const actionIcon = saved
      ? "play"
      : busy
        ? "refresh"
        : duplicate
          ? "check"
          : excluded
            ? "date"
            : "down";
    let artist = song.artist || sourceLabels[song.source] || "מוזיקה חדשה";
    if (song.artist && sourceLabels[song.source])
      artist += " · " + sourceLabels[song.source];
    return (
      '<article class="song-row"><span class="song-art tone-' +
      (index % 5) +
      '">' +
      icon("music") +
      '</span><div class="song-copy"><h3 class="song-title" title="' +
      escape(song.title) +
      '" dir="auto">' +
      escape(song.title || "קובץ מוזיקה") +
      '</h3><p class="song-subtitle" dir="auto">' +
      escape(artist) +
      "</p>" +
      statusMarkup(song) +
      '</div><button class="song-action ' +
      (saved
        ? "open"
        : busy
          ? "working"
          : duplicate || excluded
            ? "muted"
            : "") +
      '" ' +
      (action
        ? 'data-song-action="' +
          action +
          '" data-song-id="' +
          escape(song.id) +
          '"'
        : "disabled") +
      ' aria-label="' +
      escape((saved ? "פתיחת " : "הורדת ") + (song.title || "השיר")) +
      '">' +
      icon(actionIcon) +
      "</button></article>"
    );
  }
  function empty(title, detail, symbol, action, actionLabel) {
    return (
      '<div class="empty-state"><span class="empty-art">' +
      icon(symbol || "music") +
      "</span><h3>" +
      escape(title) +
      "</h3><p>" +
      escape(detail) +
      "</p>" +
      (action
        ? '<button class="text-button" data-action="' +
          action +
          '">' +
          escape(actionLabel) +
          "</button>"
        : "") +
      "</div>"
    );
  }
  function renderCatalog(force) {
    const query = normalize($("catalog-search").value);
    const list = (state.songs || []).filter(
      (song) =>
        (!query ||
          normalize([song.title, song.artist, song.album].join(" ")).includes(
            query,
          )) &&
        (filter === "all" ||
          (filter === "new" &&
            !isSaved(song) &&
            !isDuplicate(song) &&
            statusOf(song) !== "excluded") ||
          (filter === "downloaded" && isSaved(song))),
    );
    const visible = list.slice(0, catalogLimit);
    const signature = JSON.stringify([
      visible,
      query,
      filter,
      state.sync.running,
      state.settings.treeUri,
    ]);
    $("catalog-count").textContent =
      (state.songs || []).length.toLocaleString("he-IL") + " שירים";
    $("catalog-more").hidden = list.length <= catalogLimit;
    $("clear-catalog-search").hidden = !query;
    if (!force && signature === lastCatalogSignature) return;
    lastCatalogSignature = signature;
    if (list.length) {
      $("catalog-list").innerHTML = visible.map(songRow).join("");
      $("catalog-list").classList.remove("screen-loading");
      return;
    }
    const loading = !!state.sync.running;
    $("catalog-list").classList.toggle("screen-loading", loading);
    if (query)
      $("catalog-list").innerHTML = empty(
        "לא נמצאו שירים",
        "נסו לחפש בשם אחר, או לבדוק שוב לאחר העדכון הבא.",
        "search",
      );
    else if (filter !== "all")
      $("catalog-list").innerHTML = empty(
        filter === "downloaded"
          ? "עוד אין הורדות כאן"
          : "אין שירים חדשים להורדה",
        "רשימת השירים תתעדכן אחרי בדיקת המקורות.",
        "music",
      );
    else if (loading)
      $("catalog-list").innerHTML = empty(
        "מחפשים את העדכונים שלך",
        "בודקים את המקורות לפי ההגדרות שבחרת.",
        "refresh",
      );
    else if (!state.settings.treeUri)
      $("catalog-list").innerHTML = empty(
        "מכאן המוזיקה מתחילה",
        "בחרו תיקייה לשמירה והפעילו עדכון. השירים הזמינים יוצגו כאן.",
        "music",
        "pickFolder",
        "בחירת תיקיית מוזיקה",
      );
    else
      $("catalog-list").innerHTML = empty(
        "הכול מוכן לעדכון הראשון",
        "הפעילו עדכון כדי לגלות שירים מהמקורות הפעילים, בטווח התאריכים שבחרתם.",
        "spark",
        "sync",
        "חיפוש מוזיקה חדשה",
      );
  }
  function renderLibrary(force) {
    const query = normalize($("library-search").value);
    let history = state.history || [];
    if (!history.length)
      history = (state.songs || []).filter(
        (song) => isSaved(song) || isDuplicate(song) || song.error,
      );
    const list = history.filter(
      (song) =>
        !query ||
        normalize([song.title, song.artist, song.album].join(" ")).includes(
          query,
        ),
    );
    const visible = list.slice(0, libraryLimit);
    const signature = JSON.stringify([visible, query]);
    $("library-more").hidden = list.length <= libraryLimit;
    $("library-total").textContent = (
      Number(state.stats.downloadedCount) || history.filter(isSaved).length
    ).toLocaleString("he-IL");
    if (!force && signature === lastLibrarySignature) return;
    lastLibrarySignature = signature;
    $("library-list").innerHTML = visible.length
      ? visible.map(songRow).join("")
      : empty(
          query ? "אין תוצאות לחיפוש" : "המקום לשירים שלך",
          query
            ? "נסו שם של שיר או של אמן אחר."
            : "אחרי ההורדה הראשונה, השירים והפעילות יופיעו כאן. אפשר גם לסרוק תיקייה קיימת.",
          query ? "search" : "library",
          query ? "" : "indexFolder",
          "סריקת תיקיית המוזיקה",
        );
  }
  function renderSummary() {
    const sync = state.sync || {},
      settings = state.settings || defaults,
      stats = state.stats || {};
    const running = !!sync.running,
      folderSet = !!settings.treeUri;
    document.body.classList.toggle("is-running", running);
    $("top-status").textContent = running ? "העדכון בפעולה" : "ישירות למכשיר";
    $("hero-label").textContent = running
      ? "מסנכרנים את המוזיקה שלך"
      : settings.autoEnabled
        ? "העדכון האוטומטי פעיל"
        : "מוכנים למוזיקה חדשה";
    $("hero-title").innerHTML = running
      ? "מוזיקה חדשה.<br>בדרך למכשיר."
      : folderSet
        ? "העדכונים שלך,<br>במרחק נגיעה."
        : "העדכון הבא שלך<br>מתחיל כאן.";
    $("hero-message").textContent = running
      ? sync.message || "בודקים את המקורות ומכינים את ההורדות…"
      : sync.message && sync.phase && sync.phase !== "idle"
        ? sync.message
        : folderSet
          ? "נבדוק את המקורות, נשמור על המכסה ונוריד רק את מה שחדש עבורך."
          : "בוחרים תיקייה, מגדירים מה להוריד — והמוזיקה מגיעה ישר למכשיר.";
    $("sync-progress-wrap").hidden = !running;
    const progress = Math.max(0, Math.min(100, Number(sync.progress) || 0));
    $("sync-progress").style.width = progress + "%";
    $("sync-progress").classList.toggle(
      "indeterminate",
      running && !progress && !sync.total,
    );
    $("sync-progress-label").textContent =
      sync.phase === "downloading"
        ? "שומרים את המוזיקה"
        : sync.phase === "indexing"
          ? "סורקים קבצים קיימים"
          : "בודקים עדכונים";
    $("sync-progress-value").textContent = sync.total
      ? (Number(sync.done) || 0) + " / " + sync.total
      : progress
        ? Math.round(progress) + "%"
        : "";
    const button = $("main-sync-button");
    button.dataset.action = running ? "stop" : "sync";
    button
      .querySelector("svg:first-child use")
      .setAttribute("href", running ? "#i-stop" : "#i-down");
    button.querySelector("span").textContent = running
      ? "עצירת העדכון"
      : "עדכון עכשיו";
    $("last-sync-text").innerHTML =
      icon(sync.lastSync ? "clock" : "shield") +
      escape(
        sync.lastSync ? syncLabel(sync.lastSync) : "עם הגנה מפני הורדות כפולות",
      );
    const b = bytes(stats.todayBytes);
    $("today-amount").textContent = b.number;
    $("today-unit").textContent = b.unit;
    const limit =
      Number(stats.dailyLimitBytes) || Number(settings.dailyLimitMb) * 1048576;
    const ratio =
      limit > 0
        ? Math.min(
            100,
            Math.max(0, ((Number(stats.todayBytes) || 0) / limit) * 100),
          )
        : 0;
    $("quota-fill").style.width = ratio + "%";
    $("quota-fill").classList.toggle("full", ratio >= 100);
    $("quota-caption").textContent = "מתוך " + formatBytes(limit) + " ביום";
    $("downloaded-count").textContent = (
      Number(stats.downloadedCount) || 0
    ).toLocaleString("he-IL");
    $("duplicate-caption").textContent =
      Number(stats.duplicateCount) > 0
        ? Number(stats.duplicateCount).toLocaleString("he-IL") +
          " כפילויות נחסכו"
        : "כל שיר, פעם אחת";
    $("folder-banner-title").textContent = folderSet
      ? settings.treeName || "תיקיית המוזיקה נבחרה"
      : "איפה לשמור את המוזיקה?";
    $("folder-banner-subtitle").textContent = folderSet
      ? "תיקיית השמירה שלך · לחיצה לשינוי"
      : "בחירת תיקייה במכשיר או בכרטיס הזיכרון";
    $("settings-folder").textContent = folderSet
      ? settings.treeName || "תיקייה נבחרה"
      : "עדיין לא נבחרה תיקייה";
  }
  function renderSources() {
    const lookup = {};
    (Array.isArray(state.sources)
      ? state.sources
      : Object.values(state.sources || {})
    ).forEach((source) => {
      if (source && source.id) lookup[source.id] = source;
    });
    ["nigun", "news", "bot", "drive"].forEach((id) => {
      const card = document.querySelector('[data-source-id="' + id + '"]');
      const el = document.querySelector('[data-source-status="' + id + '"]');
      const source = lookup[id];
      const enabled =
        !!state.settings[
          id === "drive"
            ? "driveEnabled"
            : "source" + id[0].toUpperCase() + id.slice(1)
        ];
      const status = String((source && source.status) || "");
      card.classList.remove("good", "bad", "partial", "disabled");
      if (!enabled) {
        card.classList.add("disabled");
        el.textContent = "המקור כבוי";
      } else if (
        source &&
        (status === "error" || status === "failed" || source.error)
      ) {
        card.classList.add("bad");
        el.textContent =
          source.message || source.error || "לא ניתן לקרוא את המקור כעת";
      } else if (source && status === "partial") {
        card.classList.add("partial");
        el.textContent = source.message || "נקרא חלק מהמקור בלבד";
      } else if (
        source &&
        (status === "ok" || status === "success" || source.lastSuccess)
      ) {
        card.classList.add("good");
        el.textContent =
          source.message ||
          (Number(source.count) || 0).toLocaleString("he-IL") +
            " שירים בבדיקה האחרונה";
      } else
        el.textContent =
          (source && source.message) ||
          (id === "drive" && !state.settings.driveFolderUrl
            ? "טרם הוגדרה תיקייה"
            : "טרם בוצע עדכון");
    });
  }
  function updateDateMode() {
    document.querySelectorAll("[data-date-mode]").forEach((button) => {
      const selected = button.dataset.dateMode === dateMode;
      button.classList.toggle("selected", selected);
      button.setAttribute("aria-pressed", String(selected));
    });
    $("lookback-field").hidden = dateMode === "range";
    $("date-range-fields").hidden = dateMode !== "range";
  }
  function folderExample() {
    const mode = $("folderMode").value;
    let text = "המוזיקה שלי / ";
    const now = new Date();
    if (mode === "none") text += "שם השיר.mp3";
    else if (mode === "hebrew") {
      try {
        const label = new Intl.DateTimeFormat("he-IL-u-ca-hebrew", {
          month: "long",
          year: "numeric",
        }).format(now);
        text += label + " / שם השיר.mp3";
      } catch (_) {
        text += "חודש עברי / שם השיר.mp3";
      }
    } else
      text +=
        now.getFullYear() +
        "-" +
        String(now.getMonth() + 1).padStart(2, "0") +
        " / שם השיר.mp3";
    $("folder-example").querySelector("span").textContent = text;
  }
  function highlightQuota() {
    const value = Number($("dailyLimitMb").value);
    document.querySelectorAll("[data-quota]").forEach((button) => {
      const selected = Number(button.dataset.quota) === value;
      button.classList.toggle("selected", selected);
      button.setAttribute("aria-pressed", String(selected));
    });
  }
  function hydrateSettings() {
    const settings = Object.assign({}, defaults, state.settings);
    document.querySelectorAll("[data-setting]").forEach((input) => {
      const value = settings[input.dataset.setting];
      if (input.type === "checkbox") input.checked = !!value;
      else input.value = value == null ? "" : value;
    });
    dateMode = settings.dateMode === "range" ? "range" : "recent";
    updateDateMode();
    highlightQuota();
    folderExample();
    hydrated = true;
  }
  function markDirty(value) {
    dirty = value;
    document.querySelector(".unsaved-dot").hidden = !dirty;
    ["save-settings", "save-sources"].forEach((id) =>
      $(id).classList.toggle("dirty", dirty),
    );
    $("settings-save-note").textContent = dirty
      ? "יש שינויים שעדיין לא נשמרו."
      : "השינויים יחולו בעדכון הבא.";
    $("sources-save-note").textContent = dirty
      ? "יש שינויים שעדיין לא נשמרו."
      : "המקורות הפעילים ייכללו בעדכון הבא.";
    ["settings-save-note", "sources-save-note"].forEach((id) =>
      $(id).classList.toggle("dirty", dirty),
    );
  }
  function receive(next) {
    if (typeof next === "string") {
      try {
        next = JSON.parse(next);
      } catch (_) {
        return;
      }
    }
    if (!next || typeof next !== "object") return;
    state = Object.assign({}, state, next);
    state.settings = Object.assign({}, defaults, state.settings);
    if (pendingSave && pendingSettings) {
      const keys = Array.from(document.querySelectorAll("[data-setting]"))
        .map((input) => input.dataset.setting)
        .concat("dateMode");
      const saved = keys.every(
        (key) => state.settings[key] === pendingSettings[key],
      );
      if (saved) {
        pendingSave = false;
        pendingSettings = null;
        markDirty(false);
      } else if (Date.now() - pendingSaveAt > 15000) {
        pendingSave = false;
        pendingSettings = null;
        markDirty(true);
        message("השמירה עדיין לא אושרה. בדקו את ההגדרות ונסו שוב.", true);
      }
    }
    if (!hydrated || !dirty) hydrateSettings();
    renderSummary();
    renderSources();
    if (activeTab === "home") renderCatalog();
    if (activeTab === "library") renderLibrary();
  }
  window.onNativeState = receive;
  function poll() {
    if (
      document.hidden ||
      !window.Native ||
      typeof window.Native.snapshot !== "function"
    )
      return;
    try {
      receive(window.Native.snapshot());
    } catch (_) {
      /* A subsequent native snapshot can recover. */
    }
  }
  function saveSettings() {
    const settings = Object.assign({}, state.settings);
    let invalid = null;
    document.querySelectorAll("[data-setting]").forEach((input) => {
      if (input.type === "checkbox")
        settings[input.dataset.setting] = input.checked;
      else if (input.type === "number") {
        const value = Number(input.value);
        if (
          !Number.isFinite(value) ||
          value < Number(input.min) ||
          value > Number(input.max) ||
          !Number.isInteger(value)
        )
          invalid = input;
        settings[input.dataset.setting] = value;
      } else settings[input.dataset.setting] = input.value.trim();
    });
    settings.dateMode = dateMode;
    if (invalid) {
      message(
        invalid.id === "dailyLimitMb"
          ? "בחרו מכסה יומית של 1 עד 1,024,000 MB."
          : "בחרו מספר ימים תקין בין 1 ל־36500.",
        true,
      );
      invalid.focus();
      return;
    }
    if (
      !/^\d{2}:\d{2}$/.test(settings.windowStart) ||
      !/^\d{2}:\d{2}$/.test(settings.windowEnd)
    ) {
      message("יש לבחור שעת התחלה ושעת סיום.", true);
      return;
    }
    if (
      dateMode === "range" &&
      (!settings.dateFrom ||
        !settings.dateTo ||
        settings.dateFrom > settings.dateTo)
    ) {
      message(
        "בחרו טווח תאריכים תקין: תאריך הסיום צריך להיות מאוחר מתאריך ההתחלה או זהה לו.",
        true,
      );
      return;
    }
    if (settings.driveEnabled && !settings.driveFolderUrl) {
      message("כדי להפעיל את Drive יש להזין קישור לתיקייה.", true);
      navigate("sources");
      $("driveFolderUrl").focus();
      return;
    }
    if (
      !settings.sourceNigun &&
      !settings.sourceNews &&
      !settings.sourceBot &&
      !settings.driveEnabled
    ) {
      message("יש להפעיל לפחות מקור מוזיקה אחד.", true);
      navigate("sources");
      return;
    }
    if (!nativeAvailable()) {
      message("שמירת ההגדרות זמינה מתוך אפליקציית Android.", false);
      return;
    }
    pendingSettings = settings;
    pendingSave = true;
    pendingSaveAt = Date.now();
    command("saveSettings", settings);
  }
  function navigate(tab) {
    if (!["home", "library", "sources", "settings"].includes(tab)) tab = "home";
    if (activeTab !== tab) savedScroll[activeTab] = window.scrollY;
    activeTab = tab;
    document.querySelectorAll(".screen").forEach((screen) => {
      const active = screen.id === "screen-" + tab;
      screen.hidden = !active;
      screen.classList.toggle("active", active);
    });
    document.querySelectorAll("[data-tab]").forEach((button) => {
      const active = button.dataset.tab === tab;
      button.classList.toggle("active", active);
      if (active) button.setAttribute("aria-current", "page");
      else button.removeAttribute("aria-current");
    });
    if (tab === "home") renderCatalog();
    if (tab === "library") renderLibrary();
    window.scrollTo(0, savedScroll[tab] || 0);
  }
  function confirm(title, detail, label, callback) {
    $("dialog-title").textContent = title;
    $("dialog-message").textContent = detail;
    $("dialog-confirm").textContent = label;
    confirmCallback = callback;
    if (typeof $("confirm-dialog").showModal === "function")
      $("confirm-dialog").showModal();
    else {
      if (window.confirm(title + "\n" + detail)) callback();
    }
  }
  function action(actionName, payload) {
    if (actionName === "sync") {
      if (dirty) {
        confirm(
          "לשמור לפני העדכון?",
          "יש הגדרות שעוד לא נשמרו. אפשר לשמור אותן במסך ההגדרות, או להתחיל עכשיו עם ההגדרות השמורות.",
          "עדכון בהגדרות השמורות",
          () => {
            if (!state.settings.treeUri) command("pickFolder");
            else command("sync");
          },
        );
        return;
      }
      if (!state.settings.treeUri) {
        command("pickFolder");
        message(
          "בחרו תיקייה לשמירת המוזיקה. לאחר הבחירה אפשר להתחיל בעדכון.",
          false,
        );
        return;
      }
      command("sync");
    } else if (actionName === "indexFolder") {
      if (!state.settings.treeUri) {
        command("pickFolder");
        return;
      }
      confirm(
        "לסרוק מוזיקה קיימת?",
        "נסרוק את התיקייה שבחרת כדי לזהות שירים שכבר נמצאים במכשיר. הקבצים הקיימים יישארו במקומם.",
        "סריקת התיקייה",
        () => command("indexFolder"),
      );
    } else if (actionName === "stop")
      confirm(
        "לעצור את העדכון?",
        "הקבצים שכבר הושלמו נשמרים במכשיר. אפשר להפעיל עדכון נוסף בכל עת.",
        "עצירת העדכון",
        () => command("stop"),
      );
    else command(actionName, payload);
  }
  document.addEventListener("click", (event) => {
    const nav = event.target.closest("[data-tab]");
    if (nav) {
      navigate(nav.dataset.tab);
      return;
    }
    const a = event.target.closest("[data-action]");
    if (a) {
      action(a.dataset.action);
      return;
    }
    const song = event.target.closest("[data-song-action]");
    if (song) {
      if (song.dataset.songAction === "download" && !state.settings.treeUri) {
        command("pickFolder");
        return;
      }
      action(song.dataset.songAction, { id: song.dataset.songId });
      return;
    }
    const chip = event.target.closest("[data-filter]");
    if (chip) {
      filter = chip.dataset.filter;
      catalogLimit = 40;
      document.querySelectorAll("[data-filter]").forEach((button) => {
        const selected = button === chip;
        button.classList.toggle("selected", selected);
        button.setAttribute("aria-pressed", String(selected));
      });
      renderCatalog(true);
      return;
    }
    const quota = event.target.closest("[data-quota]");
    if (quota) {
      $("dailyLimitMb").value = quota.dataset.quota;
      highlightQuota();
      markDirty(true);
      return;
    }
    const dateButton = event.target.closest("[data-date-mode]");
    if (dateButton) {
      dateMode = dateButton.dataset.dateMode;
      updateDateMode();
      markDirty(true);
    }
  });
  document.querySelectorAll("[data-setting]").forEach((input) => {
    input.addEventListener("input", () => {
      markDirty(true);
      if (input.id === "dailyLimitMb") highlightQuota();
      if (input.id === "folderMode") folderExample();
    });
    input.addEventListener("change", () => {
      markDirty(true);
      if (input.id === "folderMode") folderExample();
    });
  });
  $("catalog-search").addEventListener("input", () => {
    catalogLimit = 40;
    renderCatalog();
  });
  $("library-search").addEventListener("input", () => {
    libraryLimit = 40;
    renderLibrary();
  });
  $("clear-catalog-search").addEventListener("click", () => {
    $("catalog-search").value = "";
    renderCatalog(true);
    $("catalog-search").focus();
  });
  $("catalog-more").addEventListener("click", () => {
    catalogLimit += 40;
    renderCatalog(true);
  });
  $("library-more").addEventListener("click", () => {
    libraryLimit += 40;
    renderLibrary(true);
  });
  $("save-settings").addEventListener("click", saveSettings);
  $("save-sources").addEventListener("click", saveSettings);
  $("toast")
    .querySelector("button")
    .addEventListener("click", () => {
      $("toast").hidden = true;
    });
  $("dialog-cancel").addEventListener("click", () => {
    $("confirm-dialog").close();
    confirmCallback = null;
  });
  $("dialog-confirm").addEventListener("click", () => {
    $("confirm-dialog").close();
    const cb = confirmCallback;
    confirmCallback = null;
    if (cb) cb();
  });
  $("confirm-dialog").addEventListener("click", (event) => {
    if (event.target === $("confirm-dialog")) {
      const r = $("confirm-dialog").getBoundingClientRect();
      if (
        event.clientX < r.left ||
        event.clientX > r.right ||
        event.clientY < r.top ||
        event.clientY > r.bottom
      )
        $("confirm-dialog").close();
    }
  });
  document.querySelector(".brand").addEventListener("click", (event) => {
    event.preventDefault();
    navigate("home");
  });
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) poll();
  });
  window.goBack = function () {
    if ($("confirm-dialog").open) {
      $("confirm-dialog").close();
      return true;
    }
    if (activeTab !== "home") {
      navigate("home");
      return true;
    }
    if ($("catalog-search").value) {
      $("catalog-search").value = "";
      renderCatalog(true);
      return true;
    }
    return false;
  };
  // CSS gap for flex containers arrived after the original Android 8 WebView.
  // Detect the layout capability rather than assuming it from the Android version.
  const gapProbe = document.createElement("div");
  gapProbe.className = "flex-gap-probe";
  gapProbe.appendChild(document.createElement("div"));
  gapProbe.appendChild(document.createElement("div"));
  document.body.appendChild(gapProbe);
  document.body.classList.toggle("no-flex-gap", gapProbe.scrollHeight !== 3);
  document.body.removeChild(gapProbe);
  window.onNativeBack = window.goBack;
  receive(state);
  poll();
  setInterval(poll, 2000);
})();
