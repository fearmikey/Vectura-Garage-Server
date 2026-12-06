// Garage Server: the only script. Show/hide toggles for password fields.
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

