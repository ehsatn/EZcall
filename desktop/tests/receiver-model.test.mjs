import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const model = require("../src/receiver-model.js");

test("pairing payload parser accepts xcall prefix or raw 43-char secret", () => {
  const secret = "A".repeat(43);
  const full = "xcall:v1:" + secret;
  assert.deepEqual(model.parsePairingPayload("  " + full + "\n"), {
    ok: true,
    payload: full,
    error: null,
  });
  assert.equal(model.parsePairingPayload(secret).payload, full);
  assert.equal(model.parsePairingPayload("").ok, false);
  assert.equal(model.parsePairingPayload("not-a-code").ok, false);
  assert.equal(model.parsePairingPayload("xcall:v1:" + "!".repeat(43)).ok, false);
  assert.equal(model.parsePairingPayload("xcall:v1:" + "A".repeat(42)).ok, false);
  assert.equal(model.parsePairingPayload("x".repeat(300)).ok, false);
});

test("SMS, dial and DTMF validation mirror backend limits", () => {
  assert.equal(model.validateSmsBody("hello").ok, true);
  assert.equal(model.validateSmsBody("   ").ok, false);
  assert.equal(model.validateSmsBody("a".repeat(1025)).ok, false);
  // Multibyte text is limited by UTF-8 bytes, not UTF-16 code units.
  assert.equal(model.utf8ByteLength("سلام"), 8);
  assert.equal(model.validateSmsBody("س".repeat(400)).ok, true); // 800 bytes
  assert.equal(model.validateSmsBody("س".repeat(600)).ok, false); // 1200 bytes

  assert.equal(model.validateSmsAddress("+98 912 123 4567").ok, true);
  assert.equal(model.validateSmsAddress("0912-123-4567").ok, true);
  assert.equal(model.validateSmsAddress("12345").ok, false);
  assert.equal(model.validateSmsAddress("call me").ok, false);
  assert.equal(model.validateSmsAddress("").ok, false);

  assert.equal(model.validateDialAddress("#123").ok, true);
  assert.equal(model.validateDialAddress("abc").ok, false);
  assert.equal(model.validateDtmf("#").ok, true);
  assert.equal(model.validateDtmf("12").ok, false);
});

test("formatting helpers produce stable human-readable values", () => {
  assert.equal(model.formatCallDuration(65), "1:05");
  assert.equal(model.formatCallDuration(3661), "1:01:01");
  assert.equal(model.formatCallDuration(null), "—");
  assert.equal(model.formatRecordingDuration(90000), "1:30");
  assert.equal(model.formatBytes(512), "512 B");
  assert.equal(model.formatBytes(1536), "1.50 KB");
  assert.equal(model.formatBytes(5 * 1024 * 1024), "5.00 MB");
  assert.equal(model.formatBattery(82), "Battery 82%");
  assert.equal(model.formatBattery(null), "Battery —");
  assert.equal(model.formatCallKind("missed"), "Missed");
  assert.equal(model.formatCallState("held"), "On hold");
  assert.equal(model.formatDirection("out"), "Sent");

  const local = new Date(2026, 0, 2, 9, 5, 0).getTime();
  assert.equal(model.formatDate(local), "2026-01-02");
  assert.equal(model.formatClock(local), "09:05");
  assert.equal(model.formatDateTime(local), "2026-01-02 09:05");
  const sameDayLater = new Date(2026, 0, 2, 18, 30, 0).getTime();
  assert.equal(model.formatMessageTime(local, sameDayLater), "09:05");
  assert.equal(model.formatMessageTime(local, new Date(2026, 0, 5).getTime()), "01-02 09:05");
  assert.equal(model.formatMessageTime(local, new Date(2027, 0, 5).getTime()), "2026-01-02 09:05");
});

test("thread grouping is deterministic and tracks unread counts", () => {
  const threads = model.groupMessagesIntoThreads([
    { id: "a1", address: "0912", body: "old", date: 10, direction: "in", unread: false, conversationKey: "+98912" },
    { id: "a2", address: "+98912", body: "new\n  body", date: 30, direction: "out", unread: false, conversationKey: "+98912" },
    { id: "b1", address: "100", body: "hello", date: 20, direction: "in", unread: true, conversationKey: "100" },
    { id: "deleted", address: "100", body: "nope", date: 40, direction: "in", unread: true, conversationKey: "100", deleted: true },
  ]);
  assert.equal(threads.length, 2);
  assert.equal(threads[0].key, "+98912");
  assert.equal(threads[0].lastMessagePreview, "new body");
  assert.equal(threads[0].lastDirection, "out");
  assert.equal(threads[0].messageCount, 2);
  assert.equal(threads[0].unreadCount, 0);
  assert.equal(threads[1].key, "100");
  assert.equal(threads[1].unreadCount, 1);
  assert.equal(threads[1].messageCount, 1);
});

test("phone comparison tolerates formatting and country prefixes", () => {
  assert.equal(model.samePhoneNumber("+98 912 123 4567", "09121234567"), true);
  assert.equal(model.samePhoneNumber("+1 (555) 010-0100", "5550100100"), true);
  assert.equal(model.samePhoneNumber("123", "456"), false);
  assert.equal(model.digitsOnly("+98-912"), "98912");
});

function status(overrides) {
  return Object.assign(
    {
      initialized: true,
      storageReady: true,
      storageError: null,
      connection: "connected",
      reconnecting: false,
      reconnectAttempt: 0,
      reconnectError: null,
      connectionError: null,
      paired: true,
      pairingPending: false,
      activePeerId: "ble:AA",
      pairedDevices: [],
      selectedDevice: { id: "dev", address: "AA", name: "Pixel", peerId: "ble:AA", selected: true },
      capabilities: {
        control: true,
        dial: true,
        audio: "two_way",
        texts: true,
        contacts: true,
        sendSms: true,
        endCall: true,
        callControls: true,
        takeCall: true,
        smsDelete: true,
        smsReadWrite: true,
        callDeclineSms: true,
        callHistory: true,
        recordings: true,
      },
      senderStatus: {
        seen: true,
        battery: 80,
        simRoutes: {
          lines: [
            { id: 1, label: "SIM 1", calls: true },
            { id: 2, label: "SIM 2", calls: false },
          ],
          callDefault: null,
          smsDefault: 1,
          configured: null,
          callSelectionRequired: true,
        },
      },
      activeCall: null,
      managedCalls: [],
      pendingCall: null,
      syncing: false,
    },
    overrides
  );
}

test("connection and capability derivation covers storage, reconnecting and paired states", () => {
  assert.equal(model.connectionInfo(null).key, "starting");
  assert.equal(model.connectionInfo(status({ initialized: false })).label, "Starting…");
  const storage = model.connectionInfo(status({ storageReady: false, storageError: "keychain offline" }));
  assert.equal(storage.key, "storage_error");
  assert.equal(storage.tone, "error");
  assert.equal(storage.detail, "keychain offline");

  const connected = model.connectionInfo(status({}));
  assert.equal(connected.label, "Connected");
  assert.equal(connected.tone, "ok");
  assert.equal(connected.canSync, true);
  assert.equal(connected.canDisconnect, true);
  assert.equal(connected.canConnect, false);

  const reconnect = model.connectionInfo(
    status({ connection: "disconnected", reconnecting: true, reconnectAttempt: 2, reconnectError: "not found" })
  );
  assert.equal(reconnect.key, "reconnecting");
  assert.equal(reconnect.label, "Reconnecting (attempt 2)");
  assert.equal(reconnect.canConnect, false);

  const pending = model.connectionInfo(status({ connection: "disconnected", paired: false, pairingPending: true }));
  assert.equal(pending.key, "pairing_pending");
  assert.equal(pending.canConnect, true);

  const disconnected = model.connectionInfo(status({ connection: "disconnected" }));
  assert.equal(disconnected.key, "disconnected");
  assert.equal(disconnected.canConnect, true);
  assert.equal(disconnected.canSync, false);

  const noSelection = model.connectionInfo(status({ connection: "disconnected", selectedDevice: null }));
  assert.equal(noSelection.canConnect, false);
  assert.equal(noSelection.canForget, true);

  const caps = model.deriveCapabilities(status({}));
  assert.equal(caps.canSendSms, true);
  assert.equal(caps.canDeleteSms, true);
  assert.equal(caps.desktopAudioSupported, false);
  assert.equal(caps.senderAdvertisesAudio, true);
  assert.equal(model.deriveCapabilities(status({ connection: "disconnected" })).canSendSms, false);
});

test("SIM routing helpers filter call-capable lines and defaults", () => {
  const st = status({});
  assert.deepEqual(model.simLinesFor(st, "sms").map((line) => line.id), [1, 2]);
  assert.deepEqual(model.simLinesFor(st, "call").map((line) => line.id), [1]);
  assert.equal(model.defaultSimId(st, "sms"), 1);
  assert.equal(model.defaultSimId(st, "call"), 1);
  assert.equal(model.callSimRequired(st), true);

  const routes = st.senderStatus.simRoutes;
  const multi = status({
    senderStatus: {
      seen: true,
      simRoutes: Object.assign({}, routes, {
        lines: [
          { id: 3, label: "A", calls: true },
          { id: 4, label: "B", calls: true },
        ],
        callDefault: 4,
        callSelectionRequired: false,
      }),
    },
  });
  assert.equal(model.callSimRequired(multi), false);
  assert.equal(model.defaultSimId(multi, "call"), 4);
  assert.equal(model.formatSimLabel({ id: 9, label: "" }), "SIM 9");
});

test("call capabilities gate actions on state, ownership and Sender capabilities", () => {
  const st = status({});
  const ringing = {
    id: "c1",
    address: "+98912",
    state: "ringing",
    controlOffered: true,
    owned: false,
    managed: true,
    control: { owner: "other", hold: true, take: true, incoming: true },
  };
  const rc = model.callCapabilities(ringing, st);
  assert.equal(rc.isRinging, true);
  assert.equal(rc.canAnswer, true);
  assert.equal(rc.canDecline, true);
  assert.equal(rc.canDeclineSms, true);
  assert.equal(rc.canEnd, true);
  assert.equal(rc.endLabel, "Decline");
  assert.equal(rc.canHold, false);
  assert.equal(rc.canTake, false);

  const active = Object.assign({}, ringing, { state: "active", owned: true, controlOffered: true });
  const ac = model.callCapabilities(active, st);
  assert.equal(ac.isRinging, false);
  assert.equal(ac.canHold, true);
  assert.equal(ac.canResume, false);
  assert.equal(ac.canTake, false);
  assert.equal(ac.canDtmf, true);
  assert.equal(ac.canDecline, false);
  assert.equal(ac.canEnd, true);
  assert.equal(ac.endLabel, "End call");

  const held = Object.assign({}, active, { state: "held" });
  assert.equal(model.callCapabilities(held, st).canResume, true);
  assert.equal(model.callCapabilities(held, st).canDtmf, false);

  const remote = Object.assign({}, active, { owned: false });
  assert.equal(model.callCapabilities(remote, st).canHold, false);
  assert.equal(model.callCapabilities(remote, st).canTake, true);
  assert.equal(model.callCapabilities(remote, st).canDtmf, false);
  assert.equal(model.callCapabilities(remote, st).canEnd, false);

  const disconnected = model.callCapabilities(ringing, status({ connection: "disconnected" }));
  assert.equal(disconnected.canAnswer, false);
  assert.equal(disconnected.canDecline, false);

  const noSendCaps = Object.assign({}, status({}).capabilities, { sendSms: false });
  const noSend = status({ capabilities: noSendCaps });
  assert.equal(model.deriveCapabilities(noSend).canDeclineSms, false);
  assert.equal(model.callCapabilities(ringing, noSend).canDeclineSms, false);
});

test("error text handles typed backend errors and plain strings", () => {
  assert.equal(model.errorText({ code: "busy", message: "Try later" }), "Try later");
  assert.equal(model.errorText("plain"), "plain");
  assert.equal(model.errorText(null), "Something went wrong.");
});
