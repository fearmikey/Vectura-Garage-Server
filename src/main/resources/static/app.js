// Vectura Garage Server: the only script. Show/hide toggles for password fields, upload progress and
// the trend chart tooltip.
// Loaded from /static (Content-Security-Policy allows scripts from this server only).

// Settings used to be one long page. Old links like /settings#reminders carry the card in the
// fragment, which the server never sees: send them to the card's new page. Mirrors
// SettingsMenu.LEGACY (SettingsMenu.kt); SettingsMenuTest keeps the two in sync.
const SETTINGS_MOVED = {
  "units": "/settings/general#units",
  "appearance": "/settings/general#appearance",
  "dashboard": "/settings/general#dashboard",
  "garage-settings": "/settings/vehicles#garage-settings",
  "vehicles": "/settings/vehicles#garage-settings",
  "reminders": "/settings/vehicles#reminders",
  "custom-tasks": "/settings/vehicles#garage-settings",
  "costs": "/settings/vehicles#costs",
  "notifications": "/settings/notifications",
  "password": "/settings/security#password",
  "two-step": "/settings/security#two-step",
  "recovery-codes": "/settings/security#recovery-codes",
  "sso": "/settings/security#sso",
  "people": "/settings/people",
  "connect": "/settings/connect",
  "server": "/settings/server#server",
  "online-lookups": "/settings/server#online-lookups",
  "sso-providers": "/settings/server#sso-providers",
};
(() => {
  if (!/^\/settings\/?$/.test(location.pathname) || !location.hash) return;
  const to = SETTINGS_MOVED[decodeURIComponent(location.hash.slice(1))];
  if (!to) return;
  const [path, card] = to.split("#");
  location.replace(path + location.search + (card ? "#" + card : ""));
})();

document.addEventListener("DOMContentLoaded", () => {
  for (const btn of document.querySelectorAll("button.eye")) {
    const input = document.getElementById(btn.dataset.target);
    if (!input) continue;
    btn.hidden = false; // without JavaScript the button stays hidden
    btn.addEventListener("click", () => {
      const show = input.type === "password";
      input.type = show ? "text" : "password";
      btn.setAttribute("aria-pressed", String(show));
      btn.setAttribute("aria-label", show ? "Hide password" : "Show password");
      btn.title = show ? "Hide password" : "Show password";
      input.focus({ preventScroll: true });
      const end = input.value.length;
      try { input.setSelectionRange(end, end); } catch (e) { /* some types don't support it */ }
    });
  }
  // Hide passwords again before the form is sent or the page is left.
  for (const form of document.querySelectorAll("form")) {
    form.addEventListener("submit", () => {
      for (const input of form.querySelectorAll("input[data-password]")) input.type = "password";
    });
  }

  setupUploadProgress();
  setupPush();
  for (const box of document.querySelectorAll(".chart-box")) setupTrendChart(box);
  moveFlashToTarget();
  setupTimeZoneSuggestion();
  setupInspectionDone();
  setupTirePressureFields();
});

/**
 * Service form: the measured tire pressures show while the task is the tire pressure check, or when
 * they hold a reading. Hidden fields are still sent. Without JavaScript they are always shown.
 */
function setupTirePressureFields() {
  const front = document.querySelector("input[name=tirePressureFront]");
  const rear = document.querySelector("input[name=tirePressureRear]");
  const task = document.querySelector("input[name=taskName]");
  if (!front || !rear || !task) return;
  const group = front.closest("fieldset");
  const update = () => {
    const isCheck = task.value.trim().replace(/\s+/g, " ").toLowerCase() === "tire pressure check";
    group.hidden = !isCheck && !front.value.trim() && !rear.value.trim();
  };
  task.addEventListener("input", update);
  task.addEventListener("change", update);
  update();
}

/**
 * "Inspection done" page: keep the shown next due date in step with the inspection date and the
 * interval (InspectionInterval.next on the server), and a Failed outcome keeps the current due date.
 * Without JavaScript the server shows the new due date for a check before saving.
 */
function setupInspectionDone() {
  const group = document.querySelector("[data-insp-due-group]");
  const date = document.querySelector("[data-insp-date]");
  const result = document.querySelector("[data-insp-result]");
  const outcomes = document.querySelectorAll("[data-insp-outcome]");
  for (const radio of outcomes) radio.addEventListener("change", () => {
    if (!radio.checked) return;
    const failed = radio.value === "failed";
    if (result) {
      const t = result.value.trim().toLowerCase();
      if (failed && t === "passed") result.value = "Failed";
      if (!failed && t === "failed") result.value = "Passed";
    }
    if (group) group.hidden = failed;
  });
  if (!group || !date) return;
  const years = group.querySelector("[data-insp-years]");
  const due = group.querySelector("[data-insp-due]");
  const shown = group.querySelector("[data-insp-shown]");
  const summary = group.querySelector("[data-insp-summary]");
  const monthEnd = group.hasAttribute("data-insp-month-end");
  for (const radio of outcomes) if (radio.checked && radio.value === "failed") group.hidden = true;
  const pad = (n) => String(n).padStart(2, "0");
  function show(text, n) {
    if (!summary) return;
    const strong = summary.querySelector("strong");
    if (strong) strong.textContent = text;
    const tail = summary.lastChild;
    if (n && tail && tail.nodeType === Node.TEXT_NODE) tail.textContent = " (every " + n + " year" + (n === 1 ? "" : "s") + ")";
  }
  function recompute() {
    const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date.value);
    const n = parseInt(years.value, 10);
    if (!m || !n) return;
    const y = parseInt(m[1], 10) + n;
    const mo = parseInt(m[2], 10);
    const last = new Date(y, mo, 0).getDate(); // days in that month (Feb 29 becomes Feb 28)
    const d = monthEnd ? last : Math.min(parseInt(m[3], 10), last);
    const iso = y + "-" + pad(mo) + "-" + pad(d);
    due.value = iso;
    shown.value = iso; // the date on screen is the one Save confirms
    show(new Date(y, mo - 1, d).toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" }), n);
  }
  date.addEventListener("change", recompute);
  years.addEventListener("change", recompute);
  due.addEventListener("change", () => { if (due.value) show(due.value, 0); });
}

/**
 * A form that saves one card redirects to "page?msg=...#card". The message is printed at the top
 * of the page, while the browser scrolls down to the card, so it was never seen: move it into the
 * card (under its heading). Without JavaScript it stays at the top.
 */
function moveFlashToTarget() {
  if (!location.hash || !new URLSearchParams(location.search).has("msg")) return;
  let target = null;
  try { target = document.getElementById(decodeURIComponent(location.hash.slice(1))); } catch (e) { return; }
  const flash = document.querySelector("[data-flash]");
  if (!target || !flash || target.contains(flash)) return;
  const head = Array.from(target.children).find((c) => c.classList.contains("card-head"));
  if (head) head.after(flash); else target.prepend(flash);
  flash.classList.add("in-card");
  target.scrollIntoView({ block: "start" });
}

/**
 * Settings › Server with no time zone chosen yet: preselect the browser's time zone when the server
 * runs in another one (Docker images usually run in UTC) and offer to save it with one click.
 */
function setupTimeZoneSuggestion() {
  const box = document.getElementById("tz-suggest");
  const select = document.getElementById("time_zone");
  if (!box || !select || !window.Intl) return;
  let zone = "";
  try { zone = Intl.DateTimeFormat().resolvedOptions().timeZone || ""; } catch (e) { return; }
  if (!zone || zone === box.dataset.serverZone) return;
  const option = Array.from(select.options).find((o) => o.value === zone);
  if (!option) return;
  select.value = zone;
  box.querySelector(".tz-suggest-text").textContent =
    "Your browser is in " + option.textContent + ", so it's selected above. The server runs in " + box.dataset.serverZone + ".";
  const use = document.getElementById("tz-suggest-use");
  use.textContent = "Save " + zone.replace(/_/g, " ");
  use.addEventListener("click", () => { select.value = zone; });
  box.hidden = false;
}

/**
 * Upload with a progress bar: sends the backup with XMLHttpRequest so the bytes sent can be
 * shown, then shows "Checking and importing" while the server validates and unpacks it.
 * The server answers with a redirect to /status?msg=..., which the browser then opens.
 * Without JavaScript the form posts normally.
 */
function setupUploadProgress() {
  const form = document.getElementById("upload-form");
  const box = document.getElementById("upload-progress");
  if (!form || !box || !window.XMLHttpRequest || !window.FormData) return;
  const fill = document.getElementById("upload-progress-fill");
  const label = document.getElementById("upload-progress-label");
  const pct = document.getElementById("upload-progress-pct");
  const detail = document.getElementById("upload-progress-detail");
  const button = document.getElementById("upload-button");
  const fileInput = document.getElementById("upload-file");

  const mb = (n) => (n / 1048576).toFixed(n < 10485760 ? 1 : 0) + " MB";
  const set = (fraction, text, extra) => {
    if (fraction === null) {
      box.classList.add("busy");
      pct.textContent = "";
    } else {
      box.classList.remove("busy");
      const p = Math.max(0, Math.min(100, Math.round(fraction * 100)));
      fill.style.width = p + "%";
      pct.textContent = p + "%";
    }
    label.textContent = text;
    detail.textContent = extra || "";
  };

  // Show the chosen file in the drop zone so it's clear what will be uploaded.
  const zoneTitle = form.querySelector(".dropzone strong");
  const zoneDefault = zoneTitle ? zoneTitle.textContent : "";
  fileInput.addEventListener("change", () => {
    const f = fileInput.files && fileInput.files[0];
    if (zoneTitle) zoneTitle.textContent = f ? f.name + " (" + mb(f.size) + ")" : zoneDefault;
    form.classList.toggle("has-file", !!f);
  });

  form.addEventListener("submit", (ev) => {
    const file = fileInput.files && fileInput.files[0];
    if (!file) return; // let the browser show "required"
    ev.preventDefault();
    box.hidden = false;
    box.classList.remove("failed", "done");
    button.disabled = true;
    fileInput.disabled = true;
    set(0, "Uploading…", file.name + " · " + mb(file.size));

    const xhr = new XMLHttpRequest();
    xhr.open("POST", form.action);
    xhr.upload.addEventListener("progress", (e) => {
      if (e.lengthComputable) set(e.loaded / e.total, "Uploading…", mb(e.loaded) + " of " + mb(e.total));
    });
    xhr.upload.addEventListener("load", () => {
      set(null, "Checking and importing…", "Validating the backup and unpacking photos. Your current data stays visible until this finishes.");
    });
    xhr.addEventListener("load", () => {
      if (xhr.status >= 200 && xhr.status < 400 && xhr.responseURL) {
        box.classList.add("done");
        set(1, "Done", "Opening the result…");
        window.location.assign(xhr.responseURL);
      } else {
        fail("The server answered " + xhr.status + ". Try again, or check the server log.");
      }
    });
    xhr.addEventListener("error", () => fail("The upload was interrupted. Check your connection and try again."));
    xhr.addEventListener("abort", () => fail("The upload was canceled."));
    const data = new FormData();
    data.append("backup", file);
    xhr.send(data);
  });

  function fail(message) {
    box.classList.remove("busy");
    box.classList.add("failed");
    label.textContent = "Upload failed";
    pct.textContent = "";
    detail.textContent = message;
    button.disabled = false;
    fileInput.disabled = false;
  }
}


/**
 * Trend chart tooltip, like the Vectura Garage app's: hover, tap or drag over the chart to select the
 * nearest fill-up (points are spaced evenly by index, so "nearest" is a division), shows a
 * crosshair and a tooltip card; Left/Right/Home/End move it from the keyboard and Escape hides it.
 * Point data comes from data-* attributes on each <circle>; positions are set through CSSOM
 * (el.style), which the Content-Security-Policy allows. Without JavaScript each point keeps its
 * SVG <title>.
 */
function setupTrendChart(box) {
  const tip = box.querySelector(".chart-tip");
  const live = box.querySelector(".chart-live");
  const svgs = box.querySelectorAll("svg.chart.trend");
  if (!tip || !svgs.length) return;
  const hint = box.parentElement && box.parentElement.querySelector(".chart-hint");
  if (hint) hint.hidden = false;

  for (const svg of svgs) {
    const pts = Array.from(svg.querySelectorAll("circle.pt"));
    if (pts.length < 2) continue;
    // Our card replaces the native tooltip; two at once would overlap.
    for (const t of svg.querySelectorAll("circle.pt > title")) t.remove();
    const cross = svg.querySelector(".cross");
    const sel = svg.querySelector(".sel");
    const W = parseFloat(svg.dataset.w);
    const left = parseFloat(svg.dataset.left);
    const right = parseFloat(svg.dataset.right);
    const plotTop = parseFloat(svg.dataset.pt);
    const plotBottom = parseFloat(svg.dataset.pb);
    let current = -1;
    let pinned = false; // touch selections stay until the next tap outside

    svg.setAttribute("tabindex", "0");
    svg.setAttribute("aria-label", svg.getAttribute("aria-label") + ". Use the arrow keys to read each fill-up.");

    const nearest = (clientX) => {
      const r = svg.getBoundingClientRect();
      const x = (clientX - r.left) * W / r.width;
      const step = (right - left) / (pts.length - 1);
      return Math.max(0, Math.min(pts.length - 1, Math.round((x - left) / step)));
    };

    const show = (i) => {
      if (i === current) return;
      current = i;
      const p = pts[i];
      const cx = parseFloat(p.getAttribute("cx"));
      const cy = parseFloat(p.getAttribute("cy"));
      const out = p.dataset.out === "1";
      cross.setAttribute("x1", cx);
      cross.setAttribute("x2", cx);
      cross.setAttribute("visibility", "visible");
      sel.setAttribute("cx", cx);
      sel.setAttribute("cy", cy);
      sel.setAttribute("r", out ? "6" : "5.5");
      sel.classList.toggle("out", out);
      sel.setAttribute("visibility", "visible");

      tip.replaceChildren();
      const line = (cls, text) => {
        const s = document.createElement("span");
        s.className = cls;
        s.textContent = text;
        tip.appendChild(s);
      };
      line("tip-date", p.dataset.date);
      line("tip-value", p.dataset.value);
      if (p.dataset.detail) line("tip-detail", p.dataset.detail);
      if (out) line("tip-out", "Unusual reading, left out of averages");
      tip.hidden = false;

      // Put the card beside the crosshair (on the side with more room) and in the half away from
      // the point, so it never covers the selected point; keep it inside the chart.
      const br = box.getBoundingClientRect();
      const sr = svg.getBoundingClientRect();
      const scale = sr.width / W;
      const px = sr.left - br.left + cx * scale;
      const tw = tip.offsetWidth;
      const th = tip.offsetHeight;
      const x = Math.max(0, Math.min(br.width - tw, px < br.width / 2 ? px + 12 : px - tw - 12));
      const top = sr.top - br.top;
      const y = (cy > (plotTop + plotBottom) / 2) ? top + 4 : Math.max(top, top + plotBottom * scale - th - 4);
      tip.style.left = Math.round(x) + "px";
      tip.style.top = Math.round(y) + "px";

      if (live) {
        live.textContent = p.dataset.date + ": " + p.dataset.value +
          (p.dataset.detail ? ", " + p.dataset.detail : "") + (out ? ". Unusual reading, left out of averages." : "") +
          " (" + (i + 1) + " of " + pts.length + ")";
      }
    };

    const hide = () => {
      current = -1;
      pinned = false;
      tip.hidden = true;
      cross.setAttribute("visibility", "hidden");
      sel.setAttribute("visibility", "hidden");
    };

    svg.addEventListener("pointermove", (e) => {
      if (e.pointerType === "touch" && !pinned) return;
      show(nearest(e.clientX));
    });
    svg.addEventListener("pointerdown", (e) => {
      if (e.pointerType !== "mouse") pinned = true;
      show(nearest(e.clientX));
    });
    svg.addEventListener("pointerleave", (e) => { if (e.pointerType === "mouse") hide(); });
    document.addEventListener("pointerdown", (e) => { if (pinned && !svg.contains(e.target)) hide(); });
    svg.addEventListener("blur", hide);
    svg.addEventListener("keydown", (e) => {
      let i = current;
      if (e.key === "ArrowRight" || e.key === "ArrowUp") i = current < 0 ? pts.length - 1 : Math.min(pts.length - 1, current + 1);
      else if (e.key === "ArrowLeft" || e.key === "ArrowDown") i = current < 0 ? pts.length - 1 : Math.max(0, current - 1);
      else if (e.key === "Home") i = 0;
      else if (e.key === "End") i = pts.length - 1;
      else if (e.key === "Escape") { hide(); return; }
      else return;
      e.preventDefault();
      show(i);
    });
    window.addEventListener("resize", () => { if (current >= 0) { const i = current; current = -1; show(i); } });
  }
}

/**
 * Settings › Notifications: subscribe this browser to Web Push. Registers /sw.js, asks for
 * permission, subscribes with the server's VAPID key and posts the subscription (with the CSRF
 * token). Shown only where the Push API exists; explains why when the page isn't a secure context.
 */
function setupPush() {
  const box = document.getElementById("push-controls");
  if (!box) return;
  const status = document.getElementById("push-status");
  const button = document.getElementById("push-subscribe");
  const labelInput = document.getElementById("push-label");
  for (const n of document.querySelectorAll(".push-nojs")) n.hidden = true;
  box.hidden = false;
  const say = (text) => { status.textContent = text; };
  const standalone = window.matchMedia && window.matchMedia("(display-mode: standalone)").matches;
  const ios = /iPad|iPhone|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
  if (!window.isSecureContext) {
    button.disabled = true;
    say("This page isn't loaded over HTTPS, so the browser won't allow push. Open Vectura Garage Server through https:// (or http://localhost).");
    return;
  }
  if (!("serviceWorker" in navigator) || !("PushManager" in window) || !("Notification" in window)) {
    button.disabled = true;
    say(ios && !standalone
      ? "On iPhone and iPad, add this site to the Home Screen (Share › Add to Home Screen), open it from there, and subscribe again."
      : "This browser doesn't support Web Push.");
    return;
  }
  if (labelInput && !labelInput.value) {
    const ua = navigator.userAgent;
    const os = /Android/.test(ua) ? "Android" : ios ? "iPhone/iPad" : /Mac/.test(ua) ? "Mac" : /Windows/.test(ua) ? "Windows" : /Linux/.test(ua) ? "Linux" : "";
    const br = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
    labelInput.value = (br + (os ? " on " + os : "")).slice(0, 60);
  }
  const keyBytes = (b64) => {
    const pad = "=".repeat((4 - (b64.length % 4)) % 4);
    const raw = atob((b64 + pad).replace(/-/g, "+").replace(/_/g, "/"));
    return Uint8Array.from(raw, (c) => c.charCodeAt(0));
  };
  const b64url = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  button.addEventListener("click", async () => {
    button.disabled = true;
    try {
      say("Asking for permission…");
      const permission = await Notification.requestPermission();
      if (permission !== "granted") {
        say("Notifications are blocked for this site. Allow them in the browser's site settings, then try again.");
        return;
      }
      const reg = await navigator.serviceWorker.register("/sw.js", { scope: "/" });
      await navigator.serviceWorker.ready;
      const key = keyBytes(box.dataset.key);
      let sub = await reg.pushManager.getSubscription();
      if (sub) {
        // A subscription made with an older server key can't be used: replace it.
        const old = sub.options && sub.options.applicationServerKey;
        if (old && b64url(old) !== box.dataset.key) { await sub.unsubscribe(); sub = null; }
      }
      if (!sub) sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key });
      const j = sub.toJSON();
      say("Saving…");
      const res = await fetch("/settings/notifications/webpush/subscribe", {
        method: "POST",
        credentials: "same-origin",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({ csrf: box.dataset.csrf, endpoint: j.endpoint, p256dh: j.keys.p256dh, auth: j.keys.auth, label: labelInput ? labelInput.value : "" }),
      });
      if (!res.ok) { say(await res.text()); return; }
      location.href = "/settings/notifications?msg=" + encodeURIComponent("This browser is subscribed. Use Save & send test to try it.") + "#browsers";
    } catch (e) {
      say("Could not subscribe: " + (e && e.message ? e.message : e));
    } finally {
      button.disabled = false;
    }
  });
}

// Settings › People: a Copy button next to a link shown once (the link stays selectable text without it).
document.addEventListener("DOMContentLoaded", () => {
  for (const btn of document.querySelectorAll("button[data-copy]")) {
    const source = document.getElementById(btn.dataset.copy);
    if (!source) continue;
    btn.hidden = false;
    btn.addEventListener("click", async () => {
      const text = source.textContent.trim();
      let ok = false;
      try {
        if (navigator.clipboard && window.isSecureContext) { await navigator.clipboard.writeText(text); ok = true; }
      } catch (e) { ok = false; }
      if (!ok) {
        // Plain http (no Clipboard API): select the text and use the older copy command.
        const range = document.createRange();
        range.selectNodeContents(source);
        const sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(range);
        try { ok = document.execCommand("copy"); } catch (e) { ok = false; }
      }
      const label = btn.lastChild;
      if (label && label.nodeType === Node.TEXT_NODE) {
        label.textContent = ok ? "Copied" : "Select and copy";
        setTimeout(() => { label.textContent = "Copy"; }, 2500);
      }
    });
  }
});
