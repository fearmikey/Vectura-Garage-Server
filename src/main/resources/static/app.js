// Garage Server: the only script. Show/hide toggles for password fields, upload progress and
// the trend chart tooltip.
// Loaded from /static (Content-Security-Policy allows scripts from this server only).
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
  for (const box of document.querySelectorAll(".chart-box")) setupTrendChart(box);
});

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
 * Trend chart tooltip, like the Garage app's: hover, tap or drag over the chart to select the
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
