"use strict";

/*
 * Black Friday / Cyber Monday window for the marketing site.
 *
 * Edit PROMO to move the campaign. docs/ is served as-is by GitHub Pages
 * (no site build), so this client-side check is the gate. The banner and the
 * section ship with the hidden attribute, and mount() removes it only while
 * the block should show. That hides the heading with the rest of the block.
 * index.html repeats PROMO.label, PROMO.id, and the preview query;
 * test/site/promo.test.js fails if those drift.
 *
 * start is inclusive. endExclusive is the first instant the promo is off.
 * Both are wall-clock times in timeZone, so 2026-12-02T00:00:00 means
 * "through 2026-12-01 23:59" America/Los_Angeles.
 *
 * Preview outside the window: ?promo=bf2026
 * Dismissal is stored in localStorage under storageKey. No cookies.
 */

var PROMO_ID = "bf2026";

var PROMO = {
  id: PROMO_ID,
  timeZone: "America/Los_Angeles",
  start: "2026-11-27T00:00:00",
  endExclusive: "2026-12-02T00:00:00",
  label: "November 27 – December 1, 2026",
  previewParam: "promo",
  previewValue: PROMO_ID,
  storageKey: "bauhaus-promo-dismissed-" + PROMO_ID,
};

var LOCAL_TIME = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})$/;

function utcMillis(year, monthIndex, day, hour, minute, second) {
  // Date.UTC maps years 0 through 99 to 1900 through 1999.
  var date = new Date(0);
  date.setUTCFullYear(year, monthIndex, day);
  return date.setUTCHours(hour, minute, second, 0);
}

function zonedTimeToUtc(isoLocal, timeZone) {
  var match = LOCAL_TIME.exec(isoLocal);
  if (!match) {
    throw new Error("Expected YYYY-MM-DDTHH:mm:ss, got " + isoLocal);
  }
  var year = Number(match[1]);
  var month = Number(match[2]);
  var day = Number(match[3]);
  var hour = Number(match[4]);
  var minute = Number(match[5]);
  var second = Number(match[6]);
  var guess = utcMillis(year, month - 1, day, hour, minute, second);
  // Date normalizes out-of-range fields, which would silently move the campaign.
  if (new Date(guess).toISOString() !== isoLocal + ".000Z") {
    throw new RangeError("Invalid local time " + isoLocal);
  }
  // Second pass picks up a DST offset that differs from the UTC guess.
  var utc = guess - zoneOffsetMs(guess, timeZone);
  utc = guess - zoneOffsetMs(utc, timeZone);
  // A wall time skipped by a clock change cannot round-trip.
  if (utc + zoneOffsetMs(utc, timeZone) !== guess) {
    throw new RangeError("Invalid local time " + isoLocal + " in " + timeZone);
  }
  return utc;
}

function zoneOffsetMs(utcMs, timeZone) {
  var fmt = new Intl.DateTimeFormat("en-US", {
    timeZone: timeZone,
    hourCycle: "h23",
    year: "numeric",
    era: "short",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
  var bag = {};
  var parts = fmt.formatToParts(new Date(utcMs));
  var i;
  for (i = 0; i < parts.length; i++) {
    if (parts[i].type !== "literal") bag[parts[i].type] = parts[i].value;
  }
  var hour = Number(bag.hour);
  var year = Number(bag.year);
  // Intl reports ISO year zero as 1 BC.
  if (bag.era === "BC") year = 1 - year;
  var month = Number(bag.month);
  var day = Number(bag.day);
  // Intl h24 represents hour zero as 24 on the same calendar date.
  if (hour === 24) hour = 0;
  var asUtc = utcMillis(year, month - 1, day, hour, Number(bag.minute), Number(bag.second));
  return asUtc - utcMs;
}

function isPreview(search) {
  return new URLSearchParams(search || "").get(PROMO.previewParam) === PROMO.previewValue;
}

function decide(options) {
  var now = options.now instanceof Date ? options.now : new Date(options.now);
  var time = now.getTime();
  if (Number.isNaN(time)) {
    return { preview: false, inWindow: false, showBanner: false, showSection: false };
  }
  var preview = isPreview(options.search);
  var start = zonedTimeToUtc(PROMO.start, PROMO.timeZone);
  var end = zonedTimeToUtc(PROMO.endExclusive, PROMO.timeZone);
  var inWindow = time >= start && time < end;
  var showSection = preview || inWindow;
  // The preview query always shows the banner, including after a dismissal,
  // so ?promo=bf2026 stays a reliable way to review it.
  var showBanner = showSection && (preview || !options.dismissed);
  return { preview: preview, inWindow: inWindow, showBanner: showBanner, showSection: showSection };
}

function storageOf(view) {
  try {
    return view.localStorage;
  } catch (err) {
    return null;
  }
}

function readDismissed(storage) {
  if (!storage) return false;
  try {
    return storage.getItem(PROMO.storageKey) === "1";
  } catch (err) {
    return false;
  }
}

function writeDismissed(storage) {
  if (!storage) return;
  try {
    storage.setItem(PROMO.storageKey, "1");
  } catch (err) {
    // Private mode still dismisses for this view.
  }
}

function applyVisibility(doc, decision) {
  var banner = doc.querySelector(".promo-banner");
  var section = doc.querySelector(".promo-section");
  // The hidden attribute covers the whole element, heading included.
  // Removing it is the only way the block is shown.
  if (section) section.hidden = !decision.showSection;
  if (banner) banner.hidden = !decision.showBanner;
  return banner;
}

function mount(doc, view, now) {
  var dismissedHere = false;
  var timer = null;
  var refresh = function () {
    if (timer !== null) {
      view.clearTimeout(timer);
      timer = null;
    }
    var current = now == null ? new Date() : now;
    var decision = decide({
      now: current,
      search: (view.location && view.location.search) || "",
      dismissed: readDismissed(storageOf(view)),
    });
    // A cached page is the same visit, even if storage was unavailable.
    if (dismissedHere) decision.showBanner = false;
    var banner = applyVisibility(doc, decision);
    if (now == null && typeof view.setTimeout === "function" && typeof view.clearTimeout === "function") {
      var boundary = decision.inWindow ? PROMO.endExclusive : PROMO.start;
      var delay = zonedTimeToUtc(boundary, PROMO.timeZone) - current.getTime();
      // Browsers limit timer delays to a signed 32-bit integer.
      if (delay > 0) timer = view.setTimeout(refresh, Math.min(delay, 2147483647));
    }
    return banner;
  };
  var bind = function () {
    var banner = refresh();
    doc.addEventListener("visibilitychange", function () {
      if (doc.visibilityState === "visible") refresh();
    });
    if (!banner) return;
    var button = banner.querySelector("[data-promo-dismiss]");
    if (!button) return;
    var dismiss = function () {
      dismissedHere = true;
      writeDismissed(storageOf(view));
      banner.hidden = true;
      var brand = doc.querySelector(".brand");
      if (brand && typeof brand.focus === "function") {
        brand.focus({ preventScroll: true });
      }
    };
    button.addEventListener("click", dismiss);
    banner.addEventListener("keydown", function (event) {
      if (event.key !== "Escape") return;
      event.preventDefault();
      dismiss();
    });
  };

  if (doc.readyState === "loading") doc.addEventListener("DOMContentLoaded", bind);
  else bind();
  if (typeof view.addEventListener === "function") {
    view.addEventListener("pageshow", function (event) {
      if (event.persisted) refresh();
    });
  }
}

var api = {
  PROMO: PROMO,
  zonedTimeToUtc: zonedTimeToUtc,
  decide: decide,
  readDismissed: readDismissed,
  writeDismissed: writeDismissed,
  mount: mount,
};

if (typeof module === "object" && module.exports) module.exports = api;

if (typeof document !== "undefined") mount(document, window);
