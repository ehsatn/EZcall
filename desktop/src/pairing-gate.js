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

  function shouldShowCredentials(view) {
    return Boolean(view && view.active === true && view.phase === "waiting");
  }

  return {
    createGate: createGate,
    isTerminalPhase: isTerminalPhase,
    shouldShowCredentials: shouldShowCredentials,
  };
});
