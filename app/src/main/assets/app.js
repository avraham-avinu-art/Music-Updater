(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const defaults = {
    theme: "dark",
    autoEnabled: false,
    wifiOnly: false,
    chargingOnly: false,
    windowStart: "01:00",
    windowEnd: "07:00",
    dailyLimitMb: 500,
    monthlyLimitMb: 5120,
    quotaResetDay: 1,
    quotaMode: "daily",
    generalQuotaMode: "monthly", generalMonthlyLimitMb: 5120, generalQuotaResetDay: 1,
    maxFileMb: 0, deferFileMb: 0, updateDays: 127, preferSmaller: false, duplicatePriority: "hebrew",
    lookbackDays: 30,
    dateMode: "new",
    dateCalendar: "hebrew",
    dateFrom: "",
    dateTo: "",
    includeUndated: false,
    duplicateMode: "smart",
    folderMode: "hebrew",
    sourceNigun: true,
    sourceNews: true,
    sourceBot: true,
    sourceShmil: true,
    sourceOrder: ["nigun", "news", "bot", "drive", "shmil"],
    freshUpdatesPolicy: "newFirst",
    excludedTitleWords: [],
    driveEnabled: false,
    driveFolderUrl: "",
    driveSources: [],
    driveApiKey: "",
    driveAlbums: true,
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
    catalogFilter = "all",
    journalKind = "duplicates",
    dirty = false,
    hydrated = false,
    dateMode = "new", updateRangeSeeded = false;
  let updateDaysDraft = 127, settingsPage = "", autoSaveTimer = 0;
  let catalogLimit = 40,
    libraryLimit = 40,
    journalLimit = 20,
    toastTimer = 0,
    pendingSave = false,
    pendingSaveAt = 0,
    editRevision = 0,
    pendingSaveRevision = 0,
    searchTimer = 0,
    lastSnapshotSequence = 0;
  let pendingSettings = null;
  let driveSourcesDraft = [],
    driveEditorRendered = false;
  let sourceOrderDraft = [];
  let excludedWordsDraft = [];
  const selectControls = {};
  const selectionLimit = 5000;
  const selections = {
    search: {items: new Map(), rows: [], pending: false, timer: 0},
  };
  let songMode = "name", musicSearchRequest = null, musicSearchLimit = 40, dateSearchSeeded = false;
  let dateSearchEdited = false, dateSearchDefaultKey = "";
  let searchCalendar = "hebrew";
  const calendarEndpoints = {
    settings: ["dateFrom"],
    search: ["music-search-date-from", "music-search-date-to"],
  };
  const calendarDrafts = {}, calendarInfoCache = new Map();
  const hebrewDays = ["א׳", "ב׳", "ג׳", "ד׳", "ה׳", "ו׳", "ז׳", "ח׳", "ט׳", "י׳", "י״א", "י״ב", "י״ג", "י״ד", "ט״ו", "ט״ז", "י״ז", "י״ח", "י״ט", "כ׳", "כ״א", "כ״ב", "כ״ג", "כ״ד", "כ״ה", "כ״ו", "כ״ז", "כ״ח", "כ״ט", "ל׳"];
  const completionSequences = new Map(), legacyCompletions = new Set();
  let reviewToken = "", reviewPending = false, reviewStopping = false;
  let reviewReturnFocus = null, reviewBodyOverflow = "", lastReviewSignature = "", lastActivitySignature = "";
  let musicSearchPending = false, musicSearchTimer = 0, lastMusicSearchSignature = "";
  let openSelect = null;
  let confirmCallback = null,
    lastCatalogSignature = "",
    lastLibrarySignature = "";
  const sourceLabels = {
    nigun: "שיר חדש",
    news: "חדשות המוזיקה",
    bot: "שיר בוט",
    shmil: "מיוזיק שמיל",
    drive: "Google Drive",
    local: "קיים בספרייה",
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
  function songCount(value) {
    const count = Math.max(0, Number(value) || 0);
    return count.toLocaleString("he-IL") + (count === 1 ? " שיר" : " שירים");
  }
  function driveSourcesFrom(settings) {
    const rows = Array.isArray(settings.driveSources)
      ? settings.driveSources
      : String(settings.driveFolderUrl || "").trim()
        ? [{ url: settings.driveFolderUrl, name: "", enabled: true }]
        : [];
    return rows.filter(row => row && typeof row === "object").map(row => ({
      id: String(row.id || ""),
      url: String(row.url || "").trim(),
      name: String(row.name || "").trim(),
      enabled: row.enabled !== false,
    }));
  }
  function driveSourcesComparable(settings) {
    // The native model derives IDs from folder URLs. They are not user edits.
    return JSON.stringify(driveSourcesFrom(settings).map(row => ({
      url: row.url, name: row.name, enabled: row.enabled,
    })));
  }
  function sourceOrderFrom(settings) {
    const known = ["nigun", "news", "bot", "drive", "shmil"], result = [];
    (Array.isArray(settings.sourceOrder) ? settings.sourceOrder : known).concat(known).forEach(id => {
      if (known.indexOf(id) !== -1 && result.indexOf(id) === -1) result.push(id);
    });
    return result;
  }
  function sourceOrderComparable(settings) { return JSON.stringify(sourceOrderFrom(settings)); }
  function excludedWordsFrom(settings) {
    return (Array.isArray(settings.excludedTitleWords) ? settings.excludedTitleWords : [])
      .filter(value => typeof value === "string").map(value => value.trim());
  }
  function excludedWordsComparable(settings) { return JSON.stringify(excludedWordsFrom(settings)); }
  let wordMarks = /[\u0300-\u036f\u0591-\u05bd\u05bf\u05c1-\u05c2\u05c4-\u05c5\u05c7]/g;
  let wordBreaks = /[\s!"#$%&'()*+,\-./:;<=>?@[\\\]^_`{|}~\u05be\u05c0\u05c3\u05c6\u05f3-\u05f4\u2000-\u206f\u2e00-\u2e7f\u3000-\u303f]+/g;
  try {
    wordMarks = new RegExp("\\p{M}+", "gu");
    wordBreaks = new RegExp("[^\\p{L}\\p{N}]+", "gu");
  } catch (_) { /* Keep an older-WebView fallback for common punctuation and marks. */ }
  function canonicalExcludedWord(value) {
    return value.normalize("NFKD").replace(wordMarks, "").toLowerCase().replace(wordBreaks, " ").trim();
  }
  function excludedWordError(text) {
    $("excluded-word-error").textContent = text; $("excluded-word-error").hidden = !text;
  }
  function renderExcludedWords() {
    const list = $("excluded-word-list");
    while (list.firstChild) list.removeChild(list.firstChild);
    excludedWordsDraft.forEach((term, index) => {
      const item = driveNode("li", "excluded-word-chip");
      const text = item.appendChild(driveNode("bdi", "", term)); text.setAttribute("dir", "auto");
      const remove = item.appendChild(driveNode("button", "excluded-word-remove"));
      remove.id = "excluded-word-remove-" + index; remove.type = "button";
      remove.setAttribute("aria-label", "הסרת ״" + term + "״ מהסינון"); remove.innerHTML = icon("close");
      remove.addEventListener("click", () => {
        excludedWordsDraft.splice(index, 1); markDirty(true); excludedWordError(""); renderExcludedWords();
        ($("excluded-word-remove-" + Math.min(index, excludedWordsDraft.length - 1)) || $("excluded-word-input")).focus();
      });
      list.appendChild(item);
    });
    $("excluded-words-empty").hidden = excludedWordsDraft.length > 0;
    $("excluded-word-count").textContent = excludedWordsDraft.length
      ? excludedWordsDraft.length + " מתוך 100 מילים או ביטויים." : "עד 100 מילים או ביטויים.";
    $("excluded-word-add").disabled = excludedWordsDraft.length >= 100;
  }
  function addExcludedWord() {
    const term = $("excluded-word-input").value.trim(), canonical = canonicalExcludedWord(term);
    if (!term || !canonical) { excludedWordError("הזינו מילה או ביטוי עם אותיות או ספרות."); return false; }
    if (term.length > 64) { excludedWordError("אפשר להזין עד 64 תווים בכל מילה או ביטוי."); return false; }
    if (excludedWordsDraft.length >= 100) { excludedWordError("אפשר להגדיר עד 100 מילים או ביטויים. הסירו אחד כדי להוסיף אחר."); return false; }
    if (excludedWordsDraft.some(value => canonicalExcludedWord(value) === canonical)) {
      excludedWordError("המילה או הביטוי כבר נמצאים ברשימה."); return false;
    }
    excludedWordsDraft.push(term); $("excluded-word-input").value = "";
    markDirty(true); excludedWordError(""); renderExcludedWords(); $("excluded-word-input").focus(); return true;
  }
  function renderSourceOrder() {
    const list = $("source-order-list");
    while (list.firstChild) list.removeChild(list.firstChild);
    sourceOrderDraft.forEach((id, index) => {
      const row = driveNode("li", "source-order-row");
      const number = row.appendChild(driveNode("span", "source-order-number", String(index + 1)));
      number.setAttribute("aria-hidden", "true");
      row.appendChild(driveNode("strong", "source-order-name", sourceLabels[id]));
      const actions = row.appendChild(driveNode("span", "source-order-actions"));
      [{direction: "up", delta: -1, label: "למעלה"}, {direction: "down", delta: 1, label: "למטה"}].forEach(item => {
        const button = actions.appendChild(driveNode("button", "source-order-button"));
        button.id = "source-order-" + item.direction + "-" + id;
        button.type = "button";
        button.setAttribute("aria-label", "הזזת " + sourceLabels[id] + " " + item.label);
        button.disabled = index + item.delta < 0 || index + item.delta >= sourceOrderDraft.length;
        button.innerHTML = icon("chevron-" + item.direction);
        button.addEventListener("click", () => {
          const current = sourceOrderDraft.indexOf(id), target = current + item.delta;
          if (target < 0 || target >= sourceOrderDraft.length) return;
          sourceOrderDraft.splice(current, 1); sourceOrderDraft.splice(target, 0, id);
          markDirty(true); renderSourceOrder();
          const sameDirection = $(button.id);
          (sameDirection.disabled ? $("source-order-" + (item.direction === "up" ? "down" : "up") + "-" + id) : sameDirection).focus();
        });
      });
      list.appendChild(row);
    });
  }
  function nativeAvailable() {
    return window.Native && typeof window.Native.command === "function";
  }
  function nativeSearchAvailable() {
    return (
      window.Native && (typeof window.Native.snapshotWithAllQueries === "function" || typeof window.Native.snapshotWithQueries === "function")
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
      return false;
    }
    try {
      window.Native.command(action, JSON.stringify(payload || {}));
      return true;
    } catch (error) {
      message("הפעולה לא הושלמה. נסו שוב.", true);
      return false;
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
    if (error) {
      if (selections.search.pending) finishSelectionDispatch("search");
      if (musicSearchPending) finishSearchRequest();
      if (reviewToken && reviewPending) {
        reviewPending = false; reviewStopping = false;
        renderDuplicateReview();
      }
    }
    if (error && pendingSave) {
      pendingSave = false;
      pendingSettings = null;
      markDirty(true, false);
    }
    if (!error && String(text || "") === "ההגדרות נשמרו") return;
    message(text, error);
  };
  function parseDate(value) {
    if (!value) return null;
    let v = value;
    if (typeof v === "string" && /^\d{4}-\d{2}-\d{2}$/.test(v)) {
      const parts = v.split("-").map(Number);
      // Date-only search bounds are calendar dates, not UTC instants.
      return new Date(parts[0], parts[1] - 1, parts[2], 12);
    }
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
  function songDateLabel(song) {
    if (song.dateKind === "archive-month" && song.archiveMonthLabel) {
      return "חודש הארכיון: " + song.archiveMonthLabel +
        (song.observedNew && song.firstSeenAt ? " · תוספת שזוהתה ב־" + dateLabel(song.firstSeenAt) : "");
    }
    if (song.source === "bot" && !song.date) return "חודש הארכיון לא זמין";
    if (song.dateKind === "source-upload" && song.date) return "הועלה למקור: " + dateLabel(song.date);
    return dateLabel(song.date);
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
    return !isDuplicate(song) && downloadStates.has(statusOf(song));
  }
  function isDuplicate(song) {
    return duplicateStates.has(statusOf(song));
  }
  function sourceAllowsSelection(song) {
    const settings = state.settings || defaults;
    if (song.source === "drive") {
      if (!settings.driveEnabled) return false;
      return !song.driveSourceId || driveSourcesFrom(settings).some(
        source => source.enabled && source.id === song.driveSourceId,
      );
    }
    const key = {nigun: "sourceNigun", news: "sourceNews", bot: "sourceBot", shmil: "sourceShmil"}[song.source];
    return !key || settings[key] !== false;
  }
  function selectionEligible(song) {
    const id = String(song && song.id || "");
    if (!id.trim() || id.length > 256 || !sourceAllowsSelection(song)) return false;
    if (typeof song.selectionEligible === "boolean") return song.selectionEligible;
    // Compatibility fallback only. New native snapshots distinguish a disabled
    // source from a temporary busy reason with selectionEligible.
    return !isSaved(song) && !isDuplicate(song) && (!song.downloadBlockedReason || busyStates.has(statusOf(song)));
  }
  function selectionGroup() { return selections.search; }
  function selectionElement(_scope, id) { return $("search-" + id); }
  function resultSearchMode() {
    // Editing the form does not change the origin or destination of results
    // already returned by native search.
    return searchRequestMatches(state.searchInfo)
      ? state.searchInfo.mode === "dates" ? "dates" : "name"
      : musicSearchRequest ? musicSearchRequest.mode : songMode;
  }
  function searchDestinationText() {
    if (resultSearchMode() !== "dates") return "תוצאות החיפוש לפי שם יישמרו בתיקיית ״שירים מחיפוש״, בתוך תיקיית השמירה.";
    return state.settings.folderMode === "none"
      ? "תוצאות החיפוש לפי תאריכים יישמרו בתיקיית המוזיקה, לפי סידור התיקיות שנשמר לעדכונים."
      : "תוצאות החיפוש לפי תאריכים יישמרו בתיקיות החודשים של העדכונים, לפי התאריך של כל שיר וסידור האלבומים שנשמר.";
  }
  function reconcileSelection(rows, completedIds, scope) {
    const selected = selectionGroup(scope).items;
    (Array.isArray(completedIds) ? completedIds : []).forEach(id => selected.delete(String(id)));
    (rows || []).forEach(song => {
      const id = String(song && song.id || "");
      if (!selected.has(id)) return;
      if (!selectionEligible(song)) selected.delete(id);
      else selected.set(id, {id: id, source: song.source, driveSourceId: song.driveSourceId});
    });
    selected.forEach((song, id) => { if (!sourceAllowsSelection(song)) selected.delete(id); });
  }
  function consumeSearchCompletions(next) {
    if (Array.isArray(next.searchCompletionEvents)) {
      next.searchCompletionEvents.forEach(event => {
        if (!event || event.id == null) return;
        const id = String(event.id), sequence = Number(event.sequence);
        if (!Number.isFinite(sequence) || sequence <= 0 || sequence <= (completionSequences.get(id) || 0)) return;
        completionSequences.set(id, sequence);
        selections.search.items.delete(id);
      });
    } else if (Array.isArray(next.searchCompletedIds)) {
      // Older native versions have no event sequence. Consume each legacy ID
      // once; repeated polls must never undo a fresh explicit user selection.
      next.searchCompletedIds.forEach(value => {
        const id = String(value);
        if (!legacyCompletions.has(id)) { legacyCompletions.add(id); selections.search.items.delete(id); }
      });
    }
  }
  function renderSelectionControls(scope) {
    scope = "search";
    const group = selectionGroup(scope), selected = group.items;
    const count = selected.size, busy = !!(state.sync && state.sync.running);
    const eligible = group.rows.filter(selectionEligible), node = id => selectionElement(scope, id);
    const tools = $("search-selection-tools");
    tools.hidden = !count && !eligible.length;
    tools.classList.toggle("has-selection", count > 0);
    const countText = count === 0 ? "בחירת שירים" : count === 1 ? "נבחר שיר אחד" : "נבחרו " + songCount(count);
    if (node("selection-count").textContent !== countText) node("selection-count").textContent = countText;
    node("select-visible").disabled = count >= selectionLimit || !eligible.some(song => !selected.has(String(song.id)));
    node("clear-selection").hidden = count === 0;
    node("selection-download-area").hidden = count === 0;
    node("download-selected").disabled = !count || busy || group.pending || musicSearchPending ||
      !searchRequestMatches(state.searchInfo) || !state.searchInfo.requestKey;
    const shownIds = new Set(group.rows.map(song => String(song.id)));
    let outside = 0;
    selected.forEach((song, id) => { if (!shownIds.has(id)) outside++; });
    const destination = "";
    $("search-download-label").textContent = resultSearchMode() === "dates"
      ? "הורדת השירים שנבחרו" : "הורדה לתיקיית שירים מחיפוש";
    $("search-destination-text").textContent = searchDestinationText();
    const help = group.pending ? "הבקשה נשלחה. ממתינים לתחילת ההורדה…"
      : busy ? "הבחירה נשמרת. אפשר להוריד אותה אחרי שהפעולה הנוכחית תסתיים."
      : (outside ? (outside === 1 ? "שיר אחד לא מוצג ברשימה הנוכחית. " : songCount(outside) + " לא מוצגים ברשימה הנוכחית. ") : "") + destination;
    if (node("selection-help").textContent !== help) node("selection-help").textContent = help;
    const byId = new Map(group.rows.map(song => [String(song.id), song]));
    document.querySelectorAll("[data-" + scope + "-select]").forEach(input => {
      const id = input.dataset[scope + "Select"], checked = selected.has(id), song = byId.get(id);
      input.checked = checked;
      input.disabled = !song || !selectionEligible(song) || (!checked && count >= selectionLimit);
      const row = input.closest(".song-row");
      if (row) row.classList.toggle("song-selected", checked);
    });
  }
  function selectSong(scope, id, checked) {
    const group = selectionGroup(scope), song = group.rows.find(item => String(item.id) === id);
    if (!checked) group.items.delete(id);
    else if (song && selectionEligible(song)) {
      if (!group.items.has(id) && group.items.size >= selectionLimit)
        message("אפשר לבחור עד 5,000 שירים בכל פעם.", false);
      else group.items.set(id, {id: id, source: song.source, driveSourceId: song.driveSourceId});
    }
    renderSelectionControls(scope);
  }
  function selectVisibleSongs(scope) {
    const group = selectionGroup(scope);
    let limited = false;
    group.rows.filter(selectionEligible).forEach(song => {
      const id = String(song.id);
      if (group.items.has(id)) return;
      if (group.items.size >= selectionLimit) { limited = true; return; }
      group.items.set(id, {id: id, source: song.source, driveSourceId: song.driveSourceId});
    });
    if (limited) message("נבחרו עד 5,000 שירים. אפשר להוריד עוד שירים בבחירה נוספת.", false);
    renderSelectionControls(scope);
  }
  function finishSelectionDispatch(scope) {
    const group = selectionGroup(scope);
    clearTimeout(group.timer);
    group.timer = 0; group.pending = false;
    renderSelectionControls(scope);
  }
  function downloadSelected(scope, singleId) {
    scope = "search";
    const group = selectionGroup(scope);
    reconcileSelection(state.searchSongs || [], null, scope);
    renderSelectionControls(scope);
    const ids = singleId ? [singleId] : Array.from(group.items.keys());
    if (!ids.length) { message("סמנו לפחות שיר אחד להורדה.", false); return; }
    if (group.pending || state.sync && state.sync.running || scope === "search" && musicSearchPending) {
      message("אפשר להוריד את הבחירה אחרי שהפעולה הנוכחית תסתיים.", false); return;
    }
    if (!searchRequestMatches(state.searchInfo) || !state.searchInfo.requestKey) {
      message("צריך להשלים חיפוש לפני שמורידים מהתוצאות.", false); return;
    }
    if (singleId) {
      const song = group.rows.find(item => String(item.id) === singleId);
      if (!song || !selectionEligible(song)) return;
    }
    if (!state.settings.treeUri) {
      if (singleId) selectSong(scope, singleId, true);
      command("pickFolder");
      message("בחרו תיקיית שמירה. הבחירה בשירים תישמר.", false);
      return;
    }
    group.pending = true;
    renderSelectionControls(scope);
    group.timer = setTimeout(() => { finishSelectionDispatch(scope); poll(); }, 15000);
    const payload = {ids: ids};
    payload.requestKey = state.searchInfo.requestKey;
    if (!command("downloadSearchSelected", payload)) finishSelectionDispatch(scope);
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
    if (song.autoBlocked && !isSaved(song)) return '<span class="song-meta error">' + icon("info") +
      escape("נעצר אחרי " + (Number(song.technicalFailures) || 3) + " ניסיונות · אפשר לנסות שוב") + '</span>';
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
          : song.source === "bot" ? "חודש הארכיון לא זמין · אפשר להוריד ידנית" : "ללא תאריך · אפשר להוריד ידנית") +
        "</span>"
      );
    if (status === "deferred_quota")
      return (
        '<span class="song-meta">' +
        icon("clock") +
        "ממתין לחידוש המכסה</span>"
      );
    if (isDuplicate(song))
      return (
        '<span class="song-meta duplicate">' +
        icon("shield") +
        "דולג ככפול · פרטים ביומן</span>"
      );
    if (isSaved(song))
      return (
        '<span class="song-meta success">' +
        icon("check") +
        "נשמר" +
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
      escape(songDateLabel(song)) +
      "</span>"
    );
  }
  function songRow(song, index, scope) {
    const blockedReason = song.downloadBlockedReason || (scope === "search" &&
      (musicSearchPending || state.sync && state.sync.running) ? "הפעולה הנוכחית עדיין מתבצעת." : "");
    const saved = isSaved(song),
      busy = busyStates.has(statusOf(song)),
      duplicate = isDuplicate(song),
      blocked = !!blockedReason;
    const action = saved
      ? "openFile"
      : busy || duplicate || blocked
        ? ""
        : scope === "search" ? "downloadSearch" : "download";
    const actionIcon = saved
      ? "play"
      : busy
        ? "refresh"
        : duplicate
          ? "check"
          : blocked
            ? "info"
            : "down";
    const artist = song.artist || "";
    const provider = providerLabel(song);
    const selecting = scope === "search", selectable = selecting && selectionEligible(song);
    const selection = selectionGroup(scope);
    const selected = selection.items.has(String(song.id));
    const artwork = selectable
      ? '<label class="song-select"><input type="checkbox" id="' + scope + '-choice-' + index +
        '" data-' + scope + '-select="' + escape(song.id) + '" aria-label="' +
        escape("בחירת " + (song.title || "קובץ מוזיקה") + (artist ? " · " + artist : "")) + '"' +
        (selected ? " checked" : selection.items.size >= selectionLimit ? " disabled" : "") +
        '><span class="selection-box" aria-hidden="true">' + icon("check") + "</span></label>"
      : '<span class="song-art tone-' + (index % 5) + '">' + icon("music") + '</span>';
    return (
      '<article class="song-row' + (selecting ? " search-row" : scope === "catalog" ? " catalog-row" : " library-row") +
      (selecting && selected ? " song-selected" : "") + '">' + artwork +
      '<div class="song-copy"><h3 class="song-title" title="' +
      escape(song.title) +
      '" dir="auto">' +
      escape(song.title || "קובץ מוזיקה") +
      "</h3>" +
      (artist ? '<p class="song-subtitle" dir="auto">' + escape(artist) + "</p>" : "") +
      '<div class="song-detail-row"><span class="song-source" dir="rtl">' +
      (song.source === "local" ? "" : "מקור: ") +
      "<bdi>" + escape(provider) + "</bdi></span>" +
      statusMarkup(song) +
      (scope !== "library" && !saved && !duplicate ? '<span class="song-meta song-size"><bdi>' + escape(Number(song.size)>0 ? formatMb(Number(song.size)) : "גודל לא זמין מהשרת") + "</bdi></span>" : "") +
      (selecting && song.updateBlockedByWord ? '<span class="song-meta word-filter-note">' +
        escape("מסונן מעדכונים: " + song.updateBlockedByWord) + '</span>' : "") +
      '</div></div>' + (selecting && !saved && !blocked ? '<button class="song-action preview-action" data-song-action="previewSong" data-song-id="'+escape(song.id)+'" aria-label="השמעה מקדימה">'+icon('play')+'</button>' : '') + (scope === "catalog" ? "" : '<button class="song-action ' +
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
          ? blockedReason
          : (saved ? "השמעת " : "הורדת ") + (song.title || "השיר"),
      ) +
      '">' +
      icon(actionIcon) +
      "</button>") + "</article>"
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
          : scope === "catalog"
            ? " שירים. החיפוש בודק את כל הטווח שנבחר."
            : " שירים. החיפוש בודק את כל הספרייה.");
    else if (matches && query)
      note.textContent =
        Number(info.total || 0).toLocaleString("he-IL") +
        (scope === "library" ? " תוצאות בחיפוש בספרייה." : " תוצאות בחיפוש בטווח שנבחר.");
    else if (!nativeSearchAvailable() && loaded >= 1500)
      note.textContent = "החיפוש זמין בשירים שנטענו לרשימה הזו.";
    else note.textContent = "";
    note.hidden = !note.textContent;
    return { pending: pending, total: matches ? Number(info.total || 0) : loaded };
  }
  function catalogSavePending() {
    return pendingSave && pendingSettings && ([
      "dateMode", "dateFrom", "dateTo", "lookbackDays", "includeUndated",
      "sourceNigun", "sourceNews", "sourceBot", "sourceShmil", "driveEnabled", "driveAlbums", "driveRecursive",
    ].some(key => pendingSettings[key] !== state.settings[key]) ||
      driveSourcesComparable(pendingSettings) !== driveSourcesComparable(state.settings) ||
      excludedWordsComparable(pendingSettings) !== excludedWordsComparable(state.settings));
  }
  function formatMb(value) { return (Math.max(0, Number(value) || 0) / 1048576).toLocaleString("he-IL", {maximumFractionDigits: 2}) + " MB"; }
  function renderCatalogRange(pending) {
    const info = state.catalogInfo || {};
    const range = $("catalog-range-note");
    const undated = $("catalog-undated-note");
    if (pending) {
      range.textContent = "מעדכן את הנתונים לפי ההגדרות שנשמרו…";
      undated.hidden = true;
      return;
    }
    if (state.settings.continuousUpdates) {
      const settings = state.settings;
      let wording = settings.dateMode === "new" ? "עדכונים עתידיים בלבד, כולל השלמת ימים שלא עודכנו."
        : settings.dateMode === "recent" ? "עדכונים עתידיים והשלמת " + settings.lookbackDays + " ימים קודמים."
        : "שירים מ־" + rangeDateLabel(settings.dateFrom, settings.dateCalendar) + " ואילך.";
      if (Number(info.wordFilteredCount) > 0) wording += " " + songCount(info.wordFilteredCount) + " סוננו לפי מילים או גודל קובץ.";
      range.textContent = wording;
      undated.textContent = ""; undated.hidden = true;
      return;
    }
    if (info.rangeStart && info.rangeEnd) {
      range.textContent =
        "טווח העדכון השמור: " + rangeDateLabel(info.rangeStart, state.settings.dateCalendar) + " עד " + rangeDateLabel(info.rangeEnd, state.settings.dateCalendar) + "." +
        (Number(info.wordFilteredCount) > 0 ? " " + songCount(info.wordFilteredCount) +
          (Number(info.wordFilteredCount) === 1 ? " סונן" : " סוננו") + " לפי המילים שהוגדרו." : "");
    } else range.textContent = "העדכונים יפעלו לפי טווח התאריכים שנשמר בהגדרות.";
    const bot = (state.sources || []).find(source => source.id === "bot");
    const legacyBot = state.settings.sourceBot && bot ? Number(bot.undatedCount) || 0 : 0;
    const unknown = Math.max(0, (Number(info.undatedCount) || 0) - legacyBot);
    const included = Number(info.includedUndatedCount) || 0;
    if (info.includeUndated === true && included > 0) {
      undated.textContent = songCount(included) + " ללא תאריך ממקורות אחרים " + (included === 1 ? "נכלל" : "נכללים") +
          " ברשימה. אי אפשר לדעת אם התאריך מתאים לתקופה שבחרתם.";
      if (unknown > included) undated.textContent += " " + songCount(unknown - included) +
        " ללא תאריך לא נכללים כי אין להם שיוך לטווח העדכון.";
      undated.hidden = false;
    } else if (unknown > 0) {
      undated.textContent = songCount(unknown) + " ללא תאריך " +
        (unknown === 1 ? "לא נכלל" : "לא נכללים") + " ברשימה. האפשרות לפריטים ללא תאריך ממקורות אחרים נמצאת בהגדרות.";
      undated.hidden = false;
    } else {
      undated.textContent = "";
      undated.hidden = true;
    }
  }
  function finishSearchRequest() {
    clearTimeout(musicSearchTimer);
    musicSearchTimer = 0;
    musicSearchPending = false;
    renderMusicSearch();
  }
  function searchRequestFromInfo(info) {
    if (!info) return null;
    if (info.mode === "dates" && info.dateFrom && info.dateTo)
      return {mode: "dates", dateFrom: info.dateFrom, dateTo: info.dateTo};
    return info.query ? {mode: "name", query: info.query} : null;
  }
  function searchRequestMatches(info) {
    return !!musicSearchRequest && JSON.stringify(searchRequestFromInfo(info)) === JSON.stringify(musicSearchRequest);
  }
  function localDateValue(date) {
    return date.getFullYear() + "-" + String(date.getMonth() + 1).padStart(2, "0") + "-" + String(date.getDate()).padStart(2, "0");
  }
  function calendarAvailable() {
    return window.Native && typeof window.Native.calendarDate === "function" && typeof window.Native.resolveHebrewDate === "function";
  }
  function calendarCall(method, values) {
    try {
      const reply = method === "calendarDate" ? window.Native.calendarDate(values[0])
        : window.Native.resolveHebrewDate(values[0], values[1], values[2]);
      const result = JSON.parse(reply);
      return result && typeof result === "object" ? result : {ok: false};
    } catch (_) { return {ok: false, error: "לא ניתן להמיר את התאריך כרגע. נסו שוב."}; }
  }
  function calendarInfo(iso) {
    if (!iso || !calendarAvailable()) return null;
    if (calendarInfoCache.has(iso)) return calendarInfoCache.get(iso);
    const info = calendarCall("calendarDate", [iso]);
    if (info.ok) {
      if (calendarInfoCache.size >= 200) calendarInfoCache.delete(calendarInfoCache.keys().next().value);
      calendarInfoCache.set(iso, info);
    }
    return info;
  }
  function currentCalendarDefaults() {
    const values = state.calendarDefaults;
    if (values && values.today && values.hebrewMonthStart) return values;
    if (!calendarAvailable()) return null;
    const today = localDateValue(new Date()), info = calendarInfo(today);
    if (!info || !info.ok) return null;
    const first = calendarCall("resolveHebrewDate", [info.year, info.month, 1]);
    return first.ok ? {today, hebrewMonthStart: first.iso, todayInfo: info} : null;
  }
  function rangeCalendar(scope) {
    return scope === "settings" ? ($("dateCalendar").value === "gregorian" ? "gregorian" : "hebrew") : searchCalendar;
  }
  function rangeDateLabel(value, calendar) {
    const parsed = parseDate(value);
    const info = calendar === "hebrew" && parsed ? calendarInfo(localDateValue(parsed)) : null;
    return info && info.ok ? info.label : dateLabel(value);
  }
  function calendarScope(id) { return id === "dateFrom" || id === "dateTo" ? "settings" : "search"; }
  function calendarError(scope, text) {
    const node = $(scope + "-calendar-error");
    node.textContent = text || ""; node.hidden = !text;
  }
  function fillCalendarSelect(id, choices, value) {
    const select = $(id), signature = JSON.stringify(choices);
    if (select.dataset.optionsSignature !== signature) {
      while (select.firstChild) select.removeChild(select.firstChild);
      choices.forEach(choice => {
        const option = document.createElement("option");
        option.value = String(choice.value); option.textContent = choice.label;
        select.appendChild(option);
      });
      select.dataset.optionsSignature = signature;
      if (selectControls[id]) buildSelectOptions(selectControls[id], choices);
    }
    select.value = String(value); refreshSelectControl(id);
  }
  function hebrewYearLabel(year) {
    let n = year % 1000, out = "";
    if (!n) return (year === 6000 ? "ו׳" : "ה׳");
    const vals = [400,300,200,100,90,80,70,60,50,40,30,20,10,9,8,7,6,5,4,3,2,1], letters = "תשרקצפעסנמלכיטחזוהדגבא";
    for (let i=0;i<vals.length;i++) {
      if (n === 15 || n === 16) { out += n === 15 ? "טו" : "טז"; n=0; break; }
      while (n >= vals[i]) { out += letters[i]; n -= vals[i]; }
    }
    return out.length > 1 ? out.slice(0,-1) + "״" + out.slice(-1) : out + "׳";
  }
  function calendarYears(current, selected, hebrew) {
    const min = hebrew ? 5500 : 1739, max = hebrew ? 6200 : 2441;
    const lower = Math.max(min, Math.min(current - 120, selected || current));
    const upper = Math.min(max, Math.max(current + 10, selected || current));
    return [{value:"",label:"שנה"}].concat(Array.from({length:upper-lower+1}, (_,i) => {
      const value=upper-i; return {value,label:hebrew ? hebrewYearLabel(value) : String(value)};
    }));
  }
  function drawGregorianEndpoint(id, iso) {
    const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso || "");
    const year = match ? Number(match[1]) : 0, month = match ? Number(match[2]) : 0, day = match ? Number(match[3]) : 0;
    const count = year && month ? new Date(year, month, 0).getDate() : 31;
    fillCalendarSelect(id+"-gregorian-year", calendarYears(new Date().getFullYear(),year,false),year || "");
    fillCalendarSelect(id+"-gregorian-month", [{value:"",label:"חודש"}].concat(Array.from({length:12},(_,i)=>({value:i+1,label:String(i+1)}))),month || "");
    fillCalendarSelect(id+"-gregorian-day", [{value:"",label:"יום"}].concat(Array.from({length:count},(_,i)=>({value:i+1,label:String(i+1)}))),day || "");
  }
  function editedGregorianDate(input) {
    const id=input.dataset.calendarDate, scope=calendarScope(id);
    if (scope==="settings") markDirty(true); else {dateSearchSeeded=true;dateSearchEdited=true;}
    const year=Number($(id+"-gregorian-year").value),month=Number($(id+"-gregorian-month").value);
    let day=Number($(id+"-gregorian-day").value);
    const maxDay=year && month>=1 && month<=12 ? new Date(year,month,0).getDate() : 31;
    if (day>maxDay) day=maxDay;
    fillCalendarSelect(id+"-gregorian-day",[{value:"",label:"יום"}].concat(Array.from({length:maxDay},(_,i)=>({value:i+1,label:String(i+1)}))),day||"");
    if (!year||!month||!day) {
      calendarDrafts[id]={iso:$(id).value,info:null,error:"בחרו יום, חודש ושנה.",invalidPart:!year?"year":!month?"month":"day"};
      calendarError(scope,calendarDrafts[id].error);return;
    }
    $(id).value=String(year).padStart(4,"0")+"-"+String(month).padStart(2,"0")+"-"+String(day).padStart(2,"0");
    drawCalendarEndpoint(id,true);renderCalendarRange(scope);
  }
  function drawCalendarEndpoint(id, force) {
    const iso = $(id).value, prior = calendarDrafts[id];
    if (!force && prior && prior.iso === iso) return;
    const info = calendarInfo(iso);
    drawGregorianEndpoint(id, iso);
    const current = currentCalendarDefaults(), currentYear = current && current.todayInfo && current.todayInfo.year || new Date().getFullYear()+3760;
    fillCalendarSelect(id+"-hebrew-year",calendarYears(currentYear,info&&info.ok?info.year:0,true),info&&info.ok?info.year:"");
    calendarDrafts[id] = {iso, info, error: !iso && calendarAvailable() ? "בחרו יום, חודש ושנה." : info && !info.ok ? info.error || "בחרו תאריך תקין." : ""};
    if (!iso && calendarAvailable()) {
      const current = currentCalendarDefaults(), months = current && current.todayInfo && current.todayInfo.months || [];
      fillCalendarSelect(id + "-hebrew-month", [{value: "", label: "חודש"}].concat(months), "");
      fillCalendarSelect(id + "-hebrew-day", [{value: "", label: "יום"}].concat(hebrewDays.map((label, index) => ({value: index + 1, label}))), "");
    }
    if (info && info.ok) {
      ["day", "month", "year"].forEach(part => $(id + "-hebrew-" + part).removeAttribute("aria-invalid"));
      fillCalendarSelect(id + "-hebrew-month", info.months, info.month);
      fillCalendarSelect(id + "-hebrew-day", hebrewDays.slice(0, info.monthLength).map((label, index) => ({value: index + 1, label})), info.day);
    }
  }
  function renderCalendarRange(scope, force) {
    const available = calendarAvailable(), choice = rangeCalendar(scope), hebrew = available && choice === "hebrew";
    ["hebrew", "gregorian"].forEach(value => {
      const button = $(scope + "-calendar-" + value), selected = value === (hebrew ? "hebrew" : "gregorian");
      button.classList.toggle("selected", selected); button.setAttribute("aria-pressed", String(selected));
      button.disabled = value === "hebrew" && !available;
    });
    calendarEndpoints[scope].forEach(id => {
      drawCalendarEndpoint(id, force);
      $(id + "-hebrew").hidden = !hebrew;
      $(id + "-gregorian").hidden = hebrew;
      const draft = calendarDrafts[id], info = draft && draft.info;
      $(id + "-caption").textContent = info && info.ok ? (hebrew ? dateLabel(info.iso) : info.label) : "";
    });
    const error = calendarEndpoints[scope].map(id => calendarDrafts[id] && calendarDrafts[id].error).find(Boolean);
    calendarError(scope, error || (!available ? "בחירת תאריך עברי אינה זמינה כרגע. אפשר לבחור טווח לועזי." : ""));
  }
  function parseHebrewYear(raw) {
    const value = String(raw || "").trim();
    if (/^\d+$/.test(value)) return Number(value);
    let text = value.replace(/['"׳״\s]/g,"").replace(/[\u0591-\u05c7]/g,"");
    const explicitMillennium = /^([הו])[׳\x27]/.exec(value);
    if (explicitMillennium && text.length > 1) text = text.slice(1);
    if (text === "ו" && value.endsWith("׳")) return 6000;
    const letters = "אבגדהוזחטיכלמנסעפצקרשת";
    const values = [1,2,3,4,5,6,7,8,9,10,20,30,40,50,60,70,80,90,100,200,300,400];
    let n = 0;
    for (const letter of text) { const i = letters.indexOf(letter); if (i < 0) return NaN; n += values[i]; }
    return n ? (explicitMillennium ? (explicitMillennium[1] === "ה" ? 5000 : 6000) : n >= 500 ? 5000 : 6000) + n : NaN;
  }
  function editedCalendarDate(input) {
    const id = input.dataset.calendarDate, scope = calendarScope(id), part = input.dataset.calendarPart;
    if (scope === "settings") markDirty(true); else { dateSearchSeeded = true; dateSearchEdited = true; }
    if (input.dataset.calendarSystem === "gregorian") { editedGregorianDate(input); return; }
    const year = parseHebrewYear($(id + "-hebrew-year").value);
    const rawMonth = $(id + "-hebrew-month").value, rawDay = $(id + "-hebrew-day").value;
    let month = Number(rawMonth), day = Number(rawDay);
    if (Number.isInteger(year) && year >= 5500 && year <= 6200 && (rawMonth === "" || rawDay === "")) {
      const partial = calendarCall("resolveHebrewDate", [year, rawMonth === "" ? 0 : month, rawDay === "" ? 1 : day]);
      if (Array.isArray(partial.months)) {
        fillCalendarSelect(id + "-hebrew-month", [{value: "", label: "חודש"}].concat(partial.months), rawMonth);
        const days = rawMonth !== "" && partial.monthLength ? partial.monthLength : 30;
        fillCalendarSelect(id + "-hebrew-day", [{value: "", label: "יום"}].concat(hebrewDays.slice(0, days).map((label, index) => ({value: index + 1, label}))), rawDay);
      }
      calendarDrafts[id] = {iso: $(id).value, info: null, error: "בחרו יום, חודש ושנה.", invalidPart: rawMonth === "" ? "month" : "day"};
      calendarError(scope, calendarDrafts[id].error); return;
    }
    let info = !Number.isInteger(year) || year < 5500 || year > 6200
      ? {ok: false, error: "בחרו שנה עברית מהרשימה."}
      : calendarCall("resolveHebrewDate", [year, month, day]);
    let adjusted = false;
    if (!info.ok && part === "year" && Array.isArray(info.months) && month === 5 && !info.months.some(item => item.value === 5)) {
      month = 6; adjusted = true;
      info = calendarCall("resolveHebrewDate", [year, month, day]);
    }
    if (!info.ok && part !== "day" && Number(info.monthLength) > 0 && day > info.monthLength) {
      day = Number(info.monthLength); adjusted = true;
      info = calendarCall("resolveHebrewDate", [year, month, day]);
    }
    if (!info.ok) {
      const text = info.error || "בחרו יום, חודש ושנה עבריים תקינים.";
      calendarDrafts[id] = {iso: $(id).value, info: calendarDrafts[id] && calendarDrafts[id].info, error: text, invalidPart: part};
      input.setAttribute("aria-invalid", "true"); input.setAttribute("aria-describedby", scope + "-calendar-error");
      calendarError(scope, text); return;
    }
    calendarInfoCache.set(info.iso, info); $(id).value = info.iso;
    drawCalendarEndpoint(id, true); renderCalendarRange(scope);

  }
  function calendarDraftValid(scope) {
    const system = calendarAvailable() && rangeCalendar(scope) === "hebrew" ? "hebrew" : "gregorian";
    const invalid = calendarEndpoints[scope].find(id => calendarDrafts[id] && calendarDrafts[id].error);
    if (!invalid) return true;
    calendarError(scope, calendarDrafts[invalid].error);
    const focusId = invalid + "-" + system + "-" + (calendarDrafts[invalid].invalidPart || "year");
    ($(focusId + "-trigger") || $(focusId)).focus(); return false;
  }
  function seedSearchDates() {
    if (dateSearchEdited) return;
    const values = currentCalendarDefaults(), settings = state.settings || {}, info = state.catalogInfo || {};
    if (values) {
      const key = values.hebrewMonthStart + ":" + values.today;
      if (dateSearchSeeded && dateSearchDefaultKey === key) return;
      $("music-search-date-from").value = values.hebrewMonthStart;
      $("music-search-date-to").value = values.today;
      dateSearchDefaultKey = key;
    } else if (dateSearchSeeded) return;
    else if (settings.dateMode === "range" && settings.dateFrom && settings.dateTo) {
      $("music-search-date-from").value = settings.dateFrom;
      $("music-search-date-to").value = settings.dateTo;
    } else if (info.rangeStart && info.rangeEnd) {
      $("music-search-date-from").value = localDateValue(new Date(info.rangeStart));
      $("music-search-date-to").value = localDateValue(new Date(info.rangeEnd));
    } else return;
    dateSearchSeeded = true;
    renderCalendarRange("search", true);
  }
  function submitMusicSearch() {
    let request;
    if (songMode === "dates") {
      if (!calendarDraftValid("search")) return;
      const from = $("music-search-date-from").value, to = $("music-search-date-to").value;
      if (!/^\d{4}-\d{2}-\d{2}$/.test(from) || !/^\d{4}-\d{2}-\d{2}$/.test(to) || from > to) {
        message("בחרו תאריך התחלה ותאריך סיום מאוחר ממנו או זהה לו.", false);
        $("music-search-date-from").focus(); return;
      }
      request = {mode: "dates", dateFrom: from, dateTo: to};
    } else {
      const query = $("music-search-query").value.trim();
      if (!query || query.length > 256 || /[\u0000-\u001f\u007f]/.test(query)) {
        message("הקלידו שם שיר או אמן, עד 256 תווים.", false);
        $("music-search-query").focus(); return;
      }
      request = {mode: "name", query: query};
    }
    if (musicSearchPending || state.sync && state.sync.running) {
      message("אפשר להתחיל חיפוש אחרי שהפעולה הנוכחית תסתיים.", false); return;
    }
    if (request.mode === "dates") dateSearchEdited = true;
    if (JSON.stringify(request) !== JSON.stringify(musicSearchRequest)) {
      selections.search.items.clear();
      musicSearchLimit = 40;
    }
    musicSearchRequest = request;
    musicSearchPending = true;
    renderMusicSearch(true);
    musicSearchTimer = setTimeout(() => { finishSearchRequest(); poll(); }, 15000);
    const payload = request.mode === "name" ? {query: request.query} : request;
    if (!command("searchSongs", payload)) finishSearchRequest();
  }
  function renderMusicSearch(force) {
    const info = state.searchInfo || {}, sameQuery = searchRequestMatches(info);
    const status = sameQuery ? info.status || "idle" : "idle";
    const searching = musicSearchPending || status === "running";
    const rows = sameQuery ? state.searchSongs || [] : [];
    const visible = rows.slice(0, musicSearchLimit);
    selections.search.rows = visible;
    renderSelectionControls("search");
    $("music-search-submit").disabled = musicSearchPending || !!(state.sync && state.sync.running);
    $("music-search-stop").hidden = !(state.sync && state.sync.running && state.sync.phase === "searching");
    $("music-search-count").textContent = searching && !sameQuery ? "מחפש…" : songCount(sameQuery ? info.total : 0);
    const notice = searching ? (sameQuery && info.message || "מחפש במקורות הפעילים…")
      : sameQuery && info.message ? info.message
      : state.sync && state.sync.running ? "אפשר להתחיל חיפוש אחרי שהפעולה הנוכחית תסתיים."
      : "";
    if ($("music-search-status").textContent !== notice) $("music-search-status").textContent = notice;
    $("music-search-status").hidden = !notice;
    const summary = sameQuery
      ? (info.mode === "dates" ? "תוצאות מ־" + rangeDateLabel(info.dateFrom, searchCalendar) + " עד " + rangeDateLabel(info.dateTo, searchCalendar) + "."
        : "תוצאות עבור ״" + info.query + "״.") + (info.truncated
        ? " מוצגים עד " + Number(info.returned || rows.length).toLocaleString("he-IL") + " מתוך " + songCount(info.total) +
          (info.mode === "dates" ? ". אפשר לקצר את טווח התאריכים כדי לצמצם את התוצאות." : ". אפשר לדייק את השם כדי לצמצם את התוצאות.")
        : "")
      : "";
    if ($("music-search-summary").textContent !== summary) $("music-search-summary").textContent = summary;
    $("music-search-summary").hidden = !summary;
    const sources = sameQuery && Array.isArray(state.searchSources) ? state.searchSources : [];
    $("music-search-source-details").hidden = !sources.length;
    const sourceHtml = sources.map(source => '<article class="search-source-result"><strong>' +
      escape(source.label || sourceLabels[source.id] || "מקור") + '</strong>' +
      (source.count == null ? "" : '<span>' + escape(songCount(source.count)) + '</span>') +
      '<p>' + escape(source.message || (source.status === "disabled" ? "המקור כבוי." : "הבדיקה הסתיימה.")) + '</p></article>').join("");
    if ($("music-search-sources").innerHTML !== sourceHtml) $("music-search-sources").innerHTML = sourceHtml;
    $("music-search-more").hidden = rows.length <= musicSearchLimit;
    const signature = JSON.stringify([visible, musicSearchRequest, searching, status, state.sync.running, state.settings.treeUri]);
    if (!force && signature === lastMusicSearchSignature) return;
    lastMusicSearchSignature = signature;
    const focused = document.activeElement && document.activeElement.dataset && document.activeElement.dataset.searchSelect;
    $("music-search-list").innerHTML = visible.length
      ? visible.map((song, index) => songRow(song, index, "search")).join("")
      : empty(searching ? "מחפש שירים…" : !musicSearchRequest ? "מה תרצו להוריד?" : status === "error" ? "החיפוש לא הושלם" : status === "cancelled" ? "החיפוש נעצר" : "לא נמצאו שירים",
        searching ? "תוצאות יופיעו כאן כשהבדיקה תסתיים."
        : !musicSearchRequest ? "בחרו חיפוש לפי שם או לפי תאריכים ולחצו על ״חיפוש במקורות״."
        : status === "error" ? "אפשר לבדוק את ההודעה מעל ולנסות שוב."
        : "אפשר לנסות שם אחר או לבדוק אילו מקורות פעילים.", "search");
    renderSelectionControls("search");
    if (focused) {
      const input = Array.from(document.querySelectorAll("[data-search-select]")).find(item => item.dataset.searchSelect === focused);
      if (input && !input.disabled) input.focus();
    }
  }
  function setSongMode(mode, fromUser) {
    songMode = mode === "dates" ? "dates" : "name";
    $("search-name-fields").hidden = songMode !== "name";
    $("search-date-fields").hidden = songMode !== "dates";
    if (songMode === "dates") { seedSearchDates(); renderCalendarRange("search"); }
    document.querySelectorAll("[data-song-mode]").forEach(button => {
      const chosen = button.dataset.songMode === songMode;
      button.classList.toggle("selected", chosen);
      button.setAttribute("aria-pressed", String(chosen));
    });
    renderMusicSearch();
    if (fromUser) {
      window.scrollTo(0, 0);
      document.documentElement.scrollTop = 0; document.body.scrollTop = 0;
      document.querySelector(".app-shell").scrollTop = 0; $("screen-search").scrollTop = 0;
    }
  }
  function renderCatalog(force) {
    // Home keeps the original status views. Native applies the chosen status
    // before its response cap; manual search and selection stay on Search.
    const info = state.catalogInfo || {};
    const pending = catalogSavePending() || !!nativeSearchAvailable() && (info.query !== "" || info.filter !== catalogFilter);
    const rows = pending ? [] : (state.songs || []).filter(song => !isDuplicate(song) && statusOf(song) !== "existing"), visible = rows.slice(0, catalogLimit);
    const loading = !!(state.sync && state.sync.running && state.sync.phase !== "searching");
    $("catalog-count").textContent = pending ? "מעדכן את הנתונים…" : songCount(info.total == null ? rows.length : info.total);
    $("catalog-more").hidden = pending || rows.length <= catalogLimit;
    const note = !pending && info.truncated
      ? "נטענו " + Number(info.returned || rows.length).toLocaleString("he-IL") + " מתוך " +
        songCount(info.total) + " בתצוגה הזו. העדכון עצמו בודק את כל הרשימה המתאימה להגדרות."
      : "";
    $("catalog-list-note").textContent = note; $("catalog-list-note").hidden = !note;
    const signature = JSON.stringify([visible, catalogFilter, pending, loading]);
    if (!force && signature === lastCatalogSignature) return;
    lastCatalogSignature = signature;
    $("catalog-list").classList.toggle("screen-loading", pending || loading && !visible.length);
    $("catalog-list").innerHTML = visible.length
      ? visible.map((song, index) => songRow(song, index, "catalog")).join("")
      : empty(pending ? "מעדכן את רשימת השירים…" : loading ? "בודק שירים חדשים…"
        : catalogFilter === "new" ? "אין כרגע שירים שממתינים להורדה"
        : catalogFilter === "downloaded" ? "אין שירים שכבר הורדו בטווח הזה" : "אין שירים בטווח העדכון",
        pending ? "הרשימה תתעדכן לפי ההגדרות שנשמרו."
        : loading ? "השירים יופיעו כאן כשהבדיקה תסתיים."
        : "הרשימה מציגה שירים לפי טווח העדכון שנשמר בהגדרות ולפי המצב שנבחר.", "music");
  }
  function renderLibrary(force) {
    const query = normalize(searchValue("library"));
    let history = state.history || [];
    if (!history.length && !state.historyInfo)
      history = (state.songs || []).filter(
        (song) => isSaved(song),
      );
    history = history.filter(isSaved);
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
      ? visible.map((song, index) => songRow(song, index, "library")).join("")
      : empty(
          search.pending
            ? "מחפש בספרייה…"
            : query
              ? "אין תוצאות לחיפוש"
              : "הרשימה ריקה",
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
  function providerLabel(song) {
    return song.source === "drive" && song.driveSourceName
      ? "Google Drive · " + song.driveSourceName
      : sourceLabels[song.source] || "מקור לא ידוע";
  }
  function comparisonCard(item, existing) {
    item = item || {};
    const historical = existing && item.evidence === "history";
    const name = String(item.name || item.fileName || "");
    const title = String(item.title || name || (historical ? "שיר שהורד בעבר" : existing ? "קובץ שנמצא בבדיקה" : "קובץ מוזיקה"));
    let content = '<section class="duplicate-comparison-card' + (existing ? ' existing' : '') + '"><span class="comparison-label">' +
      (historical ? "הורדה קודמת" : existing ? "הקובץ שנמצא בבדיקה" : "השיר שביקשתם להוריד") + '</span><h3 dir="auto">' + escape(title) + '</h3>';
    if (item.artist) content += '<p class="comparison-artist" dir="auto">' + escape(item.artist) + '</p>';
    if (item.album) content += '<p class="comparison-detail">אלבום: <bdi>' + escape(item.album) + '</bdi></p>';
    if (existing || name) content += '<p class="comparison-detail">קובץ: <bdi>' + escape(name || "שם הקובץ לא זמין") + '</bdi></p>';
    if (!existing) content += '<p class="comparison-detail">מקור: <bdi>' + escape(providerLabel(item)) + '</bdi></p>';
    if (historical) {
      content += '<p class="comparison-detail">' + (Number(item.downloadedAt) > 0 && parseDate(item.downloadedAt)
        ? 'מועד ההורדה: <bdi>' + escape(logTimestamp(item.downloadedAt)) + '</bdi>' : 'מועד ההורדה הקודמת לא ידוע') + '</p>' +
        '<p class="comparison-detail">הרישום מתעד הורדה קודמת. הוא לא מעיד שהקובץ עדיין נמצא בתיקייה.</p>';
    }
    // Only a meaningful native displayPath is shown; opaque document URIs are
    // not presented as a filesystem path.
    if (existing && !historical && item.displayPath) content += '<p class="comparison-path"><span>מיקום בבדיקה: </span><bdi>' + escape(item.displayPath) + '</bdi></p>';
    return content + '</section>';
  }
  function logTimestamp(value) {
    const date = parseDate(value);
    return date ? dateLabel(value) + " · " + date.toLocaleTimeString("he-IL", {hour: "2-digit", minute: "2-digit"}) : "מועד לא זמין";
  }
  function activityRow(row) {
    const failure = journalKind === "failures", filtered = journalKind === "filtered", song = row.song || row;
    const existingResolution = (failure || filtered) && row.resolution === "existing";
    const done = row.resolution === "downloaded" || existingResolution, busy = !!(state.sync && state.sync.running);
    const allowed = row.retryAvailable === true && !done && !busy;
    const blocked = done ? "" : busy ? "אפשר לנסות שוב אחרי שהפעולה הנוכחית תסתיים." : row.retryBlockedReason || "";
    const attempts = Math.max(1, Number(row.attempts) || 3);
    const historical = row.existing && row.existing.evidence === "history";
    const status = existingResolution ? "דולג לאחר בדיקת כפילות" : done ? (failure ? "הורד לאחר ניסיון נוסף" : "הורד בכל זאת")
      : failure ? "נעצר אחרי " + attempts + " ניסיונות" : filtered ? "נחסם בסינון" : historical ? "דולג לפי היסטוריית ההורדות" : "דולג ככפול";
    const rowKey = journalKind + ":" + row.eventId;
    const context = [song.artist, providerLabel(song)].filter(Boolean).join(" · ");
    const duplicate = !failure && !filtered;
    const fileName = String(song.name || song.fileName || "");
    const songTitle = song.title || (duplicate && fileName) || "קובץ מוזיקה";
    // Each journal entry shows its song and comparison immediately, without disclosure controls.
    const extra = duplicate ? [song.album ? 'אלבום: <bdi>' + escape(song.album) + '</bdi>' : "",
      fileName && fileName !== songTitle ? 'קובץ: <bdi>' + escape(fileName) + '</bdi>' : ""].filter(Boolean).join(" · ") : "";
    let body = '<article class="activity-log-row' + (done ? ' resolved' : '') + '" data-log-row="' + escape(rowKey) + '" tabindex="-1">' +
      '<header class="activity-row-summary"><div class="activity-summary-text">' +
      '<button type="button" class="activity-song-title journal-song-details" dir="auto" data-journal-details>' + escape(songTitle) + '</button>' +
      '<span class="activity-summary-context" dir="auto">' + escape(context) + '</span>' +
      (extra ? '<span class="activity-summary-extra">' + extra + '</span>' : '') +
      '<span class="activity-log-row-heading"><span class="activity-status' + (done ? ' resolved' : '') + '">' + escape(status) + '</span>' +
      '<time>' + escape(logTimestamp(row.createdAt)) + '</time></span>' +
      '</div></header>' +
      '<div class="activity-row-content">';
    if (failure || filtered) {
      if (filtered) {
        if (song.date) body += '<p class="comparison-detail"><bdi>' + escape(songDateLabel(song)) + '</bdi></p>';
        body += '<p class="activity-filter-word">' + (row.filterKind === "size" ? "מגבלת נפח: " : "מילת הסינון: ") + '<bdi>' + escape(row.word || row.updateBlockedByWord || "לא זמינה") + '</bdi></p>';
      }
    } else body += '<div class="journal-comparison">' + comparisonCard(row.existing, true) + '</div>';
    // Keep actual technical failure information, but omit duplicate/filter explanations
    // that repeat the matching file or blocked word. Origin remains in the stored record.
    if (failure) body += '<p class="activity-reason">' + escape(row.reason || "לא היה אפשר להשלים את ההורדה.") + '</p>';
    if (!done) body += '<div class="activity-row-actions"><button type="button" class="secondary-button" data-log-action="' +
      (failure ? 'failure' : filtered ? 'filtered' : 'duplicate') + '" data-log-event="' + escape(row.eventId) + '" data-log-key="' + escape(rowKey) + '"' + (allowed ? '' : ' disabled') + '>' +
      (failure ? 'ניסיון נוסף' : 'להוריד בכל זאת') + '</button>' + (blocked ? '<p class="field-help">' + escape(blocked) + '</p>' : '') + '</div>';
    return body + '</div></article>';
  }
  function journalData() {
    return journalKind === "failures"
      ? {rows: state.failureLog || [], info: state.failureLogInfo || {}}
      : journalKind === "filtered"
      ? {rows: state.filteredLog || [], info: state.filteredLogInfo || {}}
      : {rows: state.duplicateLog || [], info: state.duplicateLogInfo || {}};
  }
  function renderActivityLog(force) {
    const data = journalData(), query = searchValue("activity-log"), normalized = normalize(query);
    const matches = data.info.query === query;
    const nativeJournal = window.Native && typeof window.Native.snapshotWithAllQueries === "function";
    const pending = !!nativeJournal && !matches;
    const rows = data.rows.filter(row => row && row.eventId != null && (matches || !normalized || normalize([
      (row.song || row).title, (row.song || row).artist, (row.song || row).album,
      row.existing && row.existing.name, row.existing && row.existing.title, row.existing && row.existing.artist,
      row.reason, row.word, row.updateBlockedByWord,
    ].join(" ")).includes(normalized)));
    const visible = rows.slice(0, journalLimit), failure = journalKind === "failures", filtered = journalKind === "filtered";
    $("activity-log-title").textContent = failure ? "הורדות שלא הושלמו" : filtered ? "שירים שנחסמו בסינון" : "שירים שדולגו ככפולים";
    $("activity-log-intro").textContent = failure
      ? "כאן מופיעות הורדות שנעצרו אחרי 3 ניסיונות בגלל תקלה. העדכון ממשיך לשיר הבא, ואפשר לנסות שוב ידנית. ניתוק רשת או עצירה שלכם לא נחשבים לכישלון כזה."
      : filtered ? "כאן מופיעים שירים שנחסמו לפי מילת סינון או מגבלת גודל קובץ. הורדה ידנית אינה מבטלת את הסינון הקבוע, ובדיקת הכפילויות עדיין חלה."
      : "כאן מופיעים שירים שדולגו ככפולים. הבדיקה כוללת גם שירים שהורדו בהצלחה בעבר, גם אם הקובץ אינו קיים עוד.";
    const total = matches ? Number(data.info.total) || 0 : rows.length;
    $("activity-log-count").textContent = pending ? "מחפש…" : total.toLocaleString("he-IL") + (total === 1 ? " רשומה" : " רשומות");
    const note = pending ? "מחפש בכל הרשומות שבקטגוריה הזו…"
      : matches && data.info.truncated ? "נטענו " + Number(data.info.returned || data.rows.length).toLocaleString("he-IL") + " מתוך " + total.toLocaleString("he-IL") + " רשומות. אפשר לדייק את החיפוש."
      : "";
    $("activity-log-search-note").textContent = note; $("activity-log-search-note").hidden = !note;
    $("activity-log-more").hidden = rows.length <= journalLimit;
    const signature = JSON.stringify([visible, query, journalKind, pending, state.sync.running]);
    if (!force && signature === lastActivitySignature) return;
    lastActivitySignature = signature;
    const active = document.activeElement && document.activeElement.dataset || {};
    const focusedKey = active.logKey || active.logRow;
    // Keep keyboard focus on the same record, including when retry becomes unavailable.
    $("activity-log-list").innerHTML = visible.length ? visible.map(activityRow).join("") : empty(
      pending ? "מחפש ביומן…" : query ? "לא נמצאו רשומות" : failure ? "אין הורדות שנעצרו בגלל תקלה" : filtered ? "עדיין אין שירים שנחסמו בסינון" : "עדיין אין שירים שדולגו ככפולים",
      pending ? "החיפוש כולל גם רשומות שעוד לא נטענו למסך." : query ? "אפשר לנסות שם אחר של שיר, אמן או קובץ."
      : failure ? "אם הורדה תיכשל אחרי כמה ניסיונות, הפרטים יופיעו כאן." : filtered ? "שירים שייחסמו לפי מילים או גודל יופיעו כאן לצד סיבת החסימה." : "דילוגים על שירים כפולים יופיעו כאן עם פרטי הקובץ או ההורדה הקודמת.", failure || filtered ? "info" : "shield");
    if (focusedKey) {
      const button = active.logKey && Array.from(document.querySelectorAll("[data-log-key]")).find(item => item.dataset.logKey === focusedKey);
      if (button && !button.disabled) button.focus();
      else {
        const record = Array.from(document.querySelectorAll("[data-log-row]")).find(item => item.dataset.logRow === focusedKey);
        if (record) record.focus();
      }
    }
  }
  function retryLog(eventId, kind) {
    if (!["duplicate", "failure", "filtered"].includes(kind)) return;
    const rows = kind === "failure" ? state.failureLog || [] : kind === "filtered" ? state.filteredLog || [] : state.duplicateLog || [];
    const row = rows.find(item => String(item.eventId) === eventId);
    if (!row || row.retryAvailable !== true || row.resolution === "downloaded" || row.resolution === "existing" || state.sync && state.sync.running) return;
    command(kind === "failure" ? "retryFailure" : kind === "filtered" ? "retryFiltered" : "retryDuplicate", {eventId: row.eventId});
  }
  function closeDuplicateReview() {
    if (!reviewToken) return;
    reviewToken = ""; reviewPending = false; reviewStopping = false; lastReviewSignature = "";
    $("duplicate-review-overlay").hidden = true;
    document.querySelector(".app-shell").removeAttribute("aria-hidden");
    document.body.classList.remove("has-duplicate-review");
    document.body.style.overflow = reviewBodyOverflow;
    const previous = reviewReturnFocus; reviewReturnFocus = null;
    if (previous && document.documentElement.contains(previous)) previous.focus();
    else if (activeTab === "search") $("music-search-submit").focus();
  }
  function renderDuplicateReview() {
    const review = state.duplicateReview || {}, token = String(review.token || "");
    if (!token || !review.song) { closeDuplicateReview(); return; }
    const opening = !reviewToken, changed = token !== reviewToken;
    if (opening) {
      reviewReturnFocus = document.activeElement;
      reviewBodyOverflow = document.body.style.overflow || "";
      closeSelectMenu(false);
      if ($("journal-detail-dialog").open) { $("journal-detail-dialog").close(); return true; }
    if ($("confirm-dialog").open) { $("confirm-dialog").close(); confirmCallback = null; }
    }
    if (changed) { reviewToken = token; reviewPending = false; reviewStopping = false; }
    $("duplicate-review-overlay").hidden = false;
    document.querySelector(".app-shell").setAttribute("aria-hidden", "true");
    document.body.classList.add("has-duplicate-review"); document.body.style.overflow = "hidden";
    const signature = JSON.stringify([token, review.song, review.existing, review.reason]);
    if (signature !== lastReviewSignature) {
      lastReviewSignature = signature;
      const historical = review.existing && review.existing.evidence === "history";
      $("duplicate-review-title").textContent = historical ? "נמצאה התאמה להורדה קודמת" : "נמצא קובץ שעשוי להתאים";
      $("duplicate-review-description").textContent = historical ? "בדקו את פרטי השיר וההורדה הקודמת לפני שממשיכים." : "בדקו את שני השירים לפני שממשיכים.";
      $("duplicate-review-reason").textContent = review.reason || (historical
        ? "הבדיקה מצאה התאמה בהיסטוריית ההורדות. אפשר לדלג או להוריד שוב."
        : "הבדיקה מצאה התאמה לקובץ שנמצא בתיקייה. אפשר לדלג או לשמור עותק נוסף.");
      $("duplicate-review-comparison").innerHTML = comparisonCard(review.song, false) + comparisonCard(review.existing, true);
    }
    $("duplicate-review-skip").disabled = reviewPending;
    $("duplicate-review-download").disabled = reviewPending;
    $("duplicate-review-stop").disabled = reviewStopping;
    $("duplicate-review-status").textContent = reviewPending
      ? reviewStopping ? "עוצר את ההורדה…" : "הבחירה נשלחה. ממתינים להמשך…"
      : "הבחירה חלה רק על השיר הזה.";
    if (opening || changed) $("duplicate-review-dialog").focus();
  }
  function resolveDuplicate(decision) {
    if (!reviewToken || reviewPending || !state.duplicateReview || String(state.duplicateReview.token) !== reviewToken) return;
    const token = reviewToken;
    reviewPending = true; renderDuplicateReview();
    if (!command("resolveDuplicate", {token: token, decision: decision})) { reviewPending = false; renderDuplicateReview(); }
  }
  function stopDuplicateReview() {
    if (!reviewToken || reviewStopping) return;
    reviewPending = true; reviewStopping = true; renderDuplicateReview();
    if (!command("stop")) { reviewPending = false; reviewStopping = false; renderDuplicateReview(); }
  }
  function homeSyncMessage(sync) {
    const message = String(sync.message || "");
    if (sync.running || !["done", "partial", "quota"].includes(sync.phase)) return message;
    const first = message.split(/\.\s+/u, 1)[0];
    if (sync.phase === "quota" && /^נשמרו |^לא נמצאו שירים/.test(first))
      return first + ". אין מספיק נפח במכסה להמשך ההורדה.";
    if (sync.phase === "partial" && /הורדות לא הצליחו/.test(message))
      return first + ". פרטי הכשל ביומן הפעילות.";
    if (sync.phase === "partial" && /חלק מהמקורות לא נבדקו/.test(message))
      return first + ". חלק מהמקורות לא נבדקו.";
    return first;
  }
  function renderSummary() {
    const sync = state.sync || {},
      settings = state.settings || defaults,
      stats = state.stats || {};
    const gesher = state.platform && state.platform.gesher === true;
    const running = !!sync.running,
      folderSet = !!settings.treeUri;
    const rangePending = catalogSavePending(), catalog = state.catalogInfo || {};
    const catalogCount = catalog.filter === catalogFilter && catalog.total != null ? catalog.total
      : catalog.byStatus && catalog.byStatus[catalogFilter] != null ? catalog.byStatus[catalogFilter]
      : catalogFilter === "new" ? catalog.eligibleCount : catalogFilter === "all" ? catalog.matchingCount : 0;
    $("catalog-count").textContent = rangePending ? "מעדכן את הנתונים…" : songCount(catalogCount);
    const unknownSizes = Number(catalog.unknownSizeCount) || 0, knownBytes = Number(catalog.eligibleBytes) || 0;
    $("catalog-pending-size").textContent = rangePending ? "" : unknownSizes > 0
      ? (knownBytes > 0 ? "נפח שנבדק: " + formatMb(knownBytes) + " · " : "") + unknownSizes.toLocaleString("he-IL") + " קבצים ללא נתון מהשרת"
      : "נפח להורדה: " + formatMb(knownBytes);
    $("general-usage-caption").textContent = "שימוש החודש: " + formatBytes(Number(stats.generalMonthBytes)||0);
    renderCatalogRange(rangePending);
    $("library-reset").disabled = running;
    $("library-action-note").hidden = !running;
    document.body.classList.toggle("is-running", running);
    $("top-status").textContent = running
      ? sync.phase === "searching" ? "מחפש" : "מעדכן"
      : sync.phase === "waiting"
        ? "ממתין"
        : sync.phase === "error"
          ? "העדכון לא הושלם"
          : "מוכן";
    $("hero-label").textContent = running
      ? sync.phase === "starting" ? "מתחיל עדכון" : sync.phase === "searching" ? "חיפוש שירים" : "העדכון פועל"
      : settings.autoEnabled
        ? "עדכון אוטומטי פעיל"
        : "עדכון ידני";
    $("hero-title").innerHTML = running
      ? sync.phase === "starting" ? "מתחילים…" : sync.phase === "searching" ? "החיפוש מתבצע" : "העדכון מתבצע"
      : folderSet
        ? "בדיקת שירים חדשים"
        : "צריך לבחור תיקייה";
    $("hero-message").textContent = running
      ? sync.message || "בודק את המקורות…"
      : settings.autoEnabled && state.schedulerError
        ? state.schedulerError
        : sync.message && sync.phase && sync.phase !== "idle"
          ? homeSyncMessage(sync)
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
          : sync.phase === "searching" ? "מחפש במקורות" : "בודק עדכונים";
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
      ? sync.phase === "searching" ? "עצירת החיפוש" : "עצירת העדכון"
      : "עדכון עכשיו";
    $("last-sync-text").innerHTML =
      icon("clock") +
      escape(
        sync.lastSync ? syncLabel(sync.lastSync) : "עדיין לא בוצע עדכון",
      );
    const dailyUsed = Number(stats.todayBytes) || 0, monthUsed = Number(stats.monthBytes) || 0;
    const dailyLimit = Number(stats.dailyLimitBytes) || settings.dailyLimitMb * 1048576;
    const monthlyLimit = Number(stats.monthlyLimitBytes) || settings.monthlyLimitMb * 1048576;
    const daily = bytes(dailyUsed), month = bytes(monthUsed);
    $("today-amount").textContent = daily.number; $("today-unit").textContent = daily.unit;
    $("month-amount").textContent = month.number; $("month-unit").textContent = month.unit;
    const dailyRatio = dailyLimit > 0 ? 100 * dailyUsed / dailyLimit : 0;
    const monthRatio = monthlyLimit > 0 ? 100 * monthUsed / monthlyLimit : 0;
    $("daily-quota-warning").hidden = !["daily","both"].includes(settings.quotaMode) || dailyRatio <= 75;
    $("monthly-usage").hidden = !["monthly","both"].includes(settings.quotaMode) || monthRatio <= 75;
    $("quota-fill").style.width = Math.min(100, dailyRatio) + "%";
    $("quota-fill").classList.toggle("full", dailyRatio >= 100);
    $("quota-caption").textContent = Math.floor(dailyRatio) + "% מתוך " + formatBytes(dailyLimit);
    $("monthly-quota-fill").style.width = Math.min(100, monthRatio) + "%";
    $("monthly-quota-fill").classList.toggle("full", monthRatio >= 100);
    $("monthly-usage-caption").textContent = Math.floor(monthRatio) + "% מתוך " + formatBytes(monthlyLimit);
    $("downloaded-count").textContent = (Number(stats.downloadedCount) || 0).toLocaleString("he-IL");
    $("downloaded-month-count").textContent = (Number(stats.downloadedThisMonth) || 0).toLocaleString("he-IL");
    $("folder-banner-title").textContent = folderSet
      ? "תיקיית שמירה: " + (settings.treeName || "התיקייה שנבחרה")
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
  function sourceCountsText(source) {
    const matching = Number(source.matchingCount) || 0;
    const eligible = Number(source.eligibleCount) || 0;
    const undated = Number(source.undatedCount) || 0;
    if (state.settings.continuousUpdates) {
      return songCount(matching) + (state.settings.dateMode === "new" ? " מאז תחילת העדכון" : " לפי הגדרת העדכון")
        + " · " + songCount(eligible) + " להורדה."
        + (Number(source.wordFilteredCount) > 0 ? " " + songCount(source.wordFilteredCount) + " סוננו לפי מילים או גודל." : "");
    }
    let text = songCount(matching) + " בטווח שנבחר" +
      " · " + eligible.toLocaleString("he-IL") +
      (eligible === 1 ? " שעדיין לא נשמר." : " שעדיין לא נשמרו.");
    if (source.id === "bot") {
      text = songCount(matching) + " מחודשי הארכיון שבטווח · " + eligible.toLocaleString("he-IL") +
        (eligible === 1 ? " שעדיין לא נשמר." : " שעדיין לא נשמרו.");
      if (undated > 0) text += " רשומות ישנות שטרם שויכו לחודש אינן נכללות בעדכון.";
    }
    const included = source.id === "bot" ? 0 : Number.isFinite(Number(source.includedUndatedCount))
      ? Number(source.includedUndatedCount)
      : state.settings.includeUndated && source.id !== "bot" ? undated : 0;
    if (included > 0) text += " כולל " + songCount(included) + " ללא תאריך.";
    if (source.id !== "bot" && undated > included) text += " " + songCount(undated - included) + " ללא תאריך " +
      (undated - included === 1 ? "לא נכלל." : "לא נכללים.");
    if (Number(source.wordFilteredCount) > 0) text += " " + songCount(source.wordFilteredCount) +
      (Number(source.wordFilteredCount) === 1 ? " סונן" : " סוננו") + " לפי המילים שהוגדרו.";
    return text;
  }
  function driveNode(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text) element.textContent = text;
    return element;
  }
  function driveEntryHeading(index) {
    const row = driveSourcesDraft[index], label = row.name.trim() || "תיקייה " + (index + 1);
    $("drive-source-heading-" + index).textContent = label;
    $("drive-source-remove-" + index).setAttribute("aria-label", "הסרת " + label + " מהמקורות");
    $("drive-source-enabled-" + index).setAttribute("aria-label", "עדכון מהתיקייה " + label);
  }
  function renderDriveEditor() {
    const list = $("drive-source-list");
    while (list.firstChild) list.removeChild(list.firstChild);
    driveSourcesDraft.forEach((row, index) => {
      const card = driveNode("section", "drive-source-entry");
      card.id = "drive-source-entry-" + index;
      card.setAttribute("aria-labelledby", "drive-source-heading-" + index);
      const heading = card.appendChild(driveNode("div", "drive-source-heading"));
      const title = heading.appendChild(driveNode("h3"));
      title.id = "drive-source-heading-" + index; title.setAttribute("dir", "auto");
      const remove = heading.appendChild(driveNode("button", "drive-source-remove", "הסרה"));
      remove.id = "drive-source-remove-" + index; remove.type = "button";
      remove.addEventListener("click", () => {
        driveSourcesDraft.splice(index, 1);
        if (!driveSourcesDraft.length) $("driveEnabled").checked = false;
        markDirty(true); renderDriveEditor();
        const next = $("drive-source-name-" + Math.min(index, driveSourcesDraft.length - 1));
        (next || $("add-drive-source")).focus();
      });
      ["name", "url"].forEach((field) => {
        const group = card.appendChild(driveNode("div", "field"));
        const inputId = "drive-source-" + field + "-" + index;
        const label = group.appendChild(driveNode("label", "", field === "name" ? "שם לתיקייה (לא חובה)" : "קישור לתיקייה"));
        label.setAttribute("for", inputId);
        const input = group.appendChild(driveNode("input"));
        input.id = inputId; input.type = field === "url" ? "url" : "text";
        input.value = row[field]; input.setAttribute("dir", "rtl");
        input.setAttribute("autocomplete", "off");
        input.setAttribute("placeholder", field === "url" ? "https://drive.google.com/drive/folders/…" : "למשל: אלבומים חדשים");
        if (field === "url") { input.setAttribute("inputmode", "url"); input.setAttribute("spellcheck", "false"); }
        const edited = () => {
          row[field] = input.value;
          if (field === "url") row.id = "";
          markDirty(true); driveEntryHeading(index); renderDriveSourceHealth();
        };
        input.addEventListener("input", edited); input.addEventListener("change", edited);
      });
      const toggle = card.appendChild(driveNode("label", "setting-row drive-source-toggle"));
      const toggleText = toggle.appendChild(driveNode("span"));
      toggleText.appendChild(driveNode("strong", "", "עדכון מהתיקייה"));
      const toggleSwitch = toggle.appendChild(driveNode("span", "switch"));
      const enabled = toggleSwitch.appendChild(driveNode("input"));
      enabled.id = "drive-source-enabled-" + index; enabled.type = "checkbox"; enabled.checked = row.enabled;
      toggleSwitch.appendChild(driveNode("span"));
      enabled.addEventListener("change", () => {
        row.enabled = enabled.checked; markDirty(true); renderDriveSourceHealth();
      });
      const status = card.appendChild(driveNode("p", "drive-folder-status"));
      status.id = "drive-source-status-" + index;
      const counts = card.appendChild(driveNode("p", "source-counts"));
      counts.id = "drive-source-counts-" + index; counts.hidden = true;
      list.appendChild(card);
      driveEntryHeading(index);
    });
    $("drive-sources-empty").hidden = driveSourcesDraft.length > 0;
    $("add-drive-source").disabled = driveSourcesDraft.length >= 20;
    $("drive-source-limit").textContent = driveSourcesDraft.length >= 20
      ? "נוספו 20 תיקיות. אפשר להסיר תיקייה כדי להוסיף אחרת."
      : driveSourcesDraft.length ? driveSourcesDraft.length + " מתוך 20 תיקיות" : "עד 20 תיקיות";
    driveEditorRendered = true;
    renderDriveSourceHealth();
  }
  function renderDriveSourceHealth(drive) {
    if (!drive) drive = (Array.isArray(state.sources) ? state.sources : Object.values(state.sources || {}))
      .find(source => source && source.id === "drive") || {};
    const folders = Array.isArray(drive.folders) ? drive.folders : [];
    const saved = driveSourcesFrom(state.settings);
    driveSourcesDraft.forEach((row, index) => {
      const card = $("drive-source-entry-" + index), status = $("drive-source-status-" + index);
      const counts = $("drive-source-counts-" + index);
      if (!card || !status || !counts) return;
      const savedRow = saved.find(item => item.url === row.url.trim());
      const health = savedRow && folders.find(item => item && item.id === savedRow.id);
      card.classList.remove("good", "bad", "partial", "disabled");
      counts.hidden = true; counts.textContent = "";
      if (!row.enabled || !$("driveEnabled").checked) {
        card.classList.add("disabled");
        status.textContent = row.enabled ? "העדכון מ־Drive כבוי." : "התיקייה כבויה.";
      } else if (!savedRow || !savedRow.enabled || !state.settings.driveEnabled) {
        status.textContent = "התיקייה תיבדק אחרי שמירת המקורות והפעלת עדכון.";
      } else if (!health) {
        status.textContent = "עדיין לא נבדקה התיקייה.";
      } else {
        if (health.status === "error" || health.error) {
          card.classList.add("bad"); status.textContent = health.message || health.error || "לא הצלחנו לבדוק את התיקייה.";
        } else if (health.status === "partial") {
          card.classList.add("partial"); status.textContent = health.message || "רק חלק מתוכן התיקייה נטען.";
        } else if (health.status === "disabled") {
          status.textContent = "התיקייה תיבדק בעדכון הבא.";
        } else if (health.status === "ok" || health.lastSuccess) {
          card.classList.add("good"); status.textContent = "התיקייה זמינה.";
        } else status.textContent = health.message || "עדיין לא נבדקה התיקייה.";
        if (typeof health.matchingCount === "number") {
          counts.hidden = false; counts.textContent = sourceCountsText(health);
        }
      }
    });
  }
  function renderSources() {
    const lookup = {};
    (Array.isArray(state.sources)
      ? state.sources
      : Object.values(state.sources || {})
    ).forEach((source) => {
      if (source && source.id) lookup[source.id] = source;
    });
    ["nigun", "news", "bot", "drive", "shmil"].forEach((id) => {
      const card = document.querySelector('[data-source-id="' + id + '"]');
      const el = document.querySelector('[data-source-status="' + id + '"]');
      const source = lookup[id];
      let counts = $("source-counts-" + id);
      if (!counts) {
        counts = document.createElement("p");
        counts.id = "source-counts-" + id;
        counts.className = "source-counts";
        card.appendChild(counts);
      }
      const enabled =
        !!state.settings[
          id === "drive"
            ? "driveEnabled"
            : "source" + id[0].toUpperCase() + id.slice(1)
        ];
      const status = String((source && source.status) || "");
      const hasCounts = source && typeof source.matchingCount === "number";
      counts.hidden = !enabled || !hasCounts;
      counts.textContent = "";
      if (enabled && hasCounts) counts.textContent = sourceCountsText(source);
      card.classList.remove("good", "bad", "partial", "disabled");
      if (!enabled) {
        card.classList.add("disabled");
        el.textContent = "המקור כבוי";
      } else if (id === "drive" && !driveSourcesFrom(state.settings).some(row => row.enabled)) {
        card.classList.add("disabled"); counts.hidden = true;
        el.textContent = "אין כרגע תיקיית Drive פעילה.";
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
        el.textContent = hasCounts ? "המקור זמין" :
          source.message ||
          (Number(source.count) || 0).toLocaleString("he-IL") +
            " שירים במאגר המקור, לפני סינון תאריכים";
      } else
        el.textContent =
          (source && source.message) ||
          (id === "drive" && !driveSourcesFrom(state.settings).length
            ? "עדיין לא נוספו תיקיות"
            : "עדיין לא בוצע עדכון");
    });
    renderDriveSourceHealth(lookup.drive);
  }
  function updateDateMode() {
    document.querySelectorAll("[data-date-mode]").forEach((button) => {
      const selected = button.dataset.dateMode === dateMode;
      button.classList.toggle("selected", selected);
      button.setAttribute("aria-pressed", String(selected));
    });
    $("new-updates-help").hidden = false;
    $("new-updates-help").textContent = dateMode === "new" ? "כל השירים מיום הפעלת האפשרות ואילך, גם לאחר ימים שבהם לא בוצע עדכון." : dateMode === "recent" ? "כולל ימים קודמים כפי שנבחרו, בנוסף לכל העדכונים העתידיים." : "כולל את טווח העבר שנבחר, בנוסף לכל העדכונים העתידיים.";
    $("lookback-field").hidden = dateMode !== "recent";
    $("date-range-fields").hidden = dateMode !== "range";
    if (dateMode === "range") renderCalendarRange("settings");
  }
  function renderStorageAccess() {
    const platform = state.platform || {};
    const sharedDetails = document.querySelector(".shared-folder-details");
    if (sharedDetails) sharedDetails.hidden = !platform.gesher && !platform.desktopPlayerAvailable;
    const access = state.storageAccess || {};
    const granted = access.granted === true;
    const gesher = state.platform && state.platform.gesher === true;
    $("pick-folder-label").textContent = gesher
      ? "בחירת תיקייה ב־Windows"
      : "בחירת תיקייה";
    // Gesher 0.3.0 has no Android Doze allowlist; its battery-list intent opens
    // the generic Control Center. Keep this Android troubleshooting help local
    // to ordinary Android, including its emulators, until a capability is exposed.
    $("background-updates-card").hidden = gesher;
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
  function closeSelectMenu(restoreFocus) {
    if (!openSelect) return false;
    const control = openSelect;
    openSelect = null;
    control.menu.hidden = true;
    control.trigger.setAttribute("aria-expanded", "false");
    control.trigger.removeAttribute("aria-activedescendant");
    control.trigger.classList.remove("open");
    if (restoreFocus) control.trigger.focus();
    return true;
  }
  function positionSelectMenu() {
    if (!openSelect) return;
    const control = openSelect, bounds = control.trigger.getBoundingClientRect();
    const viewportWidth = window.innerWidth || document.documentElement.clientWidth || 360;
    const viewportHeight = window.innerHeight || document.documentElement.clientHeight || 600;
    const nav = document.querySelector(".bottom-nav").getBoundingClientRect();
    const lowerEdge = nav.top > 0 ? Math.min(viewportHeight - 12, nav.top - 8) : viewportHeight - 12;
    if (bounds.bottom < 12 || bounds.top > lowerEdge) { closeSelectMenu(false); return; }
    const width = Math.max(0, Math.min(Math.max(bounds.width, 220), viewportWidth - 24));
    control.menu.style.width = width + "px";
    control.menu.style.left = Math.max(12, Math.min(bounds.right - width, viewportWidth - width - 12)) + "px";
    const below = Math.max(0, lowerEdge - bounds.bottom - 6), above = Math.max(0, bounds.top - 18);
    const upward = below < Math.min(control.menu.scrollHeight, 180) && above > below;
    const available = Math.max(48, Math.min(360, upward ? above : below));
    control.menu.style.maxHeight = available + "px";
    const height = Math.min(control.menu.scrollHeight, available);
    control.menu.style.top = (upward ? Math.max(12, bounds.top - height - 6) : Math.max(12, bounds.bottom + 6)) + "px";
  }
  function highlightSelectOption(control) {
    control.items.forEach((item, index) => item.node.classList.toggle("highlighted", index === control.active));
    const item = control.items[control.active];
    if (!item) return;
    control.trigger.setAttribute("aria-activedescendant", item.node.id);
    const top = item.node.offsetTop, bottom = top + item.node.offsetHeight;
    if (top < control.menu.scrollTop) control.menu.scrollTop = top;
    else if (bottom > control.menu.scrollTop + control.menu.clientHeight)
      control.menu.scrollTop = bottom - control.menu.clientHeight;
  }
  function refreshSelectControl(id) {
    const control = selectControls[id];
    if (!control) return;
    const selected = control.items.findIndex(item => item.value === control.select.value);
    const index = selected === -1 ? 0 : selected;
    control.value.textContent = control.items[index] ? control.items[index].label : "";
    control.trigger.disabled = !!control.select.disabled;
    control.items.forEach(item => item.node.setAttribute("aria-selected", String(item.value === control.select.value)));
    if (control.previousValue !== control.select.value) {
      control.active = index;
      control.previousValue = control.select.value;
      if (openSelect === control) highlightSelectOption(control);
    }
  }
  function openSelectMenu(control) {
    if (control.select.disabled || !control.items.length) return;
    closeSelectMenu(false);
    refreshSelectControl(control.select.id);
    control.active = Math.max(0, control.items.findIndex(item => item.value === control.select.value));
    openSelect = control;
    control.menu.hidden = false;
    control.trigger.setAttribute("aria-expanded", "true");
    control.trigger.classList.add("open");
    control.trigger.focus();
    positionSelectMenu(); highlightSelectOption(control);
  }
  function chooseSelectOption(control, index) {
    const item = control.items[index];
    if (!item) return;
    const changed = control.select.value !== item.value;
    control.select.value = item.value;
    refreshSelectControl(control.select.id);
    closeSelectMenu(true);
    if (changed) {
      const event = document.createEvent("Event");
      event.initEvent("change", true, false);
      control.select.dispatchEvent(event);
    }
  }
  function buildSelectOptions(control, choices) {
    if (openSelect === control) closeSelectMenu(false);
    while (control.menu.firstChild) control.menu.removeChild(control.menu.firstChild);
    control.items = []; control.previousValue = null;
    choices.forEach(option => {
      if (option.disabled) return;
      const node = document.createElement("div"), index = control.items.length;
      node.id = control.select.id + "-option-" + index; node.className = "select-option"; node.tabIndex = -1;
      node.setAttribute("role", "option"); node.textContent = String(option.label == null ? option.textContent : option.label).trim();
      node.setAttribute("aria-label", node.textContent);
      node.addEventListener("mousedown", event => event.preventDefault());
      node.addEventListener("click", () => chooseSelectOption(control, index));
      control.menu.appendChild(node); control.items.push({ value: String(option.value), label: node.textContent, node });
    });
  }
  function setupSelectControls() {
    Array.from(document.querySelectorAll("select[data-setting]")).concat(Array.from(document.querySelectorAll("select[data-calendar-part]"))).forEach(select => {
      const wrapper = $(select.id + "-control"), label = $(select.id + "-label");
      if (!wrapper || !label) return;
      const trigger = document.createElement("button");
      trigger.id = select.id + "-trigger"; trigger.type = "button"; trigger.className = "select-trigger";
      trigger.setAttribute("role", "combobox"); trigger.setAttribute("aria-haspopup", "listbox");
      trigger.setAttribute("aria-expanded", "false"); trigger.setAttribute("aria-autocomplete", "none");
      const value = document.createElement("span"); value.id = select.id + "-value"; trigger.appendChild(value);
      trigger.setAttribute("aria-labelledby", label.id + " " + value.id);
      const menu = document.createElement("div");
      menu.id = select.id + "-menu"; menu.className = "select-menu"; menu.hidden = true;
      menu.setAttribute("role", "listbox"); menu.setAttribute("aria-labelledby", label.id); menu.setAttribute("dir", "rtl");
      trigger.setAttribute("aria-controls", menu.id);
      const control = { select, trigger, value, menu, items: [], active: 0, previousValue: null, search: "", searchAt: 0 };
      buildSelectOptions(control, Array.from(select.options));
      trigger.addEventListener("click", () => openSelect === control ? closeSelectMenu(false) : openSelectMenu(control));
      trigger.addEventListener("keydown", event => {
        const key = event.key;
        if (key === "Tab") { if (openSelect === control) closeSelectMenu(false); return; }
        if (key === "Escape") { if (closeSelectMenu(true)) event.preventDefault(); return; }
        if (key === "Enter" || key === " " || key === "Spacebar") {
          event.preventDefault();
          if (openSelect === control) chooseSelectOption(control, control.active);
          else openSelectMenu(control);
          return;
        }
        if (["ArrowDown", "ArrowUp", "Home", "End"].includes(key)) {
          event.preventDefault();
          const wasOpen = openSelect === control;
          if (!wasOpen) openSelectMenu(control);
          if (key === "Home") control.active = 0;
          else if (key === "End") control.active = control.items.length - 1;
          else if (wasOpen) control.active = Math.max(0, Math.min(control.items.length - 1, control.active + (key === "ArrowDown" ? 1 : -1)));
          highlightSelectOption(control); return;
        }
        if (key && key.length === 1 && !event.ctrlKey && !event.altKey && !event.metaKey) {
          event.preventDefault();
          if (openSelect !== control) openSelectMenu(control);
          control.search = Date.now() - control.searchAt > 700 ? key : control.search + key;
          control.searchAt = Date.now();
          const index = control.items.findIndex(item => normalize(item.label).startsWith(normalize(control.search)));
          if (index !== -1) { control.active = index; highlightSelectOption(control); }
        }
      });
      selectControls[select.id] = control;
      wrapper.appendChild(trigger); document.body.appendChild(menu);
      label.setAttribute("for", trigger.id);
      select.hidden = true; select.tabIndex = -1; select.setAttribute("aria-hidden", "true");
      wrapper.classList.add("enhanced"); refreshSelectControl(select.id);
    });
    document.addEventListener("click", event => {
      if (openSelect && !openSelect.trigger.contains(event.target) && !openSelect.menu.contains(event.target)) closeSelectMenu(false);
    });
    document.addEventListener("focusin", event => {
      if (openSelect && !openSelect.trigger.contains(event.target) && !openSelect.menu.contains(event.target)) closeSelectMenu(false);
    });
    document.addEventListener("scroll", positionSelectMenu, true);
    window.addEventListener("resize", positionSelectMenu);
  }
  function applyTheme(value, forceNative) {
    const theme = value === "light" || value === "dim" ? value : "dark";
    const previous = document.documentElement.getAttribute("data-theme");
    document.documentElement.setAttribute("data-theme", theme);
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta)
      meta.setAttribute("content", theme === "light" ? "#f5f6fa" : theme === "dim" ? "#242D3D" : "#0b1017");
    if ((previous !== theme || forceNative) && nativeAvailable())
      command("previewTheme", { theme: theme });
  }
  function highlightQuota() {
    const mode = $("quotaMode").value;
    $("daily-quota-fields").hidden = !["daily","both"].includes(mode);
    $("monthly-quota-fields").hidden = !["monthly","both"].includes(mode);
    const general = $("generalQuotaMode").value;
    $("general-monthly-fields").hidden = general !== "monthly";
    $("duplicate-priority-field").hidden = !$("preferSmaller").checked;
    $("quota-combined-help").hidden = mode !== "both";
    $("quota-limits").classList.toggle("combined-quotas", mode === "both");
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
      const value = input.id === "generalQuotaMode" ? (settings.generalQuotaMode === "none" ? "none" : "monthly") : settings[input.dataset.setting];
      if (input.type === "checkbox") input.checked = !!value;
      else if (/monthlyLimitMb/i.test(input.id)) input.value = Number(value || defaults[input.id]) / 1024;
      else input.value = value == null ? "" : value;
      refreshSelectControl(input.id);
    });
    const folders = driveSourcesFrom(settings);
    if (!driveEditorRendered || JSON.stringify(folders) !== JSON.stringify(driveSourcesDraft)) {
      driveSourcesDraft = folders;
      renderDriveEditor();
    }
    const order = sourceOrderFrom(settings);
    if (JSON.stringify(order) !== JSON.stringify(sourceOrderDraft)) {
      sourceOrderDraft = order;
      renderSourceOrder();
    }
    const excludedWords = excludedWordsFrom(settings);
    if (JSON.stringify(excludedWords) !== JSON.stringify(excludedWordsDraft)) {
      excludedWordsDraft = excludedWords; renderExcludedWords();
    }
    dateMode = ["new","recent","range"].includes(settings.dateMode) ? settings.dateMode : "range";
    updateDaysDraft = Number(settings.updateDays) & 127; renderUpdateDays();
    updateRangeSeeded = settings.dateMode === "range" && !!settings.dateFrom && !!settings.dateTo;
    if (dateMode === "range" && !updateRangeSeeded) {
      const range = currentCalendarDefaults();
      if (range) { $("dateFrom").value = range.hebrewMonthStart; $("dateTo").value = range.today; updateRangeSeeded = true; }
      else if (!$("dateFrom").value || !$("dateTo").value) {
        const today = new Date(); $("dateFrom").value = localDateValue(new Date(today.getFullYear(), today.getMonth(), 1)); $("dateTo").value = localDateValue(today); updateRangeSeeded = true;
      }
    }
    updateDateMode();
    highlightQuota();
    folderExample();
    applyTheme($("theme").value);
    hydrated = true;
  }
  function scheduleAutoSave() {
    clearTimeout(autoSaveTimer);
    if (!hydrated || !dirty || pendingSave) return;
    autoSaveTimer = setTimeout(() => { autoSaveTimer = 0; if (dirty && !pendingSave) saveSettings(true); }, 650);
  }
  function markDirty(value, schedule = true) {
    dirty = value;
    if (value) { editRevision++; if (schedule) scheduleAutoSave(); }
    else clearTimeout(autoSaveTimer);
    document.querySelector(".unsaved-dot").hidden = true;
    ["save-settings", "save-sources"].forEach((id) =>
      $(id).classList.toggle("dirty", dirty),
    );
    ["settings-save-note", "sources-save-note"].forEach(id => { $(id).textContent = ""; $(id).hidden = true; });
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
    const sequence = Number(next.snapshotSequence) || 0;
    if (sequence && sequence < lastSnapshotSequence) return;
    if (sequence) lastSnapshotSequence = sequence;
    // Native publications may carry an older/default query. They still update
    // progress and settings, but must not replace an active searched list.
    if (nativeSearchAvailable()) {
      next = Object.assign({}, next);
      let staleQuery = false;
      if (activeTab === "home" && next.catalogInfo && (next.catalogInfo.query !== "" || next.catalogInfo.filter !== catalogFilter)) {
        // Saving a different range can acknowledge settings with the default
        // all-status page. Keep its fresh summary, but wait for the pending
        // status page instead of briefly reviving rows from the previous range.
        if (catalogSavePending()) next.songs = [];
        else { delete next.songs; delete next.catalogInfo; }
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
      if (activeTab === "journal") {
        ["duplicate", "failure", "filtered"].forEach(kind => {
          const infoKey = kind + "LogInfo", rowsKey = kind + "Log";
          if (next[infoKey] && next[infoKey].query !== searchValue("activity-log")) {
            delete next[infoKey]; delete next[rowsKey]; staleQuery = true;
          }
        });
      }
      if (staleQuery) scheduleSearch();
    }
    if (musicSearchRequest && next.searchInfo && !searchRequestMatches(next.searchInfo)) {
      // A delayed result belongs to another manual search. Keep its progress
      // updates, but do not let its rows or completion IDs alter this search.
      next = Object.assign({}, next);
      ["searchInfo", "searchSongs", "searchSources", "searchCompletedIds", "searchCompletionEvents"].forEach(key => { delete next[key]; });
    }
    if (next.settings) {
      const incoming = next.settings, previous = state.settings || defaults;
      // Preserve the date controls if a partial snapshot omits their values.
      // Legacy snapshots that explicitly specify only lookbackDays represent recent days.
      next = Object.assign({}, next, {settings: Object.assign({}, incoming, {
        dateMode: incoming.dateMode || (incoming.lookbackDays != null ? "recent" : previous.dateMode),
        dateFrom: incoming.dateFrom != null ? incoming.dateFrom : previous.dateFrom,
        dateTo: incoming.dateTo != null ? incoming.dateTo : previous.dateTo,
        driveSources: driveSourcesFrom(incoming)
      })});
    }
    state = Object.assign({}, state, next);
    state.settings = Object.assign({}, defaults, state.settings);
    if (state.calendarDefaults) seedSearchDates();
    consumeSearchCompletions(next);
    reconcileSelection(next.searchSongs || [], null, "search");
    if (!musicSearchRequest && state.searchInfo && state.searchInfo.requestKey) {
      musicSearchRequest = searchRequestFromInfo(state.searchInfo);
      if (musicSearchRequest) {
        if (musicSearchRequest.mode === "name" && !$("music-search-query").value) $("music-search-query").value = musicSearchRequest.query;
        if (musicSearchRequest.mode === "dates" && !dateSearchSeeded) {
          $("music-search-date-from").value = musicSearchRequest.dateFrom;
          $("music-search-date-to").value = musicSearchRequest.dateTo;
          dateSearchSeeded = true;
        }
      }
    }
    if (musicSearchPending && searchRequestMatches(state.searchInfo) && state.searchInfo.status && state.searchInfo.status !== "idle") {
      clearTimeout(musicSearchTimer); musicSearchTimer = 0; musicSearchPending = false;
    }
    const group = selections.search;
    if (group.pending && (state.sync && state.sync.running || !group.items.size)) finishSelectionDispatch("search");
    else renderSelectionControls("search");
    let restoreThemePreview = false;
    if (pendingSave && pendingSettings) {
      const keys = Array.from(document.querySelectorAll("[data-setting]"))
        .map((input) => input.dataset.setting)
        .concat("dateMode", "updateDays");
      const saved = keys.every(
        (key) => state.settings[key] === pendingSettings[key],
      ) && driveSourcesComparable(state.settings) === driveSourcesComparable(pendingSettings)
        && sourceOrderComparable(state.settings) === sourceOrderComparable(pendingSettings)
        && excludedWordsComparable(state.settings) === excludedWordsComparable(pendingSettings);
      if (saved) {
        pendingSave = false;
        pendingSettings = null;
        if (editRevision === pendingSaveRevision) markDirty(false);
        else { restoreThemePreview = $("theme").value !== state.settings.theme; scheduleAutoSave(); }
      } else if (Date.now() - pendingSaveAt > 120000) {
        pendingSave = false;
        pendingSettings = null;
        markDirty(true, false);
        message("לא התקבל אישור לשמירה. שנו שוב את הערך כדי לנסות מחדש.", true);
      }
    }
    if (!hydrated || !dirty) hydrateSettings();
    else {
      folderExample();
      applyTheme($("theme").value, restoreThemePreview);
    }
    renderCalendarRange("search");
    renderSummary();
    renderSources();
    renderStorageAccess();
    const repair = String(state.settings.repairWarning || "");
    $("settings-repair-notice").hidden = !repair;
    if ($("settings-repair-message").textContent !== repair) $("settings-repair-message").textContent = repair;
    renderMusicSearch();
    if (activeTab === "home") renderCatalog();
    if (activeTab === "library") renderLibrary();
    if (activeTab === "journal") renderActivityLog();
    renderDuplicateReview();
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
      const libraryQuery = activeTab === "library" ? searchValue("library") : "";
      const journalQuery = activeTab === "journal" ? searchValue("activity-log") : "";
      const requestedCatalogFilter = activeTab === "home" ? catalogFilter : "all";
      receive(typeof window.Native.snapshotWithAllQueries === "function"
        ? window.Native.snapshotWithAllQueries("", libraryQuery, requestedCatalogFilter, journalQuery)
        : nativeSearchAvailable() ? window.Native.snapshotWithQueries("", libraryQuery, requestedCatalogFilter) : window.Native.snapshot());
    } catch (_) {
      /* A subsequent native snapshot can recover. */
    }
  }
  function saveSettings(automatic = false) {
    automatic = automatic === true;
    clearTimeout(autoSaveTimer);
    if (automatic && pendingSave) return;
    if (dateMode === "range" && !calendarDraftValid("settings")) { if (!automatic) navigate("settings"); return; }
    if (!automatic && $("excluded-word-input").value.trim() && !addExcludedWord()) { navigate("settings"); $("excluded-word-input").focus(); return; }
    const settings = Object.assign({}, state.settings);
    delete settings.repairWarning;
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
          (!/monthlyLimitMb/i.test(input.id) && !Number.isInteger(value)) || (input.value === "")
        ) {
          // An unfinished value in the inactive mode must not block a valid
          // explicit range. Keep its saved value for the next mode switch.
          if ((input.id === "lookbackDays" && dateMode !== "recent") ||
              (input.id === "dailyLimitMb" && !["daily","both"].includes($("quotaMode").value)) ||
              (["monthlyLimitMb", "quotaResetDay"].includes(input.id) && !["monthly","both"].includes($("quotaMode").value)) ||
              (["generalMonthlyLimitMb","generalQuotaResetDay"].includes(input.id) && $("generalQuotaMode").value !== "monthly")) {
            settings[input.id] = state.settings[input.id] || defaults[input.id];
            return;
          }
          invalid = input;
        }
        settings[input.dataset.setting] = /monthlyLimitMb/i.test(input.id) ? Math.round(value * 1024) : value;
      } else settings[input.dataset.setting] = input.value.trim();
    });
    settings.dateMode = dateMode;
    if (settings.continuousUpdates) settings.includeUndated = false;
    settings.updateDays = updateDaysDraft;
    settings.duplicateMode = "smart";
    settings.sourceOrder = sourceOrderDraft.slice();
    settings.excludedTitleWords = excludedWordsDraft.slice();
    settings.driveSources = driveSourcesFrom({ driveSources: driveSourcesDraft });
    settings.driveFolderUrl = settings.driveSources.length ? settings.driveSources[0].url : "";
    if (invalid) {
      if (automatic) { $("settings-save-note").textContent = "יש להשלים ערך תקין כדי לשמור."; $("settings-save-note").hidden = false; return; }
      message(
        invalid.id === "quotaResetDay" ? "הזינו יום חידוש בין 1 ל־31." : invalid.id === "monthlyLimitMb" ? "הזינו מכסה חודשית תקינה ב־GB, עד 1000." : invalid.id !== "lookbackDays" ? "הזינו מכסה יומית תקינה ב־MB." : "הזינו מספר ימים בין 1 ל־36,500.",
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
    if (dateMode === "range" && (!settings.dateFrom || settings.dateFrom > localDateValue(new Date()))) {
      message("בחרו תאריך התחלה שאינו בעתיד.", true);
      return;
    }
    if (settings.driveSources.length > 20) {
      message("אפשר להוסיף עד 20 תיקיות Drive.", true);
      navigate("sources"); return;
    }
    const emptyFolder = settings.driveSources.findIndex(row => !row.url);
    if (emptyFolder !== -1) {
      if (automatic) return;
      message("צריך להוסיף קישור לתיקייה " + (emptyFolder + 1) + ", או להסיר אותה מהרשימה.", true);
      navigate("sources");
      $("drive-source-url-" + emptyFolder).focus();
      return;
    }
    if (settings.driveEnabled && !settings.driveSources.length) {
      if (automatic) return;
      message("צריך להוסיף תיקייה לפני שמפעילים את Drive.", true);
      navigate("sources"); $("add-drive-source").focus();
      return;
    }
    if (
      !settings.sourceNigun &&
      !settings.sourceNews &&
      !settings.sourceBot &&
      !settings.sourceShmil &&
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
  function renderUpdateDays() {
    document.querySelectorAll("[data-update-day]").forEach(b => {
      const on = !!(updateDaysDraft & (1 << Number(b.dataset.updateDay)));
      b.classList.toggle("selected", on); b.setAttribute("aria-pressed", String(on));
    });
  }
  function showSettingsPage(page) {
    const aliases = {dates: "schedule", filter: "quotas", duplicates: "quotas"};
    settingsPage = aliases[page] || page || "";
    const titles = {schedule: "עדכונים ותזמון", quotas: "מכסות וסינון", storage: "אחסון ושמירה", appearance: "תצוגה"};
    $("settings-title").textContent = titles[settingsPage] || "הגדרות";
    document.body.classList.toggle("settings-detail", !!settingsPage);
    $("settings-menu").hidden = !!settingsPage;
    $("settings-back").hidden = !settingsPage;
    document.querySelectorAll("[data-settings-page]").forEach(s => { s.hidden = s.dataset.settingsPage !== settingsPage; });
    closeSelectMenu(false);
    resetScreenScroll("settings");
  }
  function navigate(tab) {
    closeSelectMenu(false);
    if (!["home", "search", "library", "journal", "sources", "settings"].includes(tab)) tab = "home";
    if (tab === "settings" && activeTab !== tab) showSettingsPage("");
    activeTab = tab;
    document.body.classList.toggle("settings-active", tab === "settings");
    document.body.classList.toggle("non-home", tab !== "home");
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
    if (tab === "search") { setSongMode(songMode, false); renderMusicSearch(); }
    if (tab === "home") renderCatalog();
    if (tab === "library") renderLibrary();
    if (tab === "journal") renderActivityLog();
    resetScreenScroll(tab);
    poll();
  }
  function resetScreenScroll(tab) {
    // Run after revealing the destination. Reset both document scroll models
    // used by older WebViews, plus the screen/container if either scrolls.
    window.scrollTo(0, 0);
    const scroller = document.scrollingElement || document.documentElement;
    scroller.scrollTop = 0;
    document.documentElement.scrollTop = 0;
    document.body.scrollTop = 0;
    document.querySelector(".app-shell").scrollTop = 0;
    $("screen-" + tab).scrollTop = 0;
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
      if (pendingSave) { message("ממתין לשמירה אוטומטית של ההגדרות.", false); return; }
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
        "נבדוק אילו שירים כבר נמצאים בתיקייה כדי לא להוריד שוב את אותו קובץ. קבצים שנמצאו יופיעו בספרייה, גם אחרי איפוס הרשימה. הסריקה לא משנה את הקבצים.",
        "סריקת התיקייה",
        () => command("indexFolder"),
      );
    } else if (actionName === "resetLibrary") {
      if (state.sync && state.sync.running) {
        message("אפשר לאפס את הרשימה אחרי שהעדכון או הסריקה יסתיימו.", false);
        return;
      }
      // Native owns the confirmation and rechecks the update/index lock when
      // accepted. Leave the visible rows intact until its confirmed snapshot.
      command("resetLibrary");
    } else if (actionName === "stop")
      confirm(
        state.sync.phase === "searching" ? "לעצור את החיפוש?" : "לעצור את העדכון?",
        state.sync.phase === "searching" ? "החיפוש ייפסק. אפשר לחפש שוב בכל עת." : "הקבצים שכבר נשמרו יישארו בתיקייה. אפשר להפעיל את העדכון שוב מאוחר יותר.",
        state.sync.phase === "searching" ? "עצירת החיפוש" : "עצירת העדכון",
        () => command("stop"),
      );
    else command(actionName, payload);
  }
  document.addEventListener("click", (event) => {
    if (reviewToken && !$("duplicate-review-dialog").contains(event.target)) {
      event.preventDefault(); $("duplicate-review-dialog").focus(); return;
    }
    const details = event.target.closest("[data-journal-details]");
    if (details) {
      const row = details.closest("[data-log-row]");
      const lines = Array.from(row.querySelectorAll(".activity-summary-context, .activity-summary-extra, .activity-status, time, .journal-comparison h3, .journal-comparison p, .activity-reason, .activity-filter-word, .field-help"))
        .map(field => field.textContent.trim()).filter(Boolean);
      $("journal-detail-title").textContent = details.textContent;
      $("journal-detail-text").textContent = lines.join("\n");
      const dialog = $("journal-detail-dialog");
      if (typeof dialog.showModal === "function") dialog.showModal();
      else window.alert([details.textContent].concat(lines).join("\n"));
      return;
    }
    const settingPage = event.target.closest("[data-settings-open]");
    if (settingPage) { showSettingsPage(settingPage.dataset.settingsOpen); return; }
    if (event.target.closest("#settings-back")) { showSettingsPage(""); return; }
    const weekday = event.target.closest("[data-update-day]");
    if (weekday) { updateDaysDraft ^= 1 << Number(weekday.dataset.updateDay); renderUpdateDays(); markDirty(true); return; }
    const nav = event.target.closest("[data-tab]");
    if (nav) {
      navigate(nav.dataset.tab);
      return;
    }
    const mode = event.target.closest("[data-song-mode]");
    if (mode) { setSongMode(mode.dataset.songMode, true); return; }
    const chip = event.target.closest("[data-filter]");
    if (chip && ["all", "new", "downloaded"].includes(chip.dataset.filter)) {
      catalogFilter = chip.dataset.filter; catalogLimit = 40;
      document.querySelectorAll("[data-filter]").forEach(button => {
        const selected = button.dataset.filter === catalogFilter;
        button.classList.toggle("selected", selected); button.setAttribute("aria-pressed", String(selected));
      });
      renderCatalog(true); poll(); return;
    }
    const logTab = event.target.closest("[data-log-kind]");
    if (logTab) {
      journalKind = ["failures", "filtered"].includes(logTab.dataset.logKind) ? logTab.dataset.logKind : "duplicates";
      journalLimit = 20;
      document.querySelectorAll("[data-log-kind]").forEach(button => {
        const chosen = button.dataset.logKind === journalKind;
        button.classList.toggle("selected", chosen); button.setAttribute("aria-pressed", String(chosen));
      });
      renderActivityLog(true); resetScreenScroll("journal"); poll(); return;
    }
    const retry = event.target.closest("[data-log-event]");
    if (retry) { retryLog(retry.dataset.logEvent, retry.dataset.logAction); return; }
    const a = event.target.closest("[data-action]");
    if (a) {
      action(a.dataset.action);
      return;
    }
    const song = event.target.closest("[data-song-action]");
    if (song) {
      if (song.dataset.songAction === "previewSong") { command("previewSong", {id:song.dataset.songId, requestKey:state.searchInfo && state.searchInfo.requestKey}); return; }
      if (song.dataset.songAction === "downloadSearch") {
        downloadSelected("search", song.dataset.songId); return;
      }
      if (song.dataset.songAction === "download" && !state.settings.treeUri) {
        command("pickFolder");
        return;
      }
      action(song.dataset.songAction, { id: song.dataset.songId });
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
      if (dateButton.dataset.dateMode === "range" && !updateRangeSeeded) {
        const range = currentCalendarDefaults();
        if (range) { $("dateFrom").value = range.hebrewMonthStart; $("dateTo").value = range.today; }
        updateRangeSeeded = true;
      }
      dateMode = dateButton.dataset.dateMode;
      updateDateMode();
      markDirty(true);
      return;
    }
    const calendarButton = event.target.closest("[data-range-calendar]");
    if (calendarButton) {
      const scope = calendarButton.dataset.calendarScope, choice = calendarButton.dataset.rangeCalendar;
      if (choice === "hebrew" && !calendarAvailable()) return;
      if (scope === "settings") { $("dateCalendar").value = choice; markDirty(true); }
      else { searchCalendar = choice; seedSearchDates(); }
      renderCalendarRange(scope, true);
      if (scope === "search") renderMusicSearch();
      return;
    }
  });
  document.addEventListener("change", event => {
    ["search"].forEach(scope => {
      const input = event.target.closest("[data-" + scope + "-select]");
      if (input) selectSong(scope, input.dataset[scope + "Select"], input.checked);
    });
  });
  ["search"].forEach(scope => {
    selectionElement(scope, "select-visible").addEventListener("click", () => selectVisibleSongs(scope));
    selectionElement(scope, "clear-selection").addEventListener("click", () => { selectionGroup(scope).items.clear(); renderSelectionControls(scope); });
    selectionElement(scope, "download-selected").addEventListener("click", () => downloadSelected(scope));
  });
  document.querySelectorAll("[data-setting]").forEach((input) => {
    input.addEventListener("input", () => {
      markDirty(true, input.type === "checkbox" || input.tagName === "SELECT");
      refreshSelectControl(input.id);
      if (["dailyLimitMb","quotaMode","generalQuotaMode","preferSmaller"].includes(input.id)) highlightQuota();
      if (input.id === "folderMode") folderExample();
    });
    input.addEventListener("change", () => {
      markDirty(true);
      refreshSelectControl(input.id);
      if (input.id === "folderMode") folderExample();
      if (["quotaMode","generalQuotaMode","preferSmaller"].includes(input.id)) highlightQuota();
      if (input.id === "theme") applyTheme(input.value);
      if (input.id === "driveEnabled") renderDriveSourceHealth();
    });
  });
  $("add-drive-source").addEventListener("click", () => {
    if (driveSourcesDraft.length >= 20) return;
    driveSourcesDraft.push({ id: "", url: "", name: "", enabled: true });
    markDirty(true); renderDriveEditor();
    $("drive-source-url-" + (driveSourcesDraft.length - 1)).focus();
  });
  ["music-search-query", "library-search", "activity-log-search"].forEach(id => {
    const input = $(id), clear = $(id + "-clear");
    clear.addEventListener("click", () => {
      input.value = "";
      if (id === "library-search") { libraryLimit = 40; renderLibrary(); scheduleSearch(); }
      else if (id === "activity-log-search") { journalLimit = 20; renderActivityLog(); scheduleSearch(); }
      input.focus();
    });
  });
  $("catalog-more").addEventListener("click", () => { catalogLimit += 40; renderCatalog(true); });
  $("library-search").addEventListener("input", () => {
    libraryLimit = 40;
    renderLibrary();
    scheduleSearch();
  });
  $("activity-log-search").addEventListener("input", () => {
    journalLimit = 20; renderActivityLog(); scheduleSearch();
  });
  $("activity-log-more").addEventListener("click", () => { journalLimit += 20; renderActivityLog(true); });
  $("excluded-word-add").addEventListener("click", addExcludedWord);
  $("excluded-word-input").addEventListener("input", () => excludedWordError(""));
  $("excluded-word-input").addEventListener("keydown", event => {
    if (event.key === "Enter") { event.preventDefault(); addExcludedWord(); }
  });
  $("duplicate-review-skip").addEventListener("click", () => resolveDuplicate("skip"));
  $("duplicate-review-download").addEventListener("click", () => resolveDuplicate("download"));
  $("duplicate-review-stop").addEventListener("click", stopDuplicateReview);
  document.addEventListener("keydown", event => {
    if (!reviewToken) return;
    if (event.key === "Escape") { event.preventDefault(); stopDuplicateReview(); return; }
    if (event.key !== "Tab") return;
    event.preventDefault();
    const buttons = [$("duplicate-review-skip"), $("duplicate-review-download"), $("duplicate-review-stop")].filter(button => !button.disabled);
    if (!buttons.length) { $("duplicate-review-dialog").focus(); return; }
    const index = buttons.indexOf(document.activeElement);
    const next = index === -1 ? (event.shiftKey ? buttons.length - 1 : 0)
      : (index + (event.shiftKey ? -1 : 1) + buttons.length) % buttons.length;
    buttons[next].focus();
  }, true);
  document.addEventListener("focusin", event => {
    if (reviewToken && !$("duplicate-review-dialog").contains(event.target)) $("duplicate-review-dialog").focus();
  });
  document.querySelectorAll("[data-calendar-part]").forEach(input => {
    input.addEventListener("change", () => editedCalendarDate(input));
  });
  Object.keys(calendarEndpoints).forEach(scope => calendarEndpoints[scope].forEach(id => {
    $(id).addEventListener("input", () => {
      if (scope === "search") { dateSearchSeeded = true; dateSearchEdited = true; }
      drawCalendarEndpoint(id, true); renderCalendarRange(scope);
    });
  }));
  $("music-search-form").addEventListener("submit", event => { event.preventDefault(); submitMusicSearch(); });
  $("music-search-more").addEventListener("click", () => { musicSearchLimit += 40; renderMusicSearch(true); });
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
    if (document.hidden) closeSelectMenu(false);
    if (!document.hidden) poll();
  });
  window.goBack = function () {
    if (reviewToken) { stopDuplicateReview(); return true; }
    if (closeSelectMenu(true)) return true;
    if ($("journal-detail-dialog").open) { $("journal-detail-dialog").close(); return true; }
    if ($("confirm-dialog").open) {
      $("confirm-dialog").close();
      return true;
    }
    if (activeTab === "settings" && settingsPage) { showSettingsPage(""); return true; }
    if (activeTab !== "home") { navigate("home"); return true; }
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
  // Keep keyboard focus visible on older WebViews that lack :focus-visible.
  // A tap or pointer activation should not leave a keyboard-style outline.
  document.documentElement.setAttribute("data-input-mode", "pointer");
  function pointerInput() { document.documentElement.setAttribute("data-input-mode", "pointer"); }
  ["pointerdown", "mousedown", "touchstart"].forEach(name => document.addEventListener(name, pointerInput, true));
  document.addEventListener("keydown", event => {
    if (["Tab", "ArrowDown", "ArrowUp", "ArrowLeft", "ArrowRight", "Home", "End", "PageUp", "PageDown", "Enter", " ", "Escape"].indexOf(event.key) !== -1)
      document.documentElement.setAttribute("data-input-mode", "keyboard");
  }, true);
  setupSelectControls();
  receive(state);
  poll();
  setInterval(() => {
    if (!searchTimer) poll();
  }, 2000);
})();
