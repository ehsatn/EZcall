import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { createGate, isTerminalPhase, shouldShowCredentials } = require("../src/pairing-gate.js");

test("a begin response arriving after cancel is ignored", () => {
  const gate = createGate();
  const begin = gate.startOperation();
  gate.invalidate(); // cancel / terminal state
  assert.equal(gate.isCurrent(begin), false);
  assert.equal(gate.accept(begin), false);
});

test("a slow poll cannot overwrite a newer begin response", async () => {
  const gate = createGate();
  const poll = gate.startPoll(); // gen 0, in flight
  const begin = gate.startOperation(); // New code button clicked
  assert.equal(gate.accept(poll), false);
  assert.equal(gate.accept(begin), true);
});

test("out-of-order poll responses apply only the newest response", () => {
  const gate = createGate();
  const first = gate.startPoll();
  const second = gate.startPoll();
  // Second poll resolves first, then stale first poll arrives.
  assert.equal(gate.accept(second), true);
  assert.equal(gate.accept(first), false);
  // A duplicate of the newest response is also ignored.
  assert.equal(gate.accept(second), false);
});

test("cancel invalidates all in-flight polls", () => {
  const gate = createGate();
  gate.startOperation();
  const poll = gate.startPoll();
  const cancel = gate.startOperation();
  assert.equal(gate.accept(poll), false);
  assert.equal(gate.isCurrent(cancel), true);
  assert.equal(gate.accept(cancel), true);
});

test("terminal phases hide credentials even if a backend view sets active", () => {
  for (const phase of ["authenticated", "expired", "locked", "idle"]) {
    assert.equal(isTerminalPhase(phase), true);
    assert.equal(shouldShowCredentials({ active: true, phase }), false);
  }
  assert.equal(shouldShowCredentials({ active: true, phase: "waiting" }), true);
  assert.equal(shouldShowCredentials({ active: false, phase: "waiting" }), false);
  assert.equal(shouldShowCredentials(null), false);
});

test("polling continues while confirming and stops at terminal states", () => {
  const { shouldKeepPolling, isConfirmingPhase } = require("../src/pairing-gate.js");
  assert.equal(shouldKeepPolling({ phase: "waiting", active: true }), true);
  assert.equal(shouldKeepPolling({ phase: "confirming", active: true }), true);
  assert.equal(isConfirmingPhase("confirming"), true);
  assert.equal(shouldKeepPolling({ phase: "authenticated", active: false }), true);
  assert.equal(shouldKeepPolling({ phase: "authenticated", pairedPeer: "Pixel 9", saved: true }), false);
  assert.equal(shouldKeepPolling({ phase: "authenticated", pairedPeer: "Pixel 9", saved: false }), false);
  assert.equal(shouldKeepPolling({ phase: "expired" }), false);
  assert.equal(shouldKeepPolling({ phase: "locked" }), false);
  assert.equal(shouldKeepPolling({ phase: "idle" }), false);
  assert.equal(shouldKeepPolling(null), false);
});

test("paired label requires pairedPeer and saved metadata", () => {
  const { isPairedView, phaseLabel } = require("../src/pairing-gate.js");
  assert.equal(isPairedView({ phase: "authenticated" }), false);
  assert.equal(isPairedView({ phase: "authenticated", pairedPeer: "" , saved: true }), false);
  assert.equal(isPairedView({ phase: "authenticated", pairedPeer: "Pixel 9" }), false);
  assert.equal(isPairedView({ phase: "authenticated", pairedPeer: "Pixel 9", saved: true }), true);
  assert.equal(isPairedView({ phase: "authenticated", pairedPeer: "Pixel 9", saved: false }), true);
  assert.equal(isPairedView({ phase: "confirming", pairedPeer: "Pixel 9", saved: true }), false);
  assert.equal(phaseLabel({ phase: "confirming" }), "Confirming");
  assert.equal(phaseLabel({ phase: "authenticated" }), "Confirming");
  assert.equal(phaseLabel({ phase: "authenticated", pairedPeer: "Pixel 9", saved: true }), "Paired");
  assert.equal(phaseLabel({ phase: "locked" }), "Locked");
});

test("countdown/label text is accurate for terminal and confirming views", () => {
  const { countdownText } = require("../src/pairing-gate.js");
  assert.equal(countdownText({ phase: "waiting", active: true }), "Waiting for a phone");
  assert.equal(countdownText({ phase: "confirming" }), "Confirming secure link…");
  assert.equal(countdownText({ phase: "authenticated" }), "Confirming secure link…");
  assert.equal(
    countdownText({ phase: "authenticated", pairedPeer: "Pixel 9", saved: true }),
    "Paired"
  );
  assert.equal(countdownText({ phase: "expired" }), "Expired");
  assert.equal(countdownText({ phase: "locked" }), "Locked");
  assert.equal(countdownText({ phase: "idle" }), "Not pairing");
  assert.equal(countdownText(null), "Waiting for a phone");
});
