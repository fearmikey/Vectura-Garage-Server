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
});
