(function (root, factory) {
  "use strict";
  var api = factory();
  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  } else {
    root.EzcallReceiverModel = api;
  }
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  var QR_PREFIX = "xcall:v1:";
  var MAX_SMS_BODY_BYTES = 1024;

  function utf8ByteLength(value) {
    var text = String(value == null ? "" : value);
    var bytes = 0;
    for (var i = 0; i < text.length; i += 1) {
      var code = text.charCodeAt(i);
      if (code <= 0x7f) bytes += 1;
      else if (code <= 0x7ff) bytes += 2;
      else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
        var next = text.charCodeAt(i + 1);
        if (next >= 0xdc00 && next <= 0xdfff) {
          bytes += 4;
          i += 1;
        } else {
          bytes += 3;
        }
      } else bytes += 3;
    }
    return bytes;
  }

  function parsePairingPayload(input) {
    var trimmed = String(input == null ? "" : input).trim();
    if (!trimmed || trimmed.length > 256) {
      return { ok: false, payload: null, error: "Paste the pairing QR payload shown by the Android Sender." };
    }
    var tail;
    if (trimmed.indexOf(QR_PREFIX) === 0) {
      tail = trimmed.slice(QR_PREFIX.length);
    } else if (trimmed.length === 43 && /^[A-Za-z0-9_-]{43}$/.test(trimmed)) {
      tail = trimmed;
    } else {
      return {
        ok: false,
        payload: null,
        error: "Paste the xcall:v1 QR payload or its 43-character pairing secret.",
      };
    }
    if (!/^[A-Za-z0-9_-]{43}$/.test(tail)) {
      return { ok: false, payload: null, error: "That is not a valid EZcall v1 pairing QR payload." };
    }
    return { ok: true, payload: QR_PREFIX + tail, error: null };
  }

  function validateSmsBody(body) {
    var text = String(body == null ? "" : body);
    if (!text.trim()) return { ok: false, error: "Write a message first." };
    if (utf8ByteLength(text) > MAX_SMS_BODY_BYTES) {
      return { ok: false, error: "Messages can be at most 1,024 UTF-8 bytes." };
    }
    return { ok: true, error: null };
  }

  function validateSmsAddress(address) {
    var trimmed = String(address == null ? "" : address).trim();
    if (!trimmed || trimmed.length > 128) {
      return { ok: false, error: "Enter a valid phone number." };
    }
    var compact = trimmed.replace(/[\s\-().]/g, "");
    var body = compact.charAt(0) === "+" ? compact.slice(1) : compact;
    if (body.length < 7 || body.length > 15 || !/^\d+$/.test(body)) {
      return { ok: false, error: "Enter a valid phone number." };
    }
    return { ok: true, error: null };
  }

  function validateDialAddress(address) {
    var trimmed = String(address == null ? "" : address).trim();
    if (!trimmed || trimmed.length > 128 || !/[0-9]/.test(trimmed)) {
      return { ok: false, error: "Enter a phone number to dial." };
    }
    return { ok: true, error: null };
  }

  function validateDtmf(digit) {
    var value = String(digit == null ? "" : digit);
    if (!/^[0-9*#]$/.test(value)) {
      return { ok: false, error: "DTMF digit must be 0-9, * or #." };
    }
    return { ok: true, error: null };
  }

  function pad2(value) {
    return String(value).padStart(2, "0");
  }

  function formatClock(ms) {
    var value = Number(ms);
    if (!Number.isFinite(value)) return "—";
    var date = new Date(value);
    if (Number.isNaN(date.getTime())) return "—";
    return pad2(date.getHours()) + ":" + pad2(date.getMinutes());
  }

  function formatDate(ms) {
    var value = Number(ms);
    if (!Number.isFinite(value)) return "—";
    var date = new Date(value);
    if (Number.isNaN(date.getTime())) return "—";
    return date.getFullYear() + "-" + pad2(date.getMonth() + 1) + "-" + pad2(date.getDate());
  }

  function formatDateTime(ms) {
    var datePart = formatDate(ms);
    if (datePart === "—") return "—";
    return datePart + " " + formatClock(ms);
  }

  function formatMessageTime(ms, nowMs) {
    var value = Number(ms);
    if (!Number.isFinite(value)) return "—";
    var date = new Date(value);
    if (Number.isNaN(date.getTime())) return "—";
    var now = new Date(Number.isFinite(Number(nowMs)) ? Number(nowMs) : Date.now());
    var sameDay =
      date.getFullYear() === now.getFullYear() &&
      date.getMonth() === now.getMonth() &&
      date.getDate() === now.getDate();
    if (sameDay) return formatClock(value);
    var sameYear = date.getFullYear() === now.getFullYear();
    if (sameYear) return pad2(date.getMonth() + 1) + "-" + pad2(date.getDate()) + " " + formatClock(value);
    return formatDate(value) + " " + formatClock(value);
  }

  function formatDurationSeconds(totalSeconds) {
    if (totalSeconds === null || totalSeconds === undefined || totalSeconds === "") return "—";
    var value = Number(totalSeconds);
    if (!Number.isFinite(value) || value < 0) return "—";
    var seconds = Math.floor(value);
    var hours = Math.floor(seconds / 3600);
    var minutes = Math.floor((seconds % 3600) / 60);
    var rest = seconds % 60;
    if (hours > 0) return hours + ":" + pad2(minutes) + ":" + pad2(rest);
    return minutes + ":" + pad2(rest);
  }

  function formatCallDuration(seconds) {
    return formatDurationSeconds(seconds);
  }

  function formatRecordingDuration(durationMs) {
    if (durationMs === null || durationMs === undefined || durationMs === "") return "—";
    var value = Number(durationMs);
    if (!Number.isFinite(value) || value < 0) return "—";
    return formatDurationSeconds(value / 1000);
  }

  function formatBytes(bytes) {
    if (bytes === null || bytes === undefined || bytes === "") return "—";
    var value = Number(bytes);
    if (!Number.isFinite(value) || value < 0) return "—";
    if (value < 1024) return Math.round(value) + " B";
    var units = ["KB", "MB", "GB"];
    var size = value;
    var unit = "B";
    for (var i = 0; i < units.length && size >= 1024; i += 1) {
      size /= 1024;
      unit = units[i];
    }
    var digits = size >= 100 ? 0 : size >= 10 ? 1 : 2;
    return size.toFixed(digits) + " " + unit;
  }

  function formatBattery(level) {
    if (typeof level !== "number" || !Number.isFinite(level)) return "Battery —";
    return "Battery " + Math.max(0, Math.min(100, Math.round(level))) + "%";
  }

  function formatCallKind(kind) {
    switch (kind) {
      case "incoming":
        return "Incoming";
      case "outgoing":
        return "Outgoing";
      case "missed":
        return "Missed";
      case "rejected":
        return "Rejected";
      case "blocked":
        return "Blocked";
      default:
        return "Call";
    }
  }

  function formatCallState(state) {
    switch (state) {
      case "ringing":
        return "Ringing";
      case "dialing":
        return "Dialing";
      case "active":
        return "Active";
      case "held":
        return "On hold";
      case "ended":
        return "Ended";
      default:
        return state ? String(state) : "Unknown";
    }
  }

  function formatDirection(direction) {
    return direction === "out" ? "Sent" : "Received";
  }

  function digitsOnly(value) {
    return String(value == null ? "" : value).replace(/[^0-9]/g, "");
  }

  function samePhoneNumber(a, b) {
    var left = digitsOnly(a);
    var right = digitsOnly(b);
    if (!left || !right) return false;
    if (left === right) return true;
    var minLength = Math.min(left.length, right.length, 10);
    if (minLength < 7) return false;
    return left.slice(-minLength) === right.slice(-minLength);
  }

  function previewText(body) {
    var collapsed = String(body || "").split(/\s+/).filter(Boolean).join(" ");
    return collapsed.slice(0, 160);
  }

  function groupMessagesIntoThreads(messages) {
    var map = new Map();
    var list = Array.isArray(messages) ? messages : [];
    for (var i = 0; i < list.length; i += 1) {
      var message = list[i];
      if (!message || message.deleted) continue;
      var key = message.conversationKey || message.address || "";
      var entry = map.get(key);
      if (!entry) {
        entry = {
          key: key,
          address: message.address || "",
          name: null,
          lastMessagePreview: previewText(message.body),
          lastDate: Number(message.date) || 0,
          lastDirection: message.direction || "in",
          lastMessageId: message.id || "",
          unreadCount: 0,
          messageCount: 0,
        };
        map.set(key, entry);
      }
      entry.messageCount += 1;
      if (message.unread) entry.unreadCount += 1;
      var date = Number(message.date) || 0;
      if (date > entry.lastDate || (date === entry.lastDate && String(message.id || "") > entry.lastMessageId)) {
        entry.address = message.address || entry.address;
        entry.lastMessagePreview = previewText(message.body);
        entry.lastDate = date;
        entry.lastDirection = message.direction || entry.lastDirection;
        entry.lastMessageId = message.id || entry.lastMessageId;
      }
    }
    return Array.from(map.values()).sort(function (a, b) {
      if (b.lastDate !== a.lastDate) return b.lastDate - a.lastDate;
      return String(a.key).localeCompare(String(b.key));
    });
  }

  function errorText(error) {
    if (!error) return "Something went wrong.";
    if (typeof error === "string") return error;
    if (typeof error.message === "string" && error.message) return error.message;
    if (typeof error.error === "string" && error.error) return error.error;
    try {
      return JSON.stringify(error);
    } catch (_) {
      return String(error);
    }
  }

  function deriveCapabilities(status) {
    var caps = (status && status.capabilities) || null;
    var connected = Boolean(status && status.connection === "connected" && caps);
    return {
      connected: connected,
      hasCapabilities: Boolean(caps),
      canSendSms: connected && caps.sendSms === true,
      canDeleteSms: connected && caps.smsDelete === true && caps.texts === true,
      canDial: connected && caps.dial === true,
      canCallControl: connected && caps.control === true,
      canEndCall: connected && caps.control === true && caps.endCall !== false,
      canDeclineSms: connected && caps.control === true && caps.sendSms === true && caps.callDeclineSms === true,
      canSmsStatus: connected && caps.smsStatus === true,
      canRecordings: connected && caps.recordings === true,
      canCallHistory: connected && caps.callHistory === true,
      canContacts: connected && caps.contacts !== false,
      senderAdvertisesAudio: Boolean(caps && caps.audio && caps.audio !== "none"),
      desktopAudioSupported: false,
    };
  }

  function connectionInfo(status) {
    if (!status || !status.initialized) {
      return {
        key: "starting",
        label: "Starting…",
        tone: "idle",
        detail: "Opening the encrypted receiver store.",
        canConnect: false,
        canDisconnect: false,
        canForget: false,
        canSync: false,
        reconnecting: false,
      };
    }
    if (!status.storageReady) {
      return {
        key: "storage_error",
        label: "Storage unavailable",
        tone: "error",
        detail: status.storageError || "The encrypted receiver store could not be opened.",
        canConnect: false,
        canDisconnect: false,
        canForget: false,
        canSync: false,
        reconnecting: false,
      };
    }
    var caps = deriveCapabilities(status);
    var selected = Boolean(status.selectedDevice);
    var disconnected = status.connection === "disconnected";
    var base = {
      canConnect: selected && Boolean(status.paired || status.pairingPending),
      canDisconnect: status.connection !== "disconnected" || Boolean(status.reconnecting),
      canForget: Boolean(status.paired || status.pairingPending),
      canSync: caps.connected && !status.syncing,
      reconnecting: Boolean(status.reconnecting),
    };
    if (status.reconnecting) {
      return Object.assign({}, base, {
        key: "reconnecting",
        label: status.reconnectAttempt
          ? "Reconnecting (attempt " + status.reconnectAttempt + ")"
          : "Reconnecting…",
        tone: "warn",
        detail:
          status.reconnectError ||
          status.connectionError ||
          "Waiting for the paired Sender to come back.",
        canConnect: false,
        canDisconnect: true,
        canSync: false,
      });
    }
    if (status.connection === "connected") {
      return Object.assign({}, base, {
        key: "connected",
        label: "Connected",
        tone: "ok",
        detail: status.syncing
          ? "Syncing messages, contacts and call history…"
          : status.syncFailed
            ? "The last sync failed. Try Sync now."
            : status.paired
              ? "Authenticated BLE link is active."
              : "Link is active but pairing is not complete.",
        canConnect: false,
        canDisconnect: true,
      });
    }
    if (status.connection === "awaiting_hello_reply" || status.connection === "awaiting_sender_ready") {
      return Object.assign({}, base, {
        key: "connecting",
        label: "Connecting…",
        tone: "warn",
        detail:
          status.connectionError ||
          "Completing the encrypted handshake with the Sender.",
        canConnect: false,
        canDisconnect: true,
        canSync: false,
      });
    }
    if (status.pairingPending) {
      return Object.assign({}, base, {
        key: "pairing_pending",
        label: "Pairing pending",
        tone: "warn",
        detail:
          status.connectionError ||
          "Keep the Sender nearby and press Connect to finish pairing.",
        canConnect: selected,
        canForget: true,
        canSync: false,
      });
    }
    if (status.paired) {
      return Object.assign({}, base, {
        key: "disconnected",
        label: "Disconnected",
        tone: "idle",
        detail: selected
          ? status.connectionError || "Saved pairing is ready. Press Connect to reconnect."
          : "Saved pairing found. Scan for and select the Sender to reconnect.",
        canConnect: selected,
        canDisconnect: false,
        canForget: true,
        canSync: false,
      });
    }
    return Object.assign({}, base, {
      key: disconnected ? "unpaired" : String(status.connection || "idle"),
      label: "Not paired",
      tone: "idle",
      detail: selected
        ? "Paste the Sender's pairing QR payload to pair this device."
        : "Scan for an Android Sender and select it to begin pairing.",
      canConnect: false,
      canDisconnect: false,
      canForget: false,
      canSync: false,
    });
  }

  function callCapabilities(call, status) {
    var caps = (status && status.capabilities) || {};
    var connected = Boolean(status && status.connection === "connected");
    var control = connected && caps.control === true;
    var endEnabled = control && caps.endCall !== false;
    var state = call ? call.state : "";
    var ringing = state === "ringing";
    var offered = Boolean(call && call.controlOffered !== false);
    var owned = Boolean(call && call.owned);
    var managed = Boolean(call && call.managed && call.control);
    var controlHold = Boolean(call && call.control && call.control.hold);
    var controlTake = Boolean(call && call.control && call.control.take);
    var canEnd =
      Boolean(call) &&
      endEnabled &&
      offered &&
      (state === "dialing" || !call.control || owned || ringing);
    return {
      isRinging: ringing,
      canAnswer: Boolean(call) && ringing && control && offered,
      canEnd: canEnd,
      canDecline: canEnd && ringing,
      endLabel: ringing ? "Decline" : "End call",
      canHold:
        managed &&
        control &&
        caps.callControls === true &&
        owned &&
        controlHold &&
        state === "active",
      canResume:
        managed &&
        control &&
        caps.callControls === true &&
        owned &&
        controlHold &&
        state === "held",
      canTake:
        managed &&
        control &&
        caps.callControls === true &&
        controlTake &&
        !owned &&
        state === "active",
      canDtmf:
        managed &&
        control &&
        caps.callControls === true &&
        owned &&
        offered &&
        state === "active",
      canDeclineSms:
        Boolean(call) && ringing && control && caps.sendSms === true && caps.callDeclineSms === true,
    };
  }

  function simLinesFor(status, mode) {
    var routes = status && status.senderStatus && status.senderStatus.simRoutes;
    var lines = (routes && Array.isArray(routes.lines) && routes.lines) || [];
    if (mode === "call") {
      return lines.filter(function (line) {
        return line && line.calls === true;
      });
    }
    return lines.slice();
  }

  function defaultSimId(status, mode) {
    var routes = status && status.senderStatus && status.senderStatus.simRoutes;
    if (!routes) return null;
    var lines = simLinesFor(status, mode);
    var has = function (id) {
      return lines.some(function (line) {
        return line.id === id;
      });
    };
    if (typeof routes.configured === "number" && has(routes.configured)) return routes.configured;
    var preferred = mode === "call" ? routes.callDefault : routes.smsDefault;
    if (typeof preferred === "number" && has(preferred)) return preferred;
    if (lines.length === 1) return lines[0].id;
    return null;
  }

  function callSimRequired(status) {
    var routes = status && status.senderStatus && status.senderStatus.simRoutes;
    if (!routes) return false;
    if (routes.callSelectionRequired === true) return true;
    return simLinesFor(status, "call").length > 1 && defaultSimId(status, "call") === null;
  }

  function formatSimLabel(line) {
    if (!line) return "SIM";
    var label = String(line.label || "").trim();
    return label || "SIM " + line.id;
  }

  return {
    utf8ByteLength: utf8ByteLength,
    parsePairingPayload: parsePairingPayload,
    validateSmsBody: validateSmsBody,
    validateSmsAddress: validateSmsAddress,
    validateDialAddress: validateDialAddress,
    validateDtmf: validateDtmf,
    formatClock: formatClock,
    formatDate: formatDate,
    formatDateTime: formatDateTime,
    formatMessageTime: formatMessageTime,
    formatCallDuration: formatCallDuration,
    formatRecordingDuration: formatRecordingDuration,
    formatBytes: formatBytes,
    formatBattery: formatBattery,
    formatCallKind: formatCallKind,
    formatCallState: formatCallState,
    formatDirection: formatDirection,
    digitsOnly: digitsOnly,
    samePhoneNumber: samePhoneNumber,
    previewText: previewText,
    groupMessagesIntoThreads: groupMessagesIntoThreads,
    errorText: errorText,
    deriveCapabilities: deriveCapabilities,
    connectionInfo: connectionInfo,
    callCapabilities: callCapabilities,
    simLinesFor: simLinesFor,
    defaultSimId: defaultSimId,
    callSimRequired: callSimRequired,
    formatSimLabel: formatSimLabel,
  };
});
