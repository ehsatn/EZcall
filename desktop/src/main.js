(() => {
  "use strict";

  const tauri = window.__TAURI__ && window.__TAURI__.core;
  const invoke = tauri ? tauri.invoke : null;
  const eventApi = window.__TAURI__ && window.__TAURI__.event;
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
    transport: document.getElementById("transport-state"),
    endpointList: document.getElementById("endpoint-list"),
    nonce: document.getElementById("nonce-text"),
    pairedList: document.getElementById("paired-list"),
    pairedEmpty: document.getElementById("paired-empty"),
    newCode: document.getElementById("new-code"),
    cancelCode: document.getElementById("cancel-code"),
  };

  let view = null;

  function errorMessage(error) {
    return String(error && error.message ? error.message : error);
  }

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

  function renderEndpoints(next) {
    els.endpointList.replaceChildren();
    const endpoints = Array.isArray(next.endpoints) ? next.endpoints : [];
    if (!endpoints.length) {
      els.endpointList.textContent = next.listening ? "No private LAN IPv4 interface" : "—";
      return;
    }
    for (const endpoint of endpoints) {
      const item = document.createElement("span");
      item.className = "endpoint-item";
      item.textContent = String(endpoint);
      els.endpointList.append(item);
    }
  }

  function renderNetwork(next, waiting) {
    const listening = Boolean(next.listening);
    els.lanPort.textContent = next.lanPort ? String(next.lanPort) : "—";
    els.transport.textContent = listening ? "LAN TCP listener active" : "Inactive";
    if (waiting) {
      els.discovery.textContent = next.discoveryPort
        ? "UDP beacon on port " + next.discoveryPort
        : "Beacon disabled";
    } else {
      els.discovery.textContent = "Inactive";
    }
    renderEndpoints(next);
  }

  function render(next, includeQr) {
    view = next;
    const phase = next.phase || "idle";
    const waiting = gateApi.shouldShowCredentials(next);
    const paired = gateApi.isPairedView(next);
    const confirming = gateApi.isConfirmingPhase(phase) || (phase === "authenticated" && !paired);
    const terminal = gateApi.isTerminalPhase(phase) || !waiting;

    els.phaseChip.textContent = gateApi.phaseLabel(next);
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
        els.qrPlaceholder.hidden = true;
      } else if (els.qrHost.childElementCount > 0) {
        els.qrPlaceholder.hidden = true;
      } else {
        // Returning from a failed confirmation hides the old QR; keep the
        // placeholder visible until a new code is generated.
        els.qrPlaceholder.hidden = false;
        els.qrPlaceholder.textContent = "QR hidden — use the 6-digit code or New code";
      }
      els.qrFrame.classList.remove("is-dimmed");
      els.hint.textContent = "Scan the QR with EZcall on Android, or type the code below.";
      els.statusTitle.textContent = "Waiting for Android";
      els.statusCopy.textContent =
        "This code is a one-time credential. Do not share your screen while it is visible.";
      els.pulse.className = "pulse";
      els.newCode.textContent = "New code";
      els.cancelCode.disabled = false;
    } else {
      // Terminal/confirming states: never keep QR, code or nonce in the DOM.
      clearCredentialDom();
      els.code.textContent = "—";
      els.attempts.textContent = "—";
      els.qrFrame.classList.add("is-dimmed");
      els.qrPlaceholder.hidden = false;

      if (paired) {
        els.qrPlaceholder.textContent = "Paired";
        els.hint.textContent = "A phone authenticated this window.";
        els.statusTitle.textContent = "Phone paired";
        els.statusCopy.textContent =
          next.note || "This pairing window is closed. Start a new code to pair another phone.";
        els.pulse.className = "pulse is-done";
        els.newCode.textContent = "Pair another";
        els.cancelCode.disabled = false;
      } else if (confirming) {
        els.qrPlaceholder.textContent = "Confirming";
        els.hint.textContent = "Waiting for the phone to finish the secure link handshake.";
        els.statusTitle.textContent = "Confirming secure link";
        els.statusCopy.textContent =
          next.note || "Keep both devices on the same network while pairing completes.";
        els.pulse.className = "pulse";
        els.newCode.textContent = "New code";
        els.cancelCode.disabled = false;
      } else if (phase === "expired") {
        els.qrPlaceholder.textContent = "Code expired";
        els.hint.textContent = "This pairing window has expired.";
        els.statusTitle.textContent = "Pairing window expired";
        els.statusCopy.textContent = next.note || "Generate a new code to try again.";
        els.pulse.className = "pulse is-warn";
        els.newCode.textContent = "Generate new code";
        els.cancelCode.disabled = true;
      } else if (phase === "locked") {
        els.qrPlaceholder.textContent = "Locked";
        els.hint.textContent = "Too many failed attempts. This credential is no longer accepted.";
        els.statusTitle.textContent = "Pairing locked";
        els.statusCopy.textContent = next.note || "Generate a new code and check the phone before retrying.";
        els.pulse.className = "pulse is-error";
        els.newCode.textContent = "Generate new code";
        els.cancelCode.disabled = true;
      } else {
        els.qrPlaceholder.textContent = "No active code";
        els.hint.textContent = "Create a new one-time pairing code.";
        els.statusTitle.textContent = "Not pairing";
        els.statusCopy.textContent = next.note || "Start a pairing window when your phone is ready.";
        els.pulse.className = "pulse is-idle";
        els.cancelCode.disabled = true;
      }
    }

    if (!terminal && next.nonce) {
      els.nonce.textContent = "session " + next.nonce.slice(0, 8) + "…";
    }
    renderNetwork(next, waiting);
    updateCountdown();
  }

  function updateCountdown() {
    if (!view || !gateApi.shouldShowCredentials(view) || typeof view.expiresAtMs !== "number") {
      els.bar.style.width = "0%";
      els.bar.classList.remove("is-low");
      els.countdown.textContent = gateApi.countdownText(view);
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

  async function call(command, args) {
    if (!invoke) {
      throw new Error("Tauri backend is not available.");
    }
    return args === undefined ? invoke(command) : invoke(command, args);
  }

  function renderPaired(devices) {
    els.pairedList.replaceChildren();
    const list = Array.isArray(devices) ? devices : [];
    els.pairedEmpty.hidden = list.length > 0;
    for (const device of list) {
      const row = document.createElement("li");
      row.className = "paired-row";
      const info = document.createElement("div");
      info.className = "paired-info";
      const name = document.createElement("strong");
      name.textContent = String(device.peer || "Android device");
      const meta = document.createElement("span");
      meta.className = "paired-meta";
      meta.textContent =
        typeof device.createdAtMs === "number"
          ? "Paired " + new Date(device.createdAtMs).toLocaleString()
          : "Paired";
      info.append(name, meta);
      const button = document.createElement("button");
      button.type = "button";
      button.className = "btn btn-tonal btn-small";
      button.textContent = "Unpair";
      button.addEventListener("click", async () => {
        button.disabled = true;
        try {
          const updated = await call("pairing_unpair", { peer: device.peer });
          renderPaired(updated);
          showNotice("Unpaired " + String(device.peer) + ".");
        } catch (error) {
          button.disabled = false;
          showNotice(errorMessage(error));
        }
      });
      row.append(info, button);
      els.pairedList.append(row);
    }
  }

  async function refreshPaired() {
    if (!invoke) return;
    try {
      const devices = await call("paired_devices");
      renderPaired(devices);
    } catch (error) {
      showNotice("Could not load paired devices: " + errorMessage(error));
    }
  }

  function bindPairingEvents() {
    if (!eventApi || typeof eventApi.listen !== "function") return;
    eventApi
      .listen("pairing-event", (event) => {
        const payload = event && event.payload ? event.payload : {};
        if (payload.kind === "paired") {
          if (payload.saved === false) {
            showNotice(payload.message || "Paired, but saving the pairing failed.");
          } else {
            showNotice(payload.message || "Paired with " + (payload.peer || "Android device") + ".");
          }
          if (view && view.phase === "authenticated" && payload.message) {
            els.statusCopy.textContent = payload.message;
          }
          refreshPaired();
        } else if (payload.kind === "pairing_failed") {
          showNotice(payload.message || "Pairing failed.");
        }
      })
      .catch(() => {});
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
      showNotice(errorMessage(error));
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
        showNotice(errorMessage(error));
      }
    }
  }

  async function poll() {
    if (!invoke || !gateApi.shouldKeepPolling(view)) return;
    const token = gate.startPoll();
    try {
      const next = await call("pairing_status");
      if (!gate.accept(token)) return; // stale or out-of-order response
      if (gateApi.shouldKeepPolling(next)) {
        view = Object.assign({}, view, next);
        render(view, false);
      } else {
        // Terminal state: clear credentials, render terminal view, stop accepting
        // any other in-flight responses for this pairing window.
        clearCredentialDom();
        render(next, false);
        gate.invalidate();
        refreshPaired();
      }
    } catch (error) {
      if (gate.accept(token)) {
        showNotice(errorMessage(error));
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

  bindPairingEvents();
  refreshPaired();
  begin().then(() => {
    window.setInterval(poll, 1000);
    window.setInterval(updateCountdown, 250);
  });
})();
