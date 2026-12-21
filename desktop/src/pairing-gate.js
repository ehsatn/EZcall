(function (root, factory) {
  "use strict";
  var api = factory();
  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  } else {
    root.EzcallPairingGate = api;
  }
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  /**
   * Guards async pairing views against stale responses:
   * - startOperation() begins a new user action (new code / cancel) and
   *   invalidates every earlier begin/poll response.
   * - startPoll() starts a poll within the current generation. Polls are
   *   sequence-numbered so an older response can never overwrite a newer one.
   * - accept(token) only accepts the newest response for the current generation.
   * - invalidate() discards in-flight responses after a terminal state.
   */
  function createGate() {
    var generation = 0;
    var sequence = 0;
    var lastApplied = 0;

    return {
      startOperation: function () {
        generation += 1;
        sequence += 1;
        return { generation: generation, seq: sequence };
      },
      startPoll: function () {
        sequence += 1;
        return { generation: generation, seq: sequence };
      },
      isCurrent: function (token) {
        return Boolean(token) && token.generation === generation;
      },
      accept: function (token) {
        if (!token || token.generation !== generation) return false;
        if (token.seq <= lastApplied) return false;
        lastApplied = token.seq;
        return true;
      },
      invalidate: function () {
        generation += 1;
      },
      generation: function () {
        return generation;
      },
    };
  }

  function isTerminalPhase(phase) {
    return phase === "authenticated" || phase === "expired" || phase === "locked" || phase === "idle";
  }

  function isConfirmingPhase(phase) {
    return phase === "confirming";
  }

  function shouldShowCredentials(view) {
    return Boolean(view && view.active === true && view.phase === "waiting");
  }

  /** Continue polling while waiting, confirming, or until an authenticated view has paired metadata. */
  function shouldKeepPolling(view) {
    if (!view) return false;
    if (view.phase === "waiting" || view.phase === "confirming") return true;
    return view.phase === "authenticated" && !isPairedView(view);
  }

  /**
   * A view is truly paired only when the backend carries pairedPeer metadata
   * from a completed mutual-ready exchange (and reports the save outcome).
   * `confirming` or a bare `authenticated` view must never be shown as Paired.
   */
  function isPairedView(view) {
    return Boolean(
      view &&
        view.phase === "authenticated" &&
        typeof view.pairedPeer === "string" &&
        view.pairedPeer.length > 0 &&
        (view.saved === true || view.saved === false)
    );
  }

  function phaseLabel(view) {
    var phase = view && view.phase ? view.phase : "idle";
    if (phase === "authenticated") return isPairedView(view) ? "Paired" : "Confirming";
    if (phase === "confirming") return "Confirming";
    if (phase === "waiting") return "Waiting";
    if (phase === "expired") return "Expired";
    if (phase === "locked") return "Locked";
    if (phase === "idle") return "Starting";
    return phase;
  }

  function countdownText(view) {
    if (!view) return "Waiting for a phone";
    if (shouldShowCredentials(view)) return "Waiting for a phone";
    if (view.phase === "confirming") return "Confirming secure link…";
    if (view.phase === "authenticated") {
      return isPairedView(view) ? "Paired" : "Confirming secure link…";
    }
    if (view.phase === "expired") return "Expired";
    if (view.phase === "locked") return "Locked";
    return "Not pairing";
  }

  return {
    createGate: createGate,
    isTerminalPhase: isTerminalPhase,
    isConfirmingPhase: isConfirmingPhase,
    shouldShowCredentials: shouldShowCredentials,
    shouldKeepPolling: shouldKeepPolling,
    isPairedView: isPairedView,
    phaseLabel: phaseLabel,
    countdownText: countdownText,
  };
});
