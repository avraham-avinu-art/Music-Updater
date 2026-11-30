(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const defaults = {
    theme: "dark",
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
    folderExamples: {},
    storageAccess: {},
    platform: {},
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
    pendingSaveAt = 0,
    editRevision = 0,
    pendingSaveRevision = 0,
    searchTimer = 0;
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
    local: "מהתיקייה",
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
  function nativeSearchAvailable() {
    return (
      window.Native && typeof window.Native.snapshotWithQueries === "function"
    );
  }
  function searchValue(scope) {
    return $(scope + "-search").value.trim().slice(0, 256);
  }
  function scheduleSearch() {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => {
      searchTimer = 0;
      poll();
    }, 250);
  }
  function command(action, payload) {
    if (!nativeAvailable()) {
      if (action !== "refresh")
        message("הפעולה הזו זמינה רק באפליקציה.", false);
      return;
    }
    try {
      window.Native.command(action, JSON.stringify(payload || {}));
    } catch (error) {
      message("הפעולה לא הושלמה. נסו שוב.", true);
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
    if (!d) return "עדיין לא בוצע עדכון";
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
    if (song.downloadBlockedReason && !isSaved(song))
      return (
        '<span class="song-meta">' +
        icon("info") +
        escape(song.downloadBlockedReason) +
        "</span>"
      );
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
            : "ההורדה לא הסתיימה. אפשר לנסות שוב",
        ) +
        "</span>"
      );
    if (status === "excluded")
      return (
        '<span class="song-meta">' +
        icon("date") +
        (song.date
          ? "מחוץ לטווח · אפשר להוריד ידנית"
          : "ללא תאריך · אפשר להוריד ידנית") +
        "</span>"
      );
    if (status === "deferred_quota")
      return (
        '<span class="song-meta">' +
        icon("clock") +
        "ממתין לחידוש המגבלה היומית</span>"
      );
    if (isDuplicate(song))
      return (
        '<span class="song-meta duplicate">' +
        icon("shield") +
        "הקובץ כבר קיים</span>"
      );
    if (isSaved(song))
      return (
        '<span class="song-meta success">' +
        icon("check") +
        "נשמר" +
        (song.size ? " · " + escape(formatBytes(song.size)) : "") +
        "</span>"
      );
    if (busyStates.has(status))
      return (
        '<span class="song-meta">' +
        icon("clock") +
        (status === "downloading" ? "ההורדה מתבצעת…" : "ממתין להורדה") +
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
      blocked = !!song.downloadBlockedReason;
    const action = saved
      ? "openFile"
      : busy || duplicate || blocked
        ? ""
        : "download";
    const actionIcon = saved
      ? "play"
      : busy
        ? "refresh"
        : duplicate
          ? "check"
          : blocked
            ? "info"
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
          : duplicate || blocked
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
      escape(
        !saved && blocked
          ? song.downloadBlockedReason
          : (saved ? "פתיחת " : "הורדת ") + (song.title || "השיר"),
      ) +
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
  function renderSearchInfo(scope, info, loaded) {
    const query = searchValue(scope);
    const matches = !!info && info.query === query;
    const pending = !!nativeSearchAvailable() && !matches;
    let note = $(scope + "-search-note");
    if (!note) {
      note = document.createElement("p");
      note.id = scope + "-search-note";
      note.className = "field-help";
      note.setAttribute("role", "status");
      $(scope + "-list").insertAdjacentElement("beforebegin", note);
    }
    if (pending)
      note.textContent =
        scope === "library" ? "מחפש בכל הספרייה…" : "מחפש בכל רשימת השירים…";
    else if (matches && info.truncated)
      note.textContent =
        "נטענו " +
        Number(info.returned || 0).toLocaleString("he-IL") +
        " מתוך " +
        Number(info.total || 0).toLocaleString("he-IL") +
        (query
          ? " תוצאות. אפשר לצמצם את החיפוש."
          : " שירים. החיפוש בודק את כל הרשימה.");
    else if (matches && query)
      note.textContent =
        Number(info.total || 0).toLocaleString("he-IL") +
        (scope === "library" ? " תוצאות בחיפוש בספרייה." : " תוצאות בחיפוש.");
    else if (!nativeSearchAvailable() && loaded >= 1500)
      note.textContent = "החיפוש זמין בשירים שנטענו לרשימה הזו.";
    else note.textContent = "";
    note.hidden = !note.textContent;
    return { pending: pending, total: matches ? Number(info.total || 0) : loaded };
  }
  function renderCatalog(force) {
    const query = normalize(searchValue("catalog"));
    const search = renderSearchInfo(
      "catalog",
      state.catalogInfo,
      (state.songs || []).length,
    );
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
      search.pending,
    ]);
    $("catalog-count").textContent =
      search.total.toLocaleString("he-IL") + " שירים";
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
    if (search.pending)
      $("catalog-list").innerHTML = empty(
        "מחפש ברשימת השירים…",
        "החיפוש כולל גם שירים שעוד לא נטענו למסך.",
        "search",
      );
    else if (query)
      $("catalog-list").innerHTML = empty(
        "לא נמצאו שירים",
        "אפשר לנסות שם אחר או לרענן את רשימת השירים.",
        "search",
      );
    else if (filter !== "all")
      $("catalog-list").innerHTML = empty(
        filter === "downloaded"
          ? "עדיין לא הורדו שירים"
          : "אין שירים חדשים להורדה",
        "הרשימה תתעדכן אחרי בדיקת המקורות.",
        "music",
      );
    else if (loading)
      $("catalog-list").innerHTML = empty(
        "בודק אם יש שירים חדשים",
        "הבדיקה נעשית לפי ההגדרות שבחרתם.",
        "refresh",
      );
    else if (!state.settings.treeUri)
      $("catalog-list").innerHTML = empty(
        "עדיין אין שירים ברשימה",
        "בחרו תיקייה לשמירה ולחצו על ״עדכון עכשיו״ כדי לבדוק אילו שירים זמינים.",
        "music",
        "pickFolder",
        "בחירת תיקיית מוזיקה",
      );
    else
      $("catalog-list").innerHTML = empty(
        "אין שירים ברשימה",
        "לחצו על ״עדכון עכשיו״ כדי לבדוק את המקורות. אם הרשימה נשארת ריקה, בדקו את המקורות ואת טווח התאריכים בהגדרות.",
        "spark",
        "sync",
        "בדיקת שירים חדשים",
      );
  }
  function renderLibrary(force) {
    const query = normalize(searchValue("library"));
    let history = state.history || [];
    if (!history.length && !state.historyInfo)
      history = (state.songs || []).filter(
        (song) => isSaved(song) || isDuplicate(song) || song.error,
      );
    const search = renderSearchInfo("library", state.historyInfo, history.length);
    const list = history.filter(
      (song) =>
        !query ||
        normalize([song.title, song.artist, song.album].join(" ")).includes(
          query,
        ),
    );
    const visible = list.slice(0, libraryLimit);
    const signature = JSON.stringify([visible, query, search.pending]);
    $("library-more").hidden = list.length <= libraryLimit;
    $("library-total").textContent = (
      Number(state.stats.downloadedCount) || history.filter(isSaved).length
    ).toLocaleString("he-IL");
    if (!force && signature === lastLibrarySignature) return;
    lastLibrarySignature = signature;
    $("library-list").innerHTML = visible.length
      ? visible.map(songRow).join("")
      : empty(
          search.pending
            ? "מחפש בספרייה…"
            : query
              ? "אין תוצאות לחיפוש"
              : "אין שירים בספרייה",
          search.pending
            ? "החיפוש כולל גם שירים שעוד לא נטענו למסך."
            : query
              ? "נסו שם אחר של שיר או אמן."
              : "כאן יופיעו השירים שהורדו. אם כבר יש שירים בתיקייה, אפשר לסרוק אותה.",
          search.pending || query ? "search" : "library",
          search.pending || query ? "" : "indexFolder",
          "סריקת תיקיית המוזיקה",
        );
  }
  function renderSummary() {
    const sync = state.sync || {},
      settings = state.settings || defaults,
      stats = state.stats || {};
    const gesher = state.platform && state.platform.gesher === true;
    const running = !!sync.running,
      folderSet = !!settings.treeUri;
    document.body.classList.toggle("is-running", running);
    $("top-status").textContent = running
      ? "מעדכן"
      : sync.phase === "waiting"
        ? "ממתין"
        : sync.phase === "error"
          ? "העדכון לא הושלם"
          : "מוכן";
    $("hero-label").textContent = running
      ? sync.phase === "starting" ? "מתחיל עדכון" : "העדכון פועל"
      : settings.autoEnabled
        ? "עדכון אוטומטי פעיל"
        : "עדכון ידני";
    $("hero-title").innerHTML = running
      ? sync.phase === "starting" ? "מתחילים…" : "העדכון מתבצע"
      : folderSet
        ? "בדיקת שירים חדשים"
        : "צריך לבחור תיקייה";
    $("hero-message").textContent = running
      ? sync.message || "בודק את המקורות…"
      : settings.autoEnabled && state.schedulerError
        ? state.schedulerError
        : sync.message && sync.phase && sync.phase !== "idle"
          ? sync.message
          : folderSet
          ? "לחצו על ״עדכון עכשיו״ כדי לבדוק ולהוריד שירים חדשים."
          : "בחרו איפה לשמור את השירים. אחר כך אפשר להתחיל להוריד.";
    $("sync-progress-wrap").hidden = !running;
    const progress = Math.max(0, Math.min(100, Number(sync.progress) || 0));
    $("sync-progress").style.width = progress + "%";
    $("sync-progress").classList.toggle(
      "indeterminate",
      running && !progress && !sync.total,
    );
    $("sync-progress-label").textContent =
      sync.phase === "downloading"
        ? "שומר את הקבצים"
        : sync.phase === "indexing"
          ? "סורק קבצים קיימים"
          : "בודק עדכונים";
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
        sync.lastSync ? syncLabel(sync.lastSync) : "בודק אם הקובץ כבר קיים",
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
        ? Number(stats.duplicateCount).toLocaleString("he-IL") + " קבצים כפולים"
        : "0 קבצים כפולים";
    $("folder-banner-title").textContent = folderSet
      ? settings.treeName || "תיקיית המוזיקה נבחרה"
      : gesher
        ? "בחירת תיקייה ב־Windows"
        : "בחירת תיקייה לשמירה";
    $("folder-banner-subtitle").textContent = folderSet
      ? "לחצו כדי לשנות את תיקיית השמירה"
      : gesher
        ? "פתיחת בורר התיקיות של Windows"
        : "במכשיר או בכרטיס הזיכרון";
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
        el.textContent = source.message || source.error || "המקור לא זמין כרגע";
      } else if (source && status === "partial") {
        card.classList.add("partial");
        el.textContent = source.message || "רק חלק מהרשימה נטען";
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
            ? "עדיין לא נבחרה תיקייה"
            : "עדיין לא בוצע עדכון");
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
  function renderStorageAccess() {
    const access = state.storageAccess || {};
    const granted = access.granted === true;
    const gesher = state.platform && state.platform.gesher === true;
    $("pick-folder-label").textContent = gesher
      ? "בחירת תיקייה ב־Windows"
      : "בחירת תיקייה";
    $("storage-access-title").textContent =
      access.permissionKind === "allFiles" ? "ניהול כל הקבצים" : "גישה לקבצים";
    $("storage-access-panel").classList.toggle("granted", granted);
    $("storage-access-status").textContent =
      access.supported === false
        ? "גישה רחבה לקבצים אינה זמינה במכשיר הזה."
        : granted
          ? "ההרשאה פעילה. הגישה לתיקיות עדיין כפופה להגבלות Android."
          : access.granted === false
            ? "נדרשת הרשאה כדי לדפדף באחסון המשותף ובכרטיס הזיכרון."
            : "אפשר לבדוק כאן את הגישה לאחסון המשותף ולכרטיס הזיכרון.";
    $("storage-access-button").textContent = granted
      ? "ניהול ההרשאה"
      : "הגדרת גישה";
    $("storage-access-button").disabled = access.supported === false;
    $("shared-folder-title").textContent = gesher
      ? "תיקיות Windows"
      : "תיקייה משותפת עם Windows";
    $("shared-folder-help").textContent = gesher
      ? "״בחירת תיקייה ב־Windows״ פותחת את בורר התיקיות של Windows. ב־Gesher 0.3.0 בחרו תיקייה באותו כונן שבו Gesher מותקן, למשל תיקיית Music. בחירה בכונן אחר עלולה לא להישמר. בגרסאות עם PC Storage אפשר להגדיר גישה לכוננים במרכז הבקרה של Gesher, ואז לעיין בהם כאן."
      : "אם משתמשים באמולטור, צריך קודם להגדיר בו תיקייה משותפת עם Windows. כאן אפשר לבחור רק תיקיות שהאמולטור חשף ל־Android.";
    if (gesher) {
      $("shared-folder-status").textContent =
        access.pcVolumesAvailable === true
          ? "כונני מחשב זמינים לעיון מתוך האפליקציה."
          : access.pcVolumesAvailable === false
            ? "לא זוהו כונני מחשב זמינים. אפשר לבחור תיקייה דרך בורר Windows גם בלי PC Storage."
            : "הזמינות תלויה בהגדרת PC Storage ב־Gesher.";
      $("shared-folder-action-label").textContent = "עיון בתיקיות המחשב";
    } else {
      $("shared-folder-status").textContent =
        access.sharedFoldersAvailable === true
          ? "נמצאה תיקייה משותפת שאפשר לבחור."
          : access.sharedFoldersAvailable === false
            ? "לא נמצאה כרגע תיקייה משותפת. אפשר לבדוק שוב אחרי ההגדרה באמולטור."
            : "נבדוק אם יש תיקייה משותפת זמינה.";
      $("shared-folder-action-label").textContent =
        access.sharedFoldersAvailable === true
          ? "בחירת תיקייה משותפת"
          : "בדיקת תיקיות משותפות";
    }
  }
  function folderExample() {
    const mode = $("folderMode").value;
    const label = state.folderExamples && state.folderExamples[mode];
    let text = "שם תיקיית החודש יופיע כשהנתונים ייטענו.";
    if (mode === "none") text = "המוזיקה שלי / שם השיר.mp3";
    else if (typeof label === "string" && label.trim())
      text = "המוזיקה שלי / " + label + " / שם השיר.mp3";
    $("folder-example").querySelector("span").textContent = text;
  }
  function applyTheme(value, forceNative) {
    const theme = value === "light" ? "light" : "dark";
    const previous = document.documentElement.getAttribute("data-theme");
    document.documentElement.setAttribute("data-theme", theme);
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta)
      meta.setAttribute("content", theme === "light" ? "#f5f6fa" : "#0b1017");
    if ((previous !== theme || forceNative) && nativeAvailable())
      command("previewTheme", { theme: theme });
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
    applyTheme($("theme").value);
    hydrated = true;
  }
  function markDirty(value) {
    dirty = value;
    if (value) editRevision++;
    document.querySelector(".unsaved-dot").hidden = !dirty;
    ["save-settings", "save-sources"].forEach((id) =>
      $(id).classList.toggle("dirty", dirty),
    );
    $("settings-save-note").textContent = dirty
      ? "יש שינויים שעדיין לא נשמרו."
      : "העדכון הבא יפעל לפי ההגדרות שנשמרו.";
    $("sources-save-note").textContent = dirty
      ? "יש שינויים שעדיין לא נשמרו."
      : "העדכון הבא יבדוק את המקורות שבחרתם.";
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
    // Native publications may carry an older/default query. They still update
    // progress and settings, but must not replace an active searched list.
    if (nativeSearchAvailable()) {
      next = Object.assign({}, next);
      let staleQuery = false;
      if (
        activeTab === "home" &&
        next.catalogInfo &&
        next.catalogInfo.query !== searchValue("catalog")
      ) {
        delete next.songs;
        delete next.catalogInfo;
        staleQuery = true;
      }
      if (
        activeTab === "library" &&
        next.historyInfo &&
        next.historyInfo.query !== searchValue("library")
      ) {
        delete next.history;
        delete next.historyInfo;
        staleQuery = true;
      }
      if (staleQuery) scheduleSearch();
    }
    state = Object.assign({}, state, next);
    state.settings = Object.assign({}, defaults, state.settings);
    let restoreThemePreview = false;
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
        if (editRevision === pendingSaveRevision) markDirty(false);
        else restoreThemePreview = $("theme").value !== state.settings.theme;
      } else if (Date.now() - pendingSaveAt > 15000) {
        pendingSave = false;
        pendingSettings = null;
        markDirty(true);
        message("לא התקבל אישור שההגדרות נשמרו. נסו לשמור שוב.", true);
      }
    }
    if (!hydrated || !dirty) hydrateSettings();
    else {
      folderExample();
      applyTheme($("theme").value, restoreThemePreview);
    }
    renderSummary();
    renderSources();
    renderStorageAccess();
    if (activeTab === "home") renderCatalog();
    if (activeTab === "library") renderLibrary();
  }
  window.onNativeState = receive;
  function poll() {
    if (
      document.hidden ||
      !window.Native ||
      (!nativeSearchAvailable() && typeof window.Native.snapshot !== "function")
    )
      return;
    clearTimeout(searchTimer);
    searchTimer = 0;
    try {
      receive(
        nativeSearchAvailable()
          ? window.Native.snapshotWithQueries(
              activeTab === "home" ? searchValue("catalog") : "",
              activeTab === "library" ? searchValue("library") : "",
            )
          : window.Native.snapshot(),
      );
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
        ) {
          // An unfinished value in the inactive mode must not block a valid
          // explicit range. Keep its saved value for the next mode switch.
          if (input.id === "lookbackDays" && dateMode === "range") {
            settings.lookbackDays = state.settings.lookbackDays;
            return;
          }
          invalid = input;
        }
        settings[input.dataset.setting] = value;
      } else settings[input.dataset.setting] = input.value.trim();
    });
    settings.dateMode = dateMode;
    if (invalid) {
      message(
        invalid.id === "dailyLimitMb"
          ? "הזינו מגבלה יומית בין 1 ל־1,024,000 MB."
          : "הזינו מספר ימים בין 1 ל־36,500.",
        true,
      );
      invalid.focus();
      return;
    }
    if (
      !/^\d{2}:\d{2}$/.test(settings.windowStart) ||
      !/^\d{2}:\d{2}$/.test(settings.windowEnd)
    ) {
      message("בחרו שעת התחלה ושעת סיום.", true);
      return;
    }
    if (
      dateMode === "range" &&
      (!settings.dateFrom ||
        !settings.dateTo ||
        settings.dateFrom > settings.dateTo)
    ) {
      message("תאריך הסיום לא יכול להיות לפני תאריך ההתחלה.", true);
      return;
    }
    if (settings.driveEnabled && !settings.driveFolderUrl) {
      message("צריך להוסיף קישור לתיקייה לפני שמפעילים את Drive.", true);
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
      message("בחרו לפחות מקור אחד להורדה.", true);
      navigate("sources");
      return;
    }
    if (!nativeAvailable()) {
      message("אפשר לשמור הגדרות רק מתוך האפליקציה.", false);
      return;
    }
    pendingSettings = settings;
    pendingSave = true;
    pendingSaveAt = Date.now();
    pendingSaveRevision = editRevision;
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
    poll();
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
          "להתחיל בלי לשמור?",
          "השינויים בהגדרות עוד לא נשמרו. העדכון יפעל לפי ההגדרות השמורות.",
          "התחלת עדכון",
          () => {
            if (!state.settings.treeUri) command("pickFolder");
            else command("sync");
          },
        );
        return;
      }
      if (!state.settings.treeUri) {
        command("pickFolder");
        message("בחרו איפה לשמור את השירים. אחר כך אפשר להתחיל לעדכן.", false);
        return;
      }
      command("sync");
    } else if (actionName === "indexFolder") {
      if (!state.settings.treeUri) {
        command("pickFolder");
        return;
      }
      confirm(
        "לסרוק את התיקייה?",
        "נבדוק אילו שירים כבר נמצאים בתיקייה כדי לא להוריד שוב את אותו קובץ. הסריקה לא משנה את הקבצים.",
        "סריקת התיקייה",
        () => command("indexFolder"),
      );
    } else if (actionName === "stop")
      confirm(
        "לעצור את העדכון?",
        "הקבצים שכבר נשמרו יישארו בתיקייה. אפשר להפעיל את העדכון שוב מאוחר יותר.",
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
      if (input.id === "theme") applyTheme(input.value);
    });
  });
  $("catalog-search").addEventListener("input", () => {
    catalogLimit = 40;
    renderCatalog();
    scheduleSearch();
  });
  $("library-search").addEventListener("input", () => {
    libraryLimit = 40;
    renderLibrary();
    scheduleSearch();
  });
  $("clear-catalog-search").addEventListener("click", () => {
    $("catalog-search").value = "";
    renderCatalog(true);
    $("catalog-search").focus();
    poll();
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
      poll();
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
  setInterval(() => {
    if (!searchTimer) poll();
  }, 2000);
})();
