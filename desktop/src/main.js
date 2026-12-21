(() => {
  "use strict";

  const tauri = window.__TAURI__ && window.__TAURI__.core;
  const invoke = tauri ? tauri.invoke : null;

  const els = {
    qrFrame: document.getElementById("qr-frame"),
    qrHost: document.getElementById("qr-host"),
    qrPlaceholder: document.getElementById("qr-placeholder"),
    code: document.getElementById("pair-code"),
    phaseChip: document.getElementById("phase-chip"),
    hint: document.getElementById("pair-hint"),
    bar: document.getElementById("countdown-bar"),
    countdown: document.getElementById("countdown-text"),
    attempts: document.getElementById("attempts-text"),
    statusTitle: document.getElementById("status-title"),
    statusCopy: document.getElementById("status-copy"),
    pulse: document.getElementById("status-pulse"),
    notice: document.getElementById("backend-notice"),
    lanPort: document.getElementById("lan-port"),
    discovery: document.getElementById("discovery-state"),
    nonce: document.getElementById("nonce-text"),
    newCode: document.getElementById("new-code"),
    cancelCode: document.getElementById("cancel-code"),
  };

  const PHASE_TEXT = {
    idle: "Starting",
    waiting: "Waiting",
    authenticated: "Paired",
    expired: "Expired",
    locked: "Locked",
  };

  let view = null;
  let pollTimer = null;

  function showNotice(text) {
    els.notice.textContent = text;
    els.notice.hidden = !text;
  }

  function splitCode(code) {
    if (!code || code.length !== 6) return "••• •••";
    return code.slice(0, 3) + " " + code.slice(3);
  }

  function render(next, includeQr) {
    view = next;
    const phase = next.phase || "idle";
    const waiting = phase === "waiting";
    const active = Boolean(next.active);

    els.phaseChip.textContent = PHASE_TEXT[phase] || phase;
    els.phaseChip.dataset.phase = phase;
    els.code.textContent = active ? splitCode(next.code) : "••• •••";
    els.attempts.textContent =
      typeof next.attemptsRemaining === "number" && active
        ? next.attemptsRemaining + (next.attemptsRemaining === 1 ? " attempt left" : " attempts left")
        : "—";

    if (includeQr && next.qrSvg) {
      // SVG is generated locally by the Rust backend from the pairing payload.
      els.qrHost.innerHTML = next.qrSvg;
      els.qrPlaceholder.hidden = true;
    }

    if (waiting) {
      els.qrFrame.classList.remove("is-dimmed");
      els.qrPlaceholder.hidden = true;
      els.hint.textContent = "Scan the QR with EZcall on Android, or type the code below.";
      els.statusTitle.textContent = "Waiting for Android";
      els.statusCopy.textContent =
        "This code is a one-time credential. Do not share your screen while it is visible.";
      els.pulse.className = "pulse";
      els.newCode.textContent = "New code";
    } else if (phase === "authenticated") {
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;
      els.qrPlaceholder.textContent = "Paired";
      els.hint.textContent = "A phone authenticated this window.";
      els.statusTitle.textContent = "Phone paired";
      els.statusCopy.textContent = "Transport messaging is not wired in this prototype yet.";
      els.pulse.className = "pulse is-done";
      els.newCode.textContent = "Pair another";
    } else if (phase === "expired") {
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;
      els.qrPlaceholder.textContent = "Code expired";
      els.hint.textContent = "This pairing window has expired.";
      els.statusTitle.textContent = "Pairing window expired";
      els.statusCopy.textContent = "Generate a new code to try again.";
      els.pulse.className = "pulse is-warn";
      els.newCode.textContent = "Generate new code";
    } else if (phase === "locked") {
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;
      els.qrPlaceholder.textContent = "Locked";
      els.hint.textContent = "Too many failed attempts. This credential is no longer accepted.";
      els.statusTitle.textContent = "Pairing locked";
      els.statusCopy.textContent = "Generate a new code and check the phone before retrying.";
      els.pulse.className = "pulse is-error";
      els.newCode.textContent = "Generate new code";
    } else {
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;
      els.qrPlaceholder.textContent = "No active code";
      els.hint.textContent = "Create a new one-time pairing code.";
      els.statusTitle.textContent = "Not pairing";
      els.statusCopy.textContent = "Start a pairing window when your phone is ready.";
      els.pulse.className = "pulse is-idle";
    }

    if (next.nonce) {
      els.nonce.textContent = "session " + next.nonce.slice(0, 8) + "…";
    } else {
      els.nonce.textContent = "";
    }
    els.discovery.textContent = waiting ? "Beacon prepared · no broadcast" : "Inactive";
    els.lanPort.textContent = next.lanPort + " · placeholder";
    updateCountdown();
  }

  function updateCountdown() {
    if (!view || !view.active || view.phase !== "waiting" || !view.expiresAtMs) {
      els.bar.style.width = "0%";
      els.bar.classList.remove("is-low");
      if (view && view.phase === "waiting") return;
      els.countdown.textContent =
        view && view.phase === "expired" ? "Expired" : "Waiting for a phone";
      return;
    }
    const remaining = Math.max(0, view.expiresAtMs - Date.now());
    const total = Math.max(1, view.ttlMs || 180000);
    const ratio = Math.min(1, remaining / total);
    els.bar.style.width = (ratio * 100).toFixed(1) + "%";
    els.bar.classList.toggle("is-low", remaining <= 30000);
    const seconds = Math.ceil(remaining / 1000);
    const mm = Math.floor(seconds / 60);
    const ss = String(seconds % 60).padStart(2, "0");
    els.countdown.textContent = remaining > 0 ? "Expires in " + mm + ":" + ss : "Expired";
  }

  async function call(command) {
    if (!invoke) {
      throw new Error("Tauri backend is not available.");
    }
    return invoke(command);
  }

  async function begin() {
    showNotice("");
    try {
      const next = await call("pairing_begin");
      render(next, true);
    } catch (error) {
      showNotice(String(error && error.message ? error.message : error));
    }
  }

  async function cancel() {
    try {
      const next = await call("pairing_cancel");
      els.qrHost.innerHTML = "";
      render(next, false);
      els.newCode.textContent = "New code";
    } catch (error) {
      showNotice(String(error && error.message ? error.message : error));
    }
  }

  async function poll() {
    if (!invoke || !view || !view.active || view.phase !== "waiting") return;
    try {
      const next = await call("pairing_status");
      if (!next.active || next.phase !== "waiting") {
        render(next, false);
        if (next.phase === "expired" || next.phase === "locked") {
          els.qrHost.innerHTML = "";
        }
      } else {
        view = Object.assign({}, view, next);
        render(view, false);
      }
    } catch (error) {
      showNotice(String(error && error.message ? error.message : error));
    }
  }

  els.newCode.addEventListener("click", begin);
  els.cancelCode.addEventListener("click", cancel);

  if (!invoke) {
    showNotice(
      "Desktop backend not connected. Launch this window through Tauri; a plain browser has no pairing backend."
    );
    render({ active: false, phase: "idle" }, false);
    els.newCode.disabled = true;
    els.cancelCode.disabled = true;
    return;
  }

  begin().then(() => {
    pollTimer = window.setInterval(poll, 1000);
    window.setInterval(updateCountdown, 250);
  });
})();
