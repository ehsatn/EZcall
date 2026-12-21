(() => {
  "use strict";

  const tauri = window.__TAURI__ && window.__TAURI__.core;
  const invoke = tauri ? tauri.invoke : null;
  const gateApi = window.EzcallPairingGate;
  const gate = gateApi.createGate();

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

  function showNotice(text) {
    els.notice.textContent = text;
    els.notice.hidden = !text;
  }

  function splitCode(code) {
    if (!code || code.length !== 6) return "—";
    return code.slice(0, 3) + " " + code.slice(3);
  }

  /** Remove any credential material from the DOM. */
  function clearCredentialDom() {
    els.qrHost.replaceChildren();
    els.code.textContent = "";
    els.nonce.textContent = "";
  }

  function render(next, includeQr) {
    view = next;
    const phase = next.phase || "idle";
    const waiting = gateApi.shouldShowCredentials(next);
    const terminal = gateApi.isTerminalPhase(phase) || !waiting;

    els.phaseChip.textContent = PHASE_TEXT[phase] || phase;
    els.phaseChip.dataset.phase = phase;

    if (waiting) {
      els.code.textContent = splitCode(next.code);
      els.attempts.textContent =
        typeof next.attemptsRemaining === "number"
          ? next.attemptsRemaining + (next.attemptsRemaining === 1 ? " attempt left" : " attempts left")
          : "—";
      if (includeQr && next.qrSvg) {
        // SVG is generated locally by the Rust backend from the pairing payload.
        els.qrHost.innerHTML = next.qrSvg;
      }
      els.qrFrame.classList.remove("is-dimmed");
      els.qrPlaceholder.hidden = true;
      els.hint.textContent = "Scan the QR with EZcall on Android, or type the code below.";
      els.statusTitle.textContent = "Waiting for Android";
      els.statusCopy.textContent =
        "This code is a one-time credential. Do not share your screen while it is visible.";
      els.pulse.className = "pulse";
      els.newCode.textContent = "New code";
    } else {
      // Terminal states (or any non-waiting view): never keep QR, code or nonce in the DOM.
      clearCredentialDom();
      els.code.textContent = "—";
      els.attempts.textContent = "—";
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;

      if (phase === "authenticated") {
        els.qrPlaceholder.textContent = "Paired";
        els.hint.textContent = "A phone authenticated this window.";
        els.statusTitle.textContent = "Phone paired";
        els.statusCopy.textContent = "This pairing window is closed. Transport messaging is not wired yet.";
        els.pulse.className = "pulse is-done";
        els.newCode.textContent = "Pair another";
      } else if (phase === "expired") {
        els.qrPlaceholder.textContent = "Code expired";
        els.hint.textContent = "This pairing window has expired.";
        els.statusTitle.textContent = "Pairing window expired";
        els.statusCopy.textContent = "Generate a new code to try again.";
        els.pulse.className = "pulse is-warn";
        els.newCode.textContent = "Generate new code";
      } else if (phase === "locked") {
        els.qrPlaceholder.textContent = "Locked";
        els.hint.textContent = "Too many failed attempts. This credential is no longer accepted.";
        els.statusTitle.textContent = "Pairing locked";
        els.statusCopy.textContent = "Generate a new code and check the phone before retrying.";
        els.pulse.className = "pulse is-error";
        els.newCode.textContent = "Generate new code";
      } else {
        els.qrPlaceholder.textContent = "No active code";
        els.hint.textContent = "Create a new one-time pairing code.";
        els.statusTitle.textContent = "Not pairing";
        els.statusCopy.textContent = "Start a pairing window when your phone is ready.";
        els.pulse.className = "pulse is-idle";
      }
    }

    if (!terminal && next.nonce) {
      els.nonce.textContent = "session " + next.nonce.slice(0, 8) + "…";
    }
    els.discovery.textContent = waiting ? "Beacon prepared · no broadcast" : "Inactive";
    els.lanPort.textContent = (next.lanPort || 0) + " · placeholder";
    updateCountdown();
  }

  function updateCountdown() {
    if (!view || !gateApi.shouldShowCredentials(view) || typeof view.expiresAtMs !== "number") {
      els.bar.style.width = "0%";
      els.bar.classList.remove("is-low");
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
    const token = gate.startOperation();
    view = null; // stop polling while the new window is being created
    clearCredentialDom();
    try {
      const next = await call("pairing_begin");
      if (!gate.accept(token)) return; // superseded by a newer action
      render(next, true);
    } catch (error) {
      if (!gate.isCurrent(token)) return;
      render({ active: false, phase: "idle" }, false);
      showNotice(String(error && error.message ? error.message : error));
    }
  }

  async function cancel() {
    const token = gate.startOperation();
    view = null; // stop polling while cancellation is in flight
    clearCredentialDom();
    try {
      const next = await call("pairing_cancel");
      if (!gate.isCurrent(token)) return; // superseded by a newer begin/cancel
      render(next, false);
      gate.invalidate(); // discard any in-flight poll from before cancel
    } catch (error) {
      if (gate.isCurrent(token)) {
        render({ active: false, phase: "idle" }, false);
        showNotice(String(error && error.message ? error.message : error));
      }
    }
  }

  async function poll() {
    if (!invoke || !gateApi.shouldShowCredentials(view)) return;
    const token = gate.startPoll();
    try {
      const next = await call("pairing_status");
      if (!gate.accept(token)) return; // stale or out-of-order response
      if (gateApi.shouldShowCredentials(next)) {
        view = Object.assign({}, view, next);
        render(view, false);
      } else {
        // Terminal state: clear credentials, render terminal view, stop accepting
        // any other in-flight responses for this pairing window.
        clearCredentialDom();
        render(next, false);
        gate.invalidate();
      }
    } catch (error) {
      if (gate.accept(token)) {
        showNotice(String(error && error.message ? error.message : error));
      }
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
    window.setInterval(poll, 1000);
    window.setInterval(updateCountdown, 250);
  });
})();
