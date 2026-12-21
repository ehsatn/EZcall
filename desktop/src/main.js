(() => {
  "use strict";

  const model = window.EzcallReceiverModel;
  const tauriCore = window.__TAURI__ && window.__TAURI__.core;
  const invoke = tauriCore && typeof tauriCore.invoke === "function" ? tauriCore.invoke.bind(tauriCore) : null;
  const eventApi = window.__TAURI__ && window.__TAURI__.event;

  function el(id) {
    return document.getElementById(id);
  }

  const ui = {
    connectionChip: el("connection-chip"),
    batteryChip: el("battery-chip"),
    syncButton: el("sync-button"),
    storageBanner: el("storage-banner"),
    storageMessage: el("storage-message"),
    retryStorage: el("retry-storage"),
    connectionBanner: el("connection-banner"),
    connectionBannerText: el("connection-banner-text"),
    unreadBadge: el("unread-badge"),
    contactCount: el("contact-count"),
    ringIndicator: el("ring-indicator"),
    threadSearch: el("thread-search"),
    threadStatus: el("thread-status"),
    threadList: el("thread-list"),
    threadLoadMore: el("thread-load-more"),
    conversationTitle: el("conversation-title"),
    conversationSubtitle: el("conversation-subtitle"),
    markAllRead: el("mark-all-read"),
    loadOlderMessages: el("load-older-messages"),
    conversationMessages: el("conversation-messages"),
    conversationStatus: el("conversation-status"),
    pendingSmsStatus: el("pending-sms-status"),
    composeForm: el("compose-form"),
    composeAddress: el("compose-address"),
    composeSimField: el("compose-sim-field"),
    composeSim: el("compose-sim"),
    composeBody: el("compose-body"),
    composeCounter: el("compose-counter"),
    composeCapability: el("compose-capability"),
    composeError: el("compose-error"),
    composeSend: el("compose-send"),
    contactSearch: el("contact-search"),
    contactStatus: el("contact-status"),
    contactList: el("contact-list"),
    contactLoadMore: el("contact-load-more"),
    dialerForm: el("dialer-form"),
    dialerAddress: el("dialer-address"),
    dialerSimField: el("dialer-sim-field"),
    dialerSim: el("dialer-sim"),
    dialerError: el("dialer-error"),
    dialerHint: el("dialer-hint"),
    dialerSubmit: el("dialer-submit"),
    callSearch: el("call-search"),
    callStatus: el("call-status"),
    callList: el("call-list"),
    callLoadMore: el("call-load-more"),
    callPanel: el("call-panel"),
    callTitle: el("call-title"),
    callAddress: el("call-address"),
    callStateChip: el("call-state-chip"),
    callPulse: el("call-pulse"),
    callError: el("call-error"),
    callRecovery: el("call-recovery"),
    callActions: el("call-actions"),
    declineSmsForm: el("decline-sms-form"),
    declineSmsInput: el("decline-sms-input"),
    declineSmsError: el("decline-sms-error"),
    dtmfPad: el("dtmf-pad"),
    dtmfGrid: el("dtmf-grid"),
    callOtherWrap: el("call-other-wrap"),
    callOtherList: el("call-other-list"),
    storageState: el("storage-state"),
    connectionState: el("connection-state"),
    pairedState: el("paired-state"),
    selectedDeviceState: el("selected-device-state"),
    activePeerState: el("active-peer-state"),
    lastSyncState: el("last-sync-state"),
    deviceMessage: el("device-message"),
    deviceConnect: el("device-connect"),
    deviceDisconnect: el("device-disconnect"),
    deviceForget: el("device-forget"),
    batteryState: el("battery-state"),
    networkState: el("network-state"),
    signalState: el("signal-state"),
    simState: el("sim-state"),
    capabilityChips: el("capability-chips"),
    senderStatusHint: el("sender-status-hint"),
    scanStart: el("scan-start"),
    scanStop: el("scan-stop"),
    scanState: el("scan-state"),
    scanList: el("scan-list"),
    pairForm: el("pair-form"),
    pairPayload: el("pair-payload"),
    pairError: el("pair-error"),
    pairSubmit: el("pair-submit"),
    savedList: el("saved-list"),
    savedEmpty: el("saved-empty"),
    recordingsRefresh: el("recordings-refresh"),
    recordingsStatus: el("recordings-status"),
    recordingsList: el("recordings-list"),
    toasts: el("toasts"),
  };

  const state = {
    status: null,
    playbackToken: 0,
    activeTab: "messages",
    scan: { scanning: false, error: null, devices: [] },
    threads: { items: [], total: 0, hasMore: false, search: "", loading: false, error: null },
    conversation: {
      key: null,
      address: null,
      name: null,
      items: [],
      total: 0,
      hasMore: false,
      loading: false,
      loadingOlder: false,
      error: null,
      draft: false,
    },
    contacts: { items: [], total: 0, hasMore: false, search: "", loading: false, error: null },
    calls: { items: [], total: 0, hasMore: false, search: "", loading: false, error: null },
    recordings: {
      items: [],
      supported: false,
      loading: false,
      error: null,
      downloadId: null,
      downloadError: null,
      listLoading: false,
      loaded: false,
    },
    dialerSim: "",
    composeSim: "",
    lastDialedAddress: "",
    playingRecording: null,
    audioContext: null,
    audioSource: null,
    lastCallId: null,
    lastStatusSignature: "",
    scanTimer: null,
  };

  const counters = {
    threads: 0,
    conversation: 0,
    contacts: 0,
    calls: 0,
    recordings: 0,
  };

  function errorText(error) {
    return model ? model.errorText(error) : String(error && error.message ? error.message : error);
  }

  function call(command, args) {
    if (!invoke) {
      return Promise.reject(new Error("Desktop backend is not available. Launch this app through Tauri."));
    }
    return invoke(command, args || {});
  }

  function toast(message, tone) {
    if (!message) return;
    const node = document.createElement("div");
    node.className = "toast";
    node.dataset.tone = tone || "info";
    node.textContent = String(message);
    ui.toasts.append(node);
    while (ui.toasts.childElementCount > 4) {
      ui.toasts.firstElementChild.remove();
    }
    window.setTimeout(() => node.remove(), tone === "error" ? 6500 : 4200);
  }

  function setText(node, value) {
    if (node) node.textContent = value == null ? "" : String(value);
  }

  function setError(node, message) {
    if (!node) return;
    const text = message ? String(message) : "";
    node.textContent = text;
    node.hidden = !text;
  }

  function setHintVisible(node, visible, text) {
    if (!node) return;
    if (text !== undefined) node.textContent = text;
    node.hidden = !visible;
  }

  function emptyState(text) {
    const div = document.createElement("div");
    div.className = "empty-state";
    div.textContent = text;
    return div;
  }

  function setBusy(button, busy, busyLabel) {
    if (!button) return;
    if (busy) {
      if (!button.dataset.label) button.dataset.label = button.textContent;
      button.disabled = true;
      if (busyLabel) button.textContent = busyLabel;
    } else {
      button.disabled = false;
      if (button.dataset.label) {
        button.textContent = button.dataset.label;
        delete button.dataset.label;
      }
    }
  }

  function confirmButton(label, confirmLabel, className, action) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "btn btn-small " + (className || "btn-tonal");
    button.textContent = label;
    let armed = false;
    let timer = null;
    const reset = () => {
      armed = false;
      if (timer) window.clearTimeout(timer);
      timer = null;
      button.textContent = label;
      button.classList.remove("is-confirming");
    };
    button.addEventListener("click", async () => {
      if (!armed) {
        armed = true;
        button.textContent = confirmLabel;
        button.classList.add("is-confirming");
        timer = window.setTimeout(reset, 4500);
        return;
      }
      reset();
      button.disabled = true;
      try {
        await action();
      } catch (error) {
        toast(errorText(error), "error");
      } finally {
        if (button.isConnected) button.disabled = false;
      }
    });
    return button;
  }

  function attachConfirm(button, label, confirmLabel, action) {
    let armed = false;
    let timer = null;
    const reset = () => {
      armed = false;
      if (timer) window.clearTimeout(timer);
      timer = null;
      button.textContent = label;
      button.classList.remove("is-confirming");
    };
    button.addEventListener("click", async () => {
      if (!armed) {
        armed = true;
        button.textContent = confirmLabel;
        button.classList.add("is-confirming");
        timer = window.setTimeout(reset, 4500);
        return;
      }
      reset();
      button.disabled = true;
      try {
        await action();
      } catch (error) {
        toast(errorText(error), "error");
      } finally {
        button.disabled = false;
        renderDevicesPanel();
      }
    });
    return { reset };
  }

  function contactNameFor(address) {
    const contacts = (state.contacts && state.contacts.items) || [];
    for (const contact of contacts) {
      for (const number of contact.numbers || []) {
        if (model.samePhoneNumber(number, address)) {
          return contact.name || null;
        }
      }
    }
    return null;
  }

  function populateSimSelect(select, field, status, mode, key) {
    if (!select || !field) return "";
    const lines = model.simLinesFor(status, mode);
    if (!lines.length) {
      field.hidden = true;
      if (select.childElementCount) select.replaceChildren();
      state[key] = "";
      return "";
    }
    field.hidden = false;
    const previous = state[key];
    select.replaceChildren();
    const defaultOption = document.createElement("option");
    defaultOption.value = "";
    defaultOption.textContent = mode === "call" ? "Choose SIM…" : "Default SIM";
    select.append(defaultOption);
    for (const line of lines) {
      const option = document.createElement("option");
      option.value = String(line.id);
      option.textContent = model.formatSimLabel(line);
      select.append(option);
    }
    const hasPrevious = previous !== "" && lines.some((line) => String(line.id) === previous);
    if (hasPrevious) {
      select.value = previous;
    } else {
      const defaultId = model.defaultSimId(status, mode);
      select.value = defaultId === null ? "" : String(defaultId);
    }
    state[key] = select.value;
    return select.value;
  }

  // ---- status rendering ------------------------------------------------

  function setStatus(next) {
    if (!next) return;
    const signature = JSON.stringify(next);
    const changed = signature !== state.lastStatusSignature;
    state.status = next;
    if (next.scan) state.scan = next.scan;
    if (next.recordingsSupported !== undefined) {
      state.recordings.supported = Boolean(next.recordingsSupported);
    }
    if (!changed) return;
    state.lastStatusSignature = signature;
    renderStatus();
    renderCallPanel();
    renderDevicesPanel();
    renderRecordings();
  }

  function renderStatus() {
    const status = state.status;
    if (!model) return;
    if (!status) {
      ui.connectionChip.textContent = "Starting…";
      ui.connectionChip.dataset.tone = "idle";
      return;
    }
    const info = model.connectionInfo(status);
    ui.connectionChip.textContent = info.label;
    ui.connectionChip.dataset.tone = info.tone;
    setText(ui.storageState, status.storageReady ? "Ready (encrypted SQLite)" : status.initialized ? "Unavailable" : "Starting…");

    if (status.initialized && !status.storageReady) {
      ui.storageBanner.hidden = false;
      setText(ui.storageMessage, status.storageError || "The encrypted receiver store is unavailable.");
    } else {
      ui.storageBanner.hidden = true;
    }

    const showConnectionBanner =
      status.initialized &&
      (status.reconnecting || Boolean(status.connectionError) || info.key === "pairing_pending");
    ui.connectionBanner.hidden = !showConnectionBanner;
    if (showConnectionBanner) {
      setText(
        ui.connectionBannerText,
        status.reconnecting
          ? status.reconnectError || status.connectionError || info.detail
          : status.connectionError || info.detail
      );
    }

    const senderStatus = status.senderStatus;
    if (senderStatus && typeof senderStatus.battery === "number") {
      ui.batteryChip.hidden = false;
      setText(ui.batteryChip, model.formatBattery(senderStatus.battery));
    } else {
      ui.batteryChip.hidden = true;
    }

    ui.syncButton.disabled = !info.canSync;
    setText(ui.syncButton, status.syncing ? "Syncing…" : "Sync now");

    const unread = status.counts ? status.counts.unreadMessages : 0;
    ui.unreadBadge.hidden = !unread;
    setText(ui.unreadBadge, unread > 99 ? "99+" : unread);
    const contactTotal = status.counts ? status.counts.contacts : 0;
    ui.contactCount.hidden = !contactTotal;
    setText(ui.contactCount, contactTotal > 999 ? "999+" : contactTotal);
    ui.ringIndicator.hidden = !(status.activeCall && status.activeCall.state === "ringing");

    if (status.pendingSms) {
      ui.pendingSmsStatus.hidden = false;
      const target = status.pendingSms.address ? " to " + status.pendingSms.address : "";
      setText(ui.pendingSmsStatus, (status.pendingSms.status || "Sending SMS…") + target);
    } else {
      ui.pendingSmsStatus.hidden = true;
    }

    renderComposerState();
    renderDialerState();
    renderThreadList();
    renderConversation();
    renderContactsList();
    renderCallsList();
  }

  // ---- tabs -------------------------------------------------------------

  const tabButtons = Array.from(document.querySelectorAll('[role="tab"]'));

  function activateTab(name, options) {
    const opts = options || {};
    if (!["messages", "contacts", "calls", "devices"].includes(name)) return;
    state.activeTab = name;
    for (const button of tabButtons) {
      const selected = button.dataset.tab === name;
      button.setAttribute("aria-selected", selected ? "true" : "false");
      button.tabIndex = selected ? 0 : -1;
      if (selected && opts.focus) button.focus();
      const panel = el("panel-" + button.dataset.tab);
      if (panel) panel.hidden = !selected;
    }
    if (opts.refresh !== false) refreshActiveTab();
  }

  function setupTabs() {
    for (const button of tabButtons) {
      button.addEventListener("click", () => activateTab(button.dataset.tab));
      button.addEventListener("keydown", (event) => {
        const index = tabButtons.indexOf(button);
        if (event.key === "ArrowDown" || event.key === "ArrowRight") {
          event.preventDefault();
          const next = tabButtons[(index + 1) % tabButtons.length];
          activateTab(next.dataset.tab, { focus: true });
        } else if (event.key === "ArrowUp" || event.key === "ArrowLeft") {
          event.preventDefault();
          const previous = tabButtons[(index - 1 + tabButtons.length) % tabButtons.length];
          activateTab(previous.dataset.tab, { focus: true });
        } else if (event.key === "Home") {
          event.preventDefault();
          activateTab(tabButtons[0].dataset.tab, { focus: true });
        } else if (event.key === "End") {
          event.preventDefault();
          activateTab(tabButtons[tabButtons.length - 1].dataset.tab, { focus: true });
        }
      });
    }
  }

  function refreshActiveTab() {
    if (state.activeTab === "messages") {
      loadThreads(true);
      if (state.conversation.key || state.conversation.draft) loadConversation(false);
    } else if (state.activeTab === "contacts") {
      loadContacts(true);
    } else if (state.activeTab === "calls") {
      loadCalls(true);
    } else if (state.activeTab === "devices") {
      loadRecordings();
    }
  }

  // ---- messages ---------------------------------------------------------

  function setConversationScrollMode(mode) {
    ui.conversationMessages.dataset.scrollMode = mode || "";
  }

  function renderThreadList() {
    const status = state.status;
    const threads = state.threads;
    const list = ui.threadList;
    list.replaceChildren();
    let message = "";
    let tone = "";
    const connected = Boolean(status && status.connection === "connected");
    if (status && status.initialized && !status.storageReady) {
      message = "Receiver storage is unavailable. Open Devices & Settings to retry.";
      tone = "error";
    } else if (!status || !status.initialized) {
      message = "Starting the receiver…";
    } else if (!connected) {
      message = status.paired
        ? "Disconnected. Connect to your Sender to sync messages."
        : "Not paired. Scan for and select an Android Sender in Devices & Settings.";
    } else if (threads.loading && !threads.items.length) {
      message = "Loading conversations…";
    } else if (threads.error) {
      message = threads.error;
      tone = "error";
    } else if (!threads.items.length) {
      message = threads.search.trim() ? "No conversations match your search." : "No messages yet.";
    }
    ui.threadStatus.dataset.tone = tone;
    setText(ui.threadStatus, message);
    ui.threadLoadMore.hidden = !threads.hasMore;
    if (!threads.items.length) {
      if (message && !threads.loading) list.append(emptyState(message));
      return;
    }
    const fragment = document.createDocumentFragment();
    const activeKey = state.conversation.key;
    for (const thread of threads.items) {
      const item = document.createElement("li");
      const button = document.createElement("button");
      button.type = "button";
      button.className = "thread-item";
      if (thread.key === activeKey) button.classList.add("is-active");
      if (thread.unreadCount > 0) button.classList.add("is-unread");
      button.setAttribute("aria-pressed", thread.key === activeKey ? "true" : "false");
      const main = document.createElement("span");
      main.className = "thread-main";
      const name = document.createElement("span");
      name.className = "thread-name";
      name.textContent = thread.name || thread.address || thread.key;
      const preview = document.createElement("span");
      preview.className = "thread-preview";
      preview.textContent = (thread.lastDirection === "out" ? "You: " : "") + (thread.lastMessagePreview || "");
      main.append(name, preview);
      const meta = document.createElement("span");
      meta.className = "thread-meta";
      const time = document.createElement("span");
      time.className = "thread-time";
      time.textContent = model.formatMessageTime(thread.lastDate, Date.now());
      meta.append(time);
      if (thread.unreadCount > 0) {
        const badge = document.createElement("span");
        badge.className = "badge";
        badge.textContent = thread.unreadCount > 99 ? "99+" : String(thread.unreadCount);
        meta.append(badge);
      }
      button.append(main, meta);
      button.addEventListener("click", () => openConversation(thread));
      item.append(button);
      fragment.append(item);
    }
    list.append(fragment);
  }

  async function loadThreads(reset) {
    if (!state.status || !state.status.storageReady) {
      state.threads = Object.assign({}, state.threads, { items: reset ? [] : state.threads.items, loading: false, error: null, hasMore: false });
      renderThreadList();
      return;
    }
    const token = ++counters.threads;
    const offset = reset ? 0 : state.threads.items.length;
    state.threads.loading = true;
    state.threads.error = null;
    if (reset) state.threads.items = [];
    renderThreadList();
    try {
      const page = await call("receiver_threads", {
        query: {
          search: state.threads.search.trim() || null,
          limit: 30,
          offset,
        },
      });
      if (token !== counters.threads) return;
      state.threads.items = reset ? page.items : state.threads.items.concat(page.items);
      state.threads.total = page.total;
      state.threads.hasMore = page.hasMore;
      state.threads.loading = false;
    } catch (error) {
      if (token !== counters.threads) return;
      state.threads.loading = false;
      state.threads.error = errorText(error);
    }
    renderThreadList();
  }

  function openConversation(thread) {
    const nextKey = thread.key || null;
    const changed = state.conversation.key !== nextKey || state.conversation.address !== (thread.address || "");
    state.conversation = {
      key: nextKey,
      address: thread.address || null,
      name: thread.name || null,
      items: [],
      total: 0,
      hasMore: false,
      loading: Boolean(nextKey),
      loadingOlder: false,
      error: null,
      draft: !nextKey,
    };
    if (changed) {
      ui.composeBody.value = "";
      setError(ui.composeError, "");
      updateComposeCounter();
    }
    if (thread.address) ui.composeAddress.value = thread.address;
    setConversationScrollMode("bottom");
    renderThreadList();
    renderConversation();
    if (state.activeTab !== "messages") activateTab("messages", { refresh: false, focus: false });
    if (nextKey) loadConversation(true);
    else renderComposerState();
  }

  function startDraftConversation(address, name) {
    state.conversation = {
      key: null,
      address: address || null,
      name: name || null,
      items: [],
      total: 0,
      hasMore: false,
      loading: false,
      loadingOlder: false,
      error: null,
      draft: true,
    };
    if (address) ui.composeAddress.value = address;
    renderConversation();
    renderThreadList();
    renderComposerState();
  }

  function renderConversation() {
    const conversation = state.conversation;
    const status = state.status;
    const hasConversation = conversation.key || conversation.draft || conversation.address;
    if (!hasConversation) {
      setText(ui.conversationTitle, "Select a conversation");
      setText(ui.conversationSubtitle, "Choose a thread to read or compose a message.");
      ui.markAllRead.hidden = true;
      ui.loadOlderMessages.hidden = true;
      ui.conversationMessages.replaceChildren();
      setText(ui.conversationStatus, "");
      return;
    }
    setText(ui.conversationTitle, conversation.name || conversation.address || "New conversation");
    setText(
      ui.conversationSubtitle,
      conversation.name && conversation.address
        ? conversation.address
        : conversation.key
          ? "Conversation"
          : "New message"
    );
    const list = ui.conversationMessages;
    const previousScrollHeight = list.scrollHeight;
    const previousScrollTop = list.scrollTop;
    const mode = list.dataset.scrollMode || "";
    list.replaceChildren();

    const items = conversation.items || [];
    const unreadIncoming = items.filter((message) => message.direction === "in" && message.unread);
    ui.markAllRead.hidden = !unreadIncoming.length;
    ui.loadOlderMessages.hidden = !conversation.hasMore;
    ui.loadOlderMessages.disabled = conversation.loadingOlder;

    let statusMessage = "";
    let tone = "";
    if (conversation.loading && !items.length) statusMessage = "Loading messages…";
    else if (conversation.error) {
      statusMessage = conversation.error;
      tone = "error";
    } else if (!items.length) {
      if (conversation.draft) statusMessage = "Write a message below to start this conversation.";
      else if (status && status.connection !== "connected") statusMessage = "Disconnected from the Sender.";
      else statusMessage = "No messages in this conversation yet.";
    }
    ui.conversationStatus.dataset.tone = tone;
    setText(ui.conversationStatus, statusMessage);

    if (!items.length) {
      if (!conversation.loading) list.append(emptyState(statusMessage || "No messages."));
    } else {
      const fragment = document.createDocumentFragment();
      const ordered = items.slice().reverse();
      for (const message of ordered) {
        fragment.append(renderMessageRow(message));
      }
      list.append(fragment);
    }

    if (mode === "bottom") {
      list.scrollTop = list.scrollHeight;
      setConversationScrollMode("");
    } else if (mode === "preserve") {
      list.scrollTop = previousScrollTop + (list.scrollHeight - previousScrollHeight);
      setConversationScrollMode("");
    }
  }

  function renderMessageRow(message) {
    const row = document.createElement("li");
    row.className = "message-row" + (message.direction === "out" ? " is-out" : "");
    if (message.unread) row.classList.add("is-unread");
    const bubble = document.createElement("div");
    bubble.className = "message-bubble";
    const body = document.createElement("div");
    body.className = "message-body";
    body.textContent = message.body || "";
    bubble.append(body);
    const meta = document.createElement("div");
    meta.className = "message-meta";
    const who = document.createElement("span");
    who.textContent = message.direction === "out" ? "You · Sent" : "Received";
    const when = document.createElement("span");
    when.textContent = model.formatMessageTime(message.date, Date.now());
    meta.append(who, when);
    if (message.pending) {
      const flag = document.createElement("span");
      flag.className = "message-flag";
      flag.textContent = "Pending";
      meta.append(flag);
    } else if (message.unread) {
      const flag = document.createElement("span");
      flag.className = "message-flag";
      flag.textContent = "Unread";
      meta.append(flag);
    }
    row.append(bubble, meta);

    const actions = document.createElement("div");
    actions.className = "message-actions";
    if (message.direction === "in") {
      const readButton = document.createElement("button");
      readButton.type = "button";
      readButton.className = "btn btn-small btn-tonal";
      readButton.textContent = message.unread ? "Mark read" : "Mark unread";
      readButton.addEventListener("click", async () => {
        readButton.disabled = true;
        try {
          await call("receiver_mark_read", { ids: [message.id], read: Boolean(message.unread) });
          await loadConversation(true);
          await loadThreads(true);
          await refreshStatus();
        } catch (error) {
          toast(errorText(error), "error");
          readButton.disabled = false;
        }
      });
      actions.append(readButton);
    }
    const caps = model.deriveCapabilities(state.status);
    if (caps.canDeleteSms) {
      const deleteButton = confirmButton("Delete", "Confirm delete?", "btn-danger", async () => {
        await call("receiver_delete_sms", { ids: [message.id] });
        toast("Message deleted.", "ok");
        await loadConversation(true);
        await loadThreads(true);
        await refreshStatus();
      });
      actions.append(deleteButton);
    }
    if (actions.childElementCount) row.append(actions);
    return row;
  }

  async function loadConversation(reset, older) {
    const conversation = state.conversation;
    if (!conversation.key) {
      conversation.loading = false;
      conversation.loadingOlder = false;
      renderConversation();
      return;
    }
    const token = ++counters.conversation;
    const isOlder = Boolean(older) && !reset;
    const offset = isOlder ? conversation.items.length : 0;
    if (isOlder) conversation.loadingOlder = true;
    else {
      conversation.loading = true;
      conversation.error = null;
    }
    if (!isOlder && reset) setConversationScrollMode("bottom");
    renderConversation();
    try {
      const page = await call("receiver_messages", {
        query: {
          conversation: conversation.key,
          limit: 50,
          offset,
        },
      });
      if (token !== counters.conversation) return;
      if (isOlder) {
        conversation.items = conversation.items.concat(page.items);
      } else {
        conversation.items = page.items;
      }
      conversation.total = page.total;
      conversation.hasMore = page.hasMore;
      conversation.loading = false;
      conversation.loadingOlder = false;
      if (isOlder) setConversationScrollMode("preserve");
      else setConversationScrollMode("bottom");
    } catch (error) {
      if (token !== counters.conversation) return;
      conversation.loading = false;
      conversation.loadingOlder = false;
      if (!isOlder) conversation.error = errorText(error);
      else toast(errorText(error), "error");
    }
    renderConversation();
  }

  async function markAllRead() {
    const ids = state.conversation.items
      .filter((message) => message.direction === "in" && message.unread)
      .map((message) => message.id);
    if (!ids.length) return;
    setBusy(ui.markAllRead, true, "Marking…");
    try {
      await call("receiver_mark_read", { ids, read: true });
      await loadConversation(true);
      await loadThreads(true);
      await refreshStatus();
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.markAllRead, false);
      renderConversation();
    }
  }

  function updateComposeCounter() {
    if (!model) return;
    const bytes = model.utf8ByteLength(ui.composeBody.value);
    setText(ui.composeCounter, bytes + " / 1,024 bytes");
  }

  function renderComposerState() {
    if (!model) return;
    const status = state.status;
    const caps = model.deriveCapabilities(status);
    populateSimSelect(ui.composeSim, ui.composeSimField, status, "sms", "composeSim");
    updateComposeCounter();
    let hint = "";
    if (!status || !status.initialized) hint = "Starting…";
    else if (!status.storageReady) hint = "Receiver storage unavailable.";
    else if (!caps.connected) hint = "Connect to your Sender to send SMS.";
    else if (!caps.canSendSms) hint = "The Sender has not enabled Send SMS.";
    setText(ui.composeCapability, hint);
    ui.composeSend.disabled = !caps.canSendSms || state.composeSending === true;
  }

  async function sendCompose(event) {
    event.preventDefault();
    const address = ui.composeAddress.value.trim();
    const body = ui.composeBody.value;
    const addressCheck = model.validateSmsAddress(address);
    if (!addressCheck.ok) {
      setError(ui.composeError, addressCheck.error);
      ui.composeAddress.focus();
      return;
    }
    const bodyCheck = model.validateSmsBody(body);
    if (!bodyCheck.ok) {
      setError(ui.composeError, bodyCheck.error);
      ui.composeBody.focus();
      return;
    }
    setError(ui.composeError, "");
    state.composeSending = true;
    renderComposerState();
    setBusy(ui.composeSend, true, "Sending…");
    const simValue = ui.composeSim.value;
    const sim = simValue === "" ? null : Number(simValue);
    try {
      await call("receiver_send_sms", { address, body, sim });
      ui.composeBody.value = "";
      updateComposeCounter();
      toast("Sending message…", "info");
      const currentKey = state.conversation.key;
      const sameThread =
        Boolean(currentKey) && model.samePhoneNumber(address, state.conversation.address || "");
      if (!sameThread) {
        startDraftConversation(address, contactNameFor(address));
      }
      await refreshStatus();
      await loadThreads(true);
      if (sameThread) await loadConversation(true);
      else {
        const match = state.threads.items.find((thread) => model.samePhoneNumber(thread.address, address));
        if (match) openConversation(match);
      }
    } catch (error) {
      setError(ui.composeError, errorText(error));
      toast(errorText(error), "error");
    } finally {
      state.composeSending = false;
      setBusy(ui.composeSend, false);
      renderComposerState();
    }
  }

  // ---- contacts ---------------------------------------------------------

  function renderContactsList() {
    const list = ui.contactList;
    list.replaceChildren();
    const contacts = state.contacts;
    const status = state.status;
    let message = "";
    let tone = "";
    if (!status || !status.initialized) message = "Starting the receiver…";
    else if (!status.storageReady) {
      message = "Receiver storage is unavailable.";
      tone = "error";
    } else if (status.connection !== "connected") {
      message = status.paired ? "Disconnected. Connect to sync contacts." : "Not paired yet.";
    } else if (contacts.loading && !contacts.items.length) message = "Loading contacts…";
    else if (contacts.error) {
      message = contacts.error;
      tone = "error";
    } else if (!contacts.items.length) {
      message = contacts.search.trim() ? "No contacts match your search." : "No contacts synced yet.";
    }
    ui.contactStatus.dataset.tone = tone;
    setText(ui.contactStatus, message);
    ui.contactLoadMore.hidden = !contacts.hasMore;
    if (!contacts.items.length) {
      if (message && !contacts.loading) list.append(emptyState(message));
      return;
    }
    const fragment = document.createDocumentFragment();
    for (const contact of contacts.items) {
      const item = document.createElement("li");
      item.className = "contact-card";
      const name = document.createElement("div");
      name.className = "contact-name";
      name.textContent = contact.name || "Unnamed contact";
      item.append(name);
      const numbers = (contact.numbers || []).slice(0, 10);
      for (const number of numbers) {
        const row = document.createElement("div");
        row.className = "contact-number-row";
        const label = document.createElement("span");
        label.className = "contact-number";
        label.textContent = number;
        const actions = document.createElement("span");
        actions.className = "contact-actions";
        const callButton = document.createElement("button");
        callButton.type = "button";
        callButton.className = "btn btn-small btn-tonal";
        callButton.textContent = "Call";
        callButton.addEventListener("click", () => {
          activateTab("calls");
          ui.dialerAddress.value = number;
          setError(ui.dialerError, "");
          ui.dialerAddress.focus();
        });
        const messageButton = document.createElement("button");
        messageButton.type = "button";
        messageButton.className = "btn btn-small btn-tonal";
        messageButton.textContent = "Message";
        messageButton.addEventListener("click", () => messageContact(number, contact.name));
        actions.append(callButton, messageButton);
        row.append(label, actions);
        item.append(row);
      }
      if ((contact.numbers || []).length > 10) {
        const more = document.createElement("span");
        more.className = "hint";
        more.textContent = "+" + (contact.numbers.length - 10) + " more numbers";
        item.append(more);
      }
      fragment.append(item);
    }
    list.append(fragment);
  }

  async function loadContacts(reset) {
    if (!state.status || !state.status.storageReady) {
      state.contacts = Object.assign({}, state.contacts, { items: reset ? [] : state.contacts.items, loading: false, error: null, hasMore: false });
      renderContactsList();
      return;
    }
    const token = ++counters.contacts;
    const offset = reset ? 0 : state.contacts.items.length;
    state.contacts.loading = true;
    state.contacts.error = null;
    if (reset) state.contacts.items = [];
    renderContactsList();
    try {
      const page = await call("receiver_contacts", {
        query: {
          search: state.contacts.search.trim() || null,
          limit: 100,
          offset,
        },
      });
      if (token !== counters.contacts) return;
      state.contacts.items = reset ? page.items : state.contacts.items.concat(page.items);
      state.contacts.total = page.total;
      state.contacts.hasMore = page.hasMore;
      state.contacts.loading = false;
    } catch (error) {
      if (token !== counters.contacts) return;
      state.contacts.loading = false;
      state.contacts.error = errorText(error);
    }
    renderContactsList();
  }

  async function messageContact(number, name) {
    activateTab("messages", { refresh: false });
    startDraftConversation(number, name);
    ui.composeAddress.value = number;
    setError(ui.composeError, "");
    renderComposerState();
    try {
      const page = await call("receiver_threads", {
        query: { search: number, limit: 10, offset: 0 },
      });
      if (state.activeTab !== "messages" || state.conversation.address !== number) return;
      const match = page.items.find(
        (thread) =>
          model.samePhoneNumber(thread.address, number) ||
          (thread.name && name && thread.name.toLowerCase() === name.toLowerCase())
      );
      if (match) openConversation(match);
      else ui.composeBody.focus();
    } catch (_) {
      ui.composeBody.focus();
    }
  }

  // ---- calls ------------------------------------------------------------

  function renderCallsList() {
    const list = ui.callList;
    list.replaceChildren();
    const calls = state.calls;
    const status = state.status;
    let message = "";
    let tone = "";
    if (!status || !status.initialized) message = "Starting the receiver…";
    else if (!status.storageReady) {
      message = "Receiver storage is unavailable.";
      tone = "error";
    } else if (status.connection !== "connected") {
      message = status.paired ? "Disconnected. Connect to sync call history." : "Not paired yet.";
    } else if (calls.loading && !calls.items.length) message = "Loading call history…";
    else if (calls.error) {
      message = calls.error;
      tone = "error";
    } else if (!calls.items.length) {
      message = calls.search.trim() ? "No calls match your search." : "No call history yet.";
    }
    ui.callStatus.dataset.tone = tone;
    setText(ui.callStatus, message);
    ui.callLoadMore.hidden = !calls.hasMore;
    if (!calls.items.length) {
      if (message && !calls.loading) list.append(emptyState(message));
      return;
    }
    const fragment = document.createDocumentFragment();
    for (const call of calls.items) {
      const item = document.createElement("li");
      item.className = "call-row";
      if (call.kind === "missed" || call.kind === "rejected" || call.kind === "blocked") {
        item.classList.add("is-missed");
      }
      const main = document.createElement("div");
      main.className = "call-main";
      const title = document.createElement("div");
      title.className = "call-title";
      title.textContent = contactNameFor(call.address) || call.address || "Unknown number";
      const meta = document.createElement("div");
      meta.className = "call-meta";
      const kind = document.createElement("span");
      kind.textContent = model.formatCallKind(call.kind);
      const when = document.createElement("span");
      when.textContent = model.formatDateTime(call.date);
      meta.append(kind, when);
      if (typeof call.duration === "number") {
        const duration = document.createElement("span");
        duration.textContent = model.formatCallDuration(call.duration);
        meta.append(duration);
      }
      const stateLabel = document.createElement("span");
      stateLabel.textContent = model.formatCallState(call.state);
      meta.append(stateLabel);
      main.append(title, meta);
      const side = document.createElement("div");
      side.className = "call-side";
      const callBack = document.createElement("button");
      callBack.type = "button";
      callBack.className = "btn btn-small btn-tonal";
      callBack.textContent = "Call back";
      callBack.disabled = !call.address;
      callBack.addEventListener("click", () => {
        ui.dialerAddress.value = call.address || "";
        setError(ui.dialerError, "");
        ui.dialerAddress.focus();
      });
      side.append(callBack);
      item.append(main, side);
      fragment.append(item);
    }
    list.append(fragment);
  }

  async function loadCalls(reset) {
    if (!state.status || !state.status.storageReady) {
      state.calls = Object.assign({}, state.calls, { items: reset ? [] : state.calls.items, loading: false, error: null, hasMore: false });
      renderCallsList();
      return;
    }
    const token = ++counters.calls;
    const offset = reset ? 0 : state.calls.items.length;
    state.calls.loading = true;
    state.calls.error = null;
    if (reset) state.calls.items = [];
    renderCallsList();
    try {
      const page = await call("receiver_calls", {
        query: {
          search: state.calls.search.trim() || null,
          limit: 50,
          offset,
        },
      });
      if (token !== counters.calls) return;
      state.calls.items = reset ? page.items : state.calls.items.concat(page.items);
      state.calls.total = page.total;
      state.calls.hasMore = page.hasMore;
      state.calls.loading = false;
    } catch (error) {
      if (token !== counters.calls) return;
      state.calls.loading = false;
      state.calls.error = errorText(error);
    }
    renderCallsList();
  }

  function renderDialerState() {
    if (!model) return;
    const status = state.status;
    const caps = model.deriveCapabilities(status);
    populateSimSelect(ui.dialerSim, ui.dialerSimField, status, "call", "dialerSim");
    let hint = "";
    if (!status || !status.initialized) hint = "Starting…";
    else if (!status.storageReady) hint = "Receiver storage unavailable.";
    else if (!caps.connected) hint = "Connect to your Sender to dial.";
    else if (!caps.canDial) hint = "The Sender has not enabled Dial from receivers.";
    else if (model.callSimRequired(status)) hint = "Choose a SIM line before dialing. Requires Sender status and SIM routes.";
    else hint = "Dialing places the call on the Sender phone. Desktop call audio is not available yet.";
    setText(ui.dialerHint, hint);
    ui.dialerSubmit.disabled = !caps.canDial || state.dialerSending === true;
  }

  async function submitDialer(event) {
    event.preventDefault();
    const address = ui.dialerAddress.value.trim();
    const check = model.validateDialAddress(address);
    if (!check.ok) {
      setError(ui.dialerError, check.error);
      ui.dialerAddress.focus();
      return;
    }
    const status = state.status;
    const caps = model.deriveCapabilities(status);
    if (!caps.canDial) {
      setError(ui.dialerError, "Call control is not available for this Sender.");
      return;
    }
    const simValue = ui.dialerSim.value;
    if (model.callSimRequired(status) && simValue === "") {
      setError(ui.dialerError, "Choose a SIM line for calls.");
      ui.dialerSim.focus();
      return;
    }
    setError(ui.dialerError, "");
    state.dialerSending = true;
    state.lastDialedAddress = address;
    renderDialerState();
    setBusy(ui.dialerSubmit, true, "Calling…");
    try {
      await call("receiver_dial", {
        address,
        sim: simValue === "" ? null : Number(simValue),
      });
      toast("Dialing on the Sender…", "info");
      await refreshStatus();
    } catch (error) {
      setError(ui.dialerError, errorText(error));
      toast(errorText(error), "error");
    } finally {
      state.dialerSending = false;
      setBusy(ui.dialerSubmit, false);
      renderDialerState();
    }
  }

  function renderCallPanel() {
    if (!model) return;
    const status = state.status;
    if (!status) {
      ui.callPanel.hidden = true;
      return;
    }
    const active = status.activeCall || (status.managedCalls && status.managedCalls.length ? status.managedCalls[0] : null);
    const pending = status.pendingCall || null;
    if (!active && !pending) {
      ui.callPanel.hidden = true;
      setError(ui.declineSmsError, "");
      ui.declineSmsForm.hidden = true;
      ui.dtmfPad.hidden = true;
      return;
    }
    ui.callPanel.hidden = false;
    const call = active;
    const callId = call ? call.id : pending ? pending.id : null;
    if (callId !== state.lastCallId) {
      state.lastCallId = callId;
      ui.declineSmsInput.value = "";
      setError(ui.declineSmsError, "");
    }
    const address = call ? call.address : state.lastDialedAddress || "";
    const name = call ? contactNameFor(address) : null;
    setText(ui.callTitle, name || address || "Call");
    setText(ui.callAddress, name && address ? address : call ? model.formatCallKind(call.kind) : "Pending request");
    const stateKey = call ? call.state : pending && pending.command === "call_dial" ? "dialing" : "active";
    setText(ui.callStateChip, model.formatCallState(stateKey));
    ui.callStateChip.dataset.tone =
      stateKey === "ringing" ? "warn" : stateKey === "active" || stateKey === "dialing" ? "ok" : "idle";
    ui.callPulse.dataset.tone = stateKey === "ringing" ? "warn" : stateKey === "active" ? "ok" : "idle";

    if (status.callError && (!call || status.callError.callId === call.id)) {
      setError(ui.callError, status.callError.message || "Call action failed.");
    } else {
      setError(ui.callError, "");
    }
    if (status.callRecovery) {
      ui.callRecovery.hidden = false;
      setText(
        ui.callRecovery,
        status.callRecovery.ending
          ? "Confirming the call ended after reconnecting…"
          : "Restoring call control after reconnect…"
      );
    } else {
      ui.callRecovery.hidden = true;
    }

    const caps = model.callCapabilities(call, status);
    const actions = ui.callActions;
    actions.replaceChildren();
    const addAction = (label, className, handler) => {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "btn btn-small " + (className || "btn-tonal");
      button.textContent = label;
      button.addEventListener("click", async () => {
        button.disabled = true;
        try {
          await handler();
        } catch (error) {
          toast(errorText(error), "error");
        } finally {
          if (button.isConnected) button.disabled = false;
        }
      });
      actions.append(button);
      return button;
    };

    if (call) {
      if (caps.canAnswer) {
        addAction("Answer", "btn-filled", async () => {
          await call("receiver_answer_call", { callId: call.id });
          toast("Answering call…", "info");
          await refreshStatus();
          if (state.activeTab === "calls") loadCalls(true);
        });
      }
      if (caps.canEnd) {
        addAction(caps.endLabel, "btn-danger", async () => {
          await call("receiver_end_call", { callId: call.id });
          toast(caps.isRinging ? "Declining call…" : "Ending call…", "info");
          await refreshStatus();
          if (state.activeTab === "calls") loadCalls(true);
        });
      }
      if (caps.canHold) {
        addAction("Hold", "btn-tonal", async () => {
          await call("receiver_call_control", { callId: call.id, action: "hold" });
          toast("Call held.", "info");
          await refreshStatus();
        });
      }
      if (caps.canResume) {
        addAction("Resume", "btn-tonal", async () => {
          await call("receiver_call_control", { callId: call.id, action: "resume" });
          toast("Resuming call…", "info");
          await refreshStatus();
        });
      }
      if (caps.canTake) {
        addAction("Take control", "btn-tonal", async () => {
          await call("receiver_call_control", { callId: call.id, action: "take" });
          toast("Taking call control…", "info");
          await refreshStatus();
        });
      }
      if (caps.canHold || caps.canResume || caps.canTake) {
        // Buttons already appended.
      }
    } else if (pending && pending.command === "call_dial") {
      addAction("Cancel dial", "btn-danger", async () => {
        await call("receiver_end_call", { callId: pending.id });
        toast("Cancelling call…", "info");
        await refreshStatus();
      });
    }

    const showDeclineSms = Boolean(call && caps.canDeclineSms);
    ui.declineSmsForm.hidden = !showDeclineSms;
    if (!showDeclineSms) setError(ui.declineSmsError, "");
    ui.dtmfPad.hidden = !(call && caps.canDtmf);

    const others = (status.managedCalls || []).filter((item) => !call || item.id !== call.id);
    ui.callOtherWrap.hidden = !others.length;
    ui.callOtherList.replaceChildren();
    if (others.length) {
      for (const other of others) {
        const row = document.createElement("li");
        row.className = "call-row";
        const main = document.createElement("div");
        main.className = "call-main";
        const title = document.createElement("div");
        title.className = "call-title";
        title.textContent = contactNameFor(other.address) || other.address || "Call";
        const meta = document.createElement("div");
        meta.className = "call-meta";
        meta.textContent = model.formatCallState(other.state);
        main.append(title, meta);
        row.append(main);
        ui.callOtherList.append(row);
      }
    }
  }

  async function submitDeclineSms(event) {
    event.preventDefault();
    const call = state.status && state.status.activeCall;
    if (!call) {
      setError(ui.declineSmsError, "This call is no longer ringing.");
      return;
    }
    const body = ui.declineSmsInput.value;
    const check = model.validateSmsBody(body);
    if (!check.ok) {
      setError(ui.declineSmsError, check.error);
      ui.declineSmsInput.focus();
      return;
    }
    setError(ui.declineSmsError, "");
    const button = ui.declineSmsForm.querySelector('button[type="submit"]');
    setBusy(button, true, "Sending…");
    try {
      await call("receiver_decline_sms", { callId: call.id, body });
      ui.declineSmsInput.value = "";
      toast("Reply sent; declining call.", "info");
      await refreshStatus();
    } catch (error) {
      setError(ui.declineSmsError, errorText(error));
      toast(errorText(error), "error");
    } finally {
      setBusy(button, false);
    }
  }

  async function sendDtmfDigit(digit) {
    const call = state.status && state.status.activeCall;
    if (!call) return;
    const check = model.validateDtmf(digit);
    if (!check.ok) {
      toast(check.error, "error");
      return;
    }
    try {
      await call("receiver_send_dtmf", { callId: call.id, digit });
      const feedback = el("dtmf-feedback");
      if (feedback) {
        setText(feedback, "Sent " + digit);
        window.clearTimeout(feedback._timer);
        feedback._timer = window.setTimeout(() => setText(feedback, ""), 1800);
      }
    } catch (error) {
      toast(errorText(error), "error");
    }
  }

  function setupDtmfPad() {
    const digits = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"];
    ui.dtmfGrid.replaceChildren();
    for (const digit of digits) {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "btn btn-tonal";
      button.textContent = digit;
      button.setAttribute("aria-label", "Send DTMF " + digit);
      button.addEventListener("click", () => sendDtmfDigit(digit));
      ui.dtmfGrid.append(button);
    }
    const feedback = document.createElement("p");
    feedback.id = "dtmf-feedback";
    feedback.className = "hint";
    feedback.setAttribute("role", "status");
    feedback.setAttribute("aria-live", "polite");
    ui.dtmfPad.append(feedback);
  }

  // ---- devices / settings ----------------------------------------------

  function renderDevicesPanel() {
    if (!model) return;
    const status = state.status;
    renderScan();
    renderSavedPairings();
    if (!status) return;
    const info = model.connectionInfo(status);
    setText(ui.connectionState, info.label);
    setText(ui.pairedState, status.pairingPending ? "Pairing pending" : status.paired ? "Paired" : "Not paired");
    const selected = status.selectedDevice;
    setText(
      ui.selectedDeviceState,
      selected
        ? (selected.name || "Unnamed Sender") + (selected.address ? " · " + selected.address : "")
        : "None selected"
    );
    setText(ui.activePeerState, status.activePeerId || "None");
    setText(ui.lastSyncState, status.lastSyncedAt ? model.formatDateTime(status.lastSyncedAt) : "Never");
    setText(ui.deviceMessage, info.detail);
    ui.deviceMessage.dataset.tone =
      info.tone === "error" ? "error" : info.tone === "warn" ? "warn" : info.tone === "ok" ? "ok" : "";
    ui.deviceConnect.disabled = !info.canConnect;
    ui.deviceDisconnect.disabled = !info.canDisconnect;
    ui.deviceForget.disabled = !info.canForget;
    setText(ui.deviceConnect, status.pairingPending ? "Finish pairing" : "Connect");

    const sender = status.senderStatus;
    setText(ui.batteryState, sender && typeof sender.battery === "number" ? sender.battery + "%" : "—");
    const networkBits = [];
    if (sender) {
      if (sender.internet !== null && sender.internet !== undefined) networkBits.push("Internet: " + (sender.internet ? "yes" : "no"));
      if (sender.hotspot !== null && sender.hotspot !== undefined) networkBits.push("Hotspot: " + (sender.hotspot ? "on" : "off"));
      if (sender.mobileData !== null && sender.mobileData !== undefined) networkBits.push("Mobile data: " + (sender.mobileData ? "on" : "off"));
      if (sender.wifi !== null && sender.wifi !== undefined) networkBits.push("Wi-Fi: " + (sender.wifi ? "on" : "off"));
    }
    setText(ui.networkState, networkBits.length ? networkBits.join(" · ") : "—");
    setText(
      ui.signalState,
      sender && typeof sender.cellularSignal === "number" ? sender.cellularSignal + " / 4" : "—"
    );
    const simLines = model.simLinesFor(status, "sms");
    setText(ui.simState, simLines.length ? simLines.map(model.formatSimLabel).join(", ") : "—");

    const caps = model.deriveCapabilities(status);
    ui.capabilityChips.replaceChildren();
    const chip = (label, tone) => {
      const span = document.createElement("span");
      span.className = "chip";
      span.dataset.tone = tone || "idle";
      span.textContent = label;
      ui.capabilityChips.append(span);
    };
    if (!caps.hasCapabilities) {
      chip("Waiting for capabilities", "idle");
    } else {
      chip("Send SMS: " + (caps.canSendSms ? "yes" : "no"), caps.canSendSms ? "ok" : "idle");
      chip("Delete SMS: " + (caps.canDeleteSms ? "yes" : "no"), caps.canDeleteSms ? "ok" : "idle");
      chip("Dial: " + (caps.canDial ? "yes" : "no"), caps.canDial ? "ok" : "idle");
      chip("Call control: " + (caps.canCallControl ? "yes" : "no"), caps.canCallControl ? "ok" : "idle");
      chip("Recordings: " + (caps.canRecordings ? "yes" : "no"), caps.canRecordings ? "ok" : "idle");
      chip("Desktop call audio: no", "warn");
    }
    setText(
      ui.senderStatusHint,
      !caps.hasCapabilities
        ? caps.connected
          ? "Waiting for the Sender to send its capabilities…"
          : "Connect to the Sender to load capabilities."
        : caps.senderAdvertisesAudio
          ? "The Sender advertises call audio, but this desktop receiver does not implement call media yet."
          : "Call audio media is not implemented on desktop."
    );

    renderComposerState();
    renderDialerState();
    renderRecordings();
  }

  function renderScan() {
    const scan = state.scan || { scanning: false, error: null, devices: [] };
    ui.scanStart.disabled = Boolean(scan.scanning);
    ui.scanStop.disabled = !scan.scanning;
    let text = "Not scanning.";
    if (scan.scanning) text = "Scanning for EZcall Senders…";
    else if (scan.error) text = scan.error;
    else if (scan.devices && scan.devices.length) text = scan.devices.length + " Sender device(s) found.";
    if (scan.error && scan.scanning) text = scan.error;
    setText(ui.scanState, text);
    ui.scanList.replaceChildren();
    if (!scan.devices || !scan.devices.length) {
      if (scan.scanning) ui.scanList.append(emptyState("Searching nearby Bluetooth LE devices…"));
      return;
    }
    const fragment = document.createDocumentFragment();
    const selectedPeer = state.status && state.status.selectedDevice ? state.status.selectedDevice.peerId : null;
    for (const device of scan.devices.slice(0, 50)) {
      const item = document.createElement("li");
      item.className = "device-row";
      const selected = Boolean(device.selected || (selectedPeer && device.peerId === selectedPeer));
      if (selected) item.classList.add("is-selected");
      const info = document.createElement("div");
      info.className = "device-info";
      const name = document.createElement("span");
      name.className = "device-name";
      name.textContent = device.name || "Unnamed Sender";
      const address = document.createElement("span");
      address.className = "device-address";
      address.textContent = [device.address, device.id].filter(Boolean).join(" · ");
      info.append(name, address);
      const button = document.createElement("button");
      button.type = "button";
      button.className = "btn btn-small " + (selected ? "btn-tonal" : "btn-filled");
      button.textContent = selected ? "Selected" : "Select";
      button.disabled = selected;
      button.addEventListener("click", async () => {
        button.disabled = true;
        setError(ui.pairError, "");
        try {
          const status = await call("receiver_select_device", {
            device: {
              id: device.id,
              address: device.address,
              name: device.name || null,
            },
          });
          setStatus(status);
          toast("Selected " + (device.name || device.address || "Sender") + ".", "info");
        } catch (error) {
          toast(errorText(error), "error");
          button.disabled = false;
        }
      });
      item.append(info, button);
      fragment.append(item);
    }
    ui.scanList.append(fragment);
  }

  function renderSavedPairings() {
    const status = state.status;
    const devices = (status && status.pairedDevices) || [];
    ui.savedList.replaceChildren();
    ui.savedEmpty.hidden = devices.length > 0;
    if (!devices.length) return;
    const fragment = document.createDocumentFragment();
    for (const device of devices) {
      const item = document.createElement("li");
      item.className = "saved-row";
      const info = document.createElement("div");
      const peer = document.createElement("div");
      peer.className = "saved-peer";
      peer.textContent = device.peerId;
      const meta = document.createElement("div");
      meta.className = "saved-meta";
      meta.textContent = "Paired " + model.formatDateTime(device.createdAtMs);
      info.append(peer, meta);
      const chips = document.createElement("div");
      chips.className = "chip-row";
      if (status && status.activePeerId === device.peerId) {
        const chip = document.createElement("span");
        chip.className = "chip";
        chip.dataset.tone = "ok";
        chip.textContent = "Active";
        chips.append(chip);
      }
      item.append(info, chips);
      fragment.append(item);
    }
    ui.savedList.append(fragment);
  }

  async function startScan() {
    setBusy(ui.scanStart, true, "Scanning…");
    try {
      const scan = await call("receiver_scan_start", { timeoutSeconds: 8 });
      state.scan = scan;
      renderScan();
      toast("Scanning for Sender devices…", "info");
      await refreshStatus();
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.scanStart, false);
      renderScan();
    }
  }

  async function stopScan() {
    setBusy(ui.scanStop, true, "Stopping…");
    try {
      const scan = await call("receiver_scan_stop");
      state.scan = scan;
      renderScan();
      toast("Scan stopped.", "info");
      await refreshStatus();
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.scanStop, false);
      renderScan();
    }
  }

  async function submitPair(event) {
    event.preventDefault();
    const parsed = model.parsePairingPayload(ui.pairPayload.value);
    if (!parsed.ok) {
      setError(ui.pairError, parsed.error);
      ui.pairPayload.focus();
      return;
    }
    if (!state.status || !state.status.selectedDevice) {
      setError(ui.pairError, "Scan for and select an Android Sender first.");
      return;
    }
    if (!state.status.storageReady) {
      setError(ui.pairError, state.status.storageError || "The encrypted receiver vault is not ready.");
      return;
    }
    setError(ui.pairError, "");
    setBusy(ui.pairSubmit, true, "Pairing…");
    try {
      const status = await call("receiver_pair", { payload: parsed.payload });
      ui.pairPayload.value = "";
      setStatus(status);
      toast("Pairing started. Keep the Sender nearby to finish the handshake.", "info");
      await refreshStatus();
    } catch (error) {
      setError(ui.pairError, errorText(error));
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.pairSubmit, false);
    }
  }

  async function connectDevice() {
    setBusy(ui.deviceConnect, true, "Connecting…");
    try {
      const status = await call("receiver_connect");
      setStatus(status);
      toast("Connecting to the Sender…", "info");
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.deviceConnect, false);
      renderDevicesPanel();
    }
  }

  async function disconnectDevice() {
    setBusy(ui.deviceDisconnect, true, "Disconnecting…");
    try {
      const status = await call("receiver_disconnect");
      setStatus(status);
      toast("Disconnected.", "info");
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.deviceDisconnect, false);
      renderDevicesPanel();
    }
  }

  async function forgetDevice() {
    setBusy(ui.deviceForget, true, "Forgetting…");
    try {
      const status = await call("receiver_forget");
      setStatus(status);
      toast("Device pairing and synced data were cleared.", "ok");
      state.scan = { scanning: false, error: null, devices: [] };
      renderDevicesPanel();
      if (state.activeTab === "messages") {
        state.conversation = { key: null, address: null, name: null, items: [], total: 0, hasMore: false, loading: false, loadingOlder: false, error: null, draft: false };
        state.threads.items = [];
      } else if (state.activeTab === "contacts") {
        state.contacts.items = [];
      } else if (state.activeTab === "calls") {
        state.calls.items = [];
      }
      renderStatus();
      refreshActiveTab();
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.deviceForget, false);
      renderDevicesPanel();
    }
  }

  function renderRecordings() {
    if (!model) return;
    const status = state.status;
    const rec = state.recordings;
    if (status) {
      rec.supported = Boolean(status.recordingsSupported);
      rec.loading = Boolean(status.recordingsLoading);
      rec.error = status.recordingsError || null;
      rec.downloadId = status.recordingDownloadId || null;
      rec.downloadError = status.recordingDownloadError || null;
    }
    const caps = model.deriveCapabilities(status);
    ui.recordingsRefresh.disabled = !caps.canRecordings || rec.loading || rec.listLoading;
    let message = "";
    let tone = "";
    if (!status || !status.initialized || !status.storageReady) message = "Connect to the Sender to load recordings.";
    else if (!caps.connected) message = "Connect to the Sender to load recordings.";
    else if (!rec.supported) message = "The Sender has not enabled recordings.";
    else if (rec.listLoading) message = "Loading recordings…";
    else if (rec.loading) message = "Requesting recordings from the Sender…";
    else if (rec.error) {
      message = rec.error;
      tone = "error";
    } else if (rec.downloadError) {
      message = rec.downloadError;
      tone = "error";
    } else if (rec.loaded && !rec.items.length) message = "No recordings on the Sender.";
    else if (!rec.loaded) message = "Press Load recordings to list recordings stored on the Sender.";
    ui.recordingsStatus.dataset.tone = tone;
    setText(ui.recordingsStatus, message);
    ui.recordingsList.replaceChildren();
    if (!rec.items.length) return;
    const fragment = document.createDocumentFragment();
    for (const recording of rec.items) {
      const item = document.createElement("li");
      item.className = "recording-row";
      const main = document.createElement("div");
      main.className = "recording-main";
      const title = document.createElement("div");
      title.className = "recording-title";
      title.textContent = recording.name || recording.number || "Unknown caller";
      const meta = document.createElement("div");
      meta.className = "recording-meta";
      const when = document.createElement("span");
      when.textContent = model.formatDateTime(recording.startedAt);
      const duration = document.createElement("span");
      duration.textContent = model.formatRecordingDuration(recording.durationMs);
      const size = document.createElement("span");
      size.textContent = model.formatBytes(recording.bytes);
      const stateChip = document.createElement("span");
      const downloading = rec.downloadId === recording.recording;
      stateChip.className = "chip";
      stateChip.dataset.tone = recording.downloaded ? "ok" : downloading ? "warn" : "idle";
      stateChip.textContent = recording.downloaded ? "Downloaded" : downloading ? "Downloading…" : "On Sender";
      meta.append(when, duration, size, stateChip);
      main.append(title, meta);
      const actions = document.createElement("div");
      actions.className = "recording-actions";
      if (!recording.downloaded) {
        const downloadButton = document.createElement("button");
        downloadButton.type = "button";
        downloadButton.className = "btn btn-small btn-filled";
        downloadButton.textContent = downloading ? "Downloading…" : "Download";
        downloadButton.disabled = downloading || Boolean(rec.downloadId) || !caps.canRecordings;
        downloadButton.addEventListener("click", async () => {
          downloadButton.disabled = true;
          try {
            await call("receiver_fetch_recording", { recordingId: recording.recording });
            toast("Downloading recording over the local network…", "info");
            await refreshStatus();
          } catch (error) {
            toast(errorText(error), "error");
            downloadButton.disabled = false;
          }
        });
        actions.append(downloadButton);
      } else {
        const playing = state.playingRecording === recording.recording;
        const playButton = document.createElement("button");
        playButton.type = "button";
        playButton.className = "btn btn-small btn-tonal";
        playButton.textContent = playing ? "Stop" : "Play";
        playButton.addEventListener("click", () => playRecording(recording));
        const saveButton = document.createElement("button");
        saveButton.type = "button";
        saveButton.className = "btn btn-small btn-tonal";
        saveButton.textContent = "Save copy";
        saveButton.addEventListener("click", () => saveRecording(recording));
        actions.append(playButton, saveButton);
      }
      item.append(main, actions);
      fragment.append(item);
    }
    ui.recordingsList.append(fragment);
  }

  async function loadRecordings() {
    if (!state.status || !state.status.storageReady) {
      renderRecordings();
      return;
    }
    const token = ++counters.recordings;
    state.recordings.listLoading = true;
    renderRecordings();
    try {
      const result = await call("receiver_recordings");
      if (token !== counters.recordings) return;
      state.recordings.items = result.items || [];
      state.recordings.supported = Boolean(result.supported);
      state.recordings.loading = Boolean(result.loading);
      state.recordings.error = result.error || null;
      state.recordings.downloadId = result.downloadId || null;
      state.recordings.downloadError = result.downloadError || null;
      state.recordings.loaded = true;
      state.recordings.listLoading = false;
    } catch (error) {
      if (token !== counters.recordings) return;
      state.recordings.listLoading = false;
      state.recordings.error = errorText(error);
      state.recordings.loaded = true;
    }
    renderRecordings();
  }

  async function requestRecordings() {
    setBusy(ui.recordingsRefresh, true, "Requesting…");
    try {
      await call("receiver_request_recordings");
      toast("Requesting recording list from the Sender…", "info");
      await refreshStatus();
    } catch (error) {
      toast(errorText(error), "error");
    } finally {
      setBusy(ui.recordingsRefresh, false);
      renderRecordings();
    }
  }

  function audioBufferFrom(result) {
    if (result instanceof ArrayBuffer) return result;
    if (ArrayBuffer.isView(result)) {
      return result.buffer.slice(result.byteOffset, result.byteOffset + result.byteLength);
    }
    if (Array.isArray(result)) return new Uint8Array(result).buffer;
    throw new Error("Unexpected recording byte format.");
  }

  function stopRecordingPlayback() {
    state.playbackToken += 1;
    if (state.audioSource) {
      try {
        state.audioSource.stop();
      } catch (_) {
        // Source may already have ended.
      }
      try {
        state.audioSource.disconnect();
      } catch (_) {
        // Ignore disconnect errors.
      }
      state.audioSource = null;
    }
    state.playingRecording = null;
  }

  async function playRecording(recording) {
    const id = recording.recording;
    if (state.playingRecording === id) {
      stopRecordingPlayback();
      renderRecordings();
      return;
    }
    stopRecordingPlayback();
    const token = state.playbackToken;
    renderRecordings();
    try {
      const result = await call("receiver_read_recording", { recordingId: id });
      if (token !== state.playbackToken) return;
      const buffer = audioBufferFrom(result);
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (!AudioCtx) throw new Error("Audio playback is not supported by this webview.");
      if (!state.audioContext) state.audioContext = new AudioCtx();
      if (state.audioContext.state === "suspended") await state.audioContext.resume();
      if (token !== state.playbackToken) return;
      const decoded = await state.audioContext.decodeAudioData(buffer.slice(0));
      if (token !== state.playbackToken) return;
      const source = state.audioContext.createBufferSource();
      source.buffer = decoded;
      source.connect(state.audioContext.destination);
      source.onended = () => {
        if (token === state.playbackToken && state.playingRecording === id) {
          state.playingRecording = null;
          state.audioSource = null;
          renderRecordings();
        }
      };
      source.start();
      state.audioSource = source;
      state.playingRecording = id;
      toast("Playing recording.", "info");
    } catch (error) {
      if (token === state.playbackToken) {
        stopRecordingPlayback();
        toast("Could not play recording: " + errorText(error), "error");
      }
    }
    renderRecordings();
  }

  async function saveRecording(recording) {
    try {
      const result = await call("receiver_read_recording", { recordingId: recording.recording });
      const buffer = audioBufferFrom(result);
      const blob = new Blob([buffer], { type: "audio/ogg" });
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement("a");
      anchor.href = url;
      anchor.download = "ezcall-recording-" + recording.recording + ".ogg";
      document.body.append(anchor);
      anchor.click();
      anchor.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 30000);
      toast("Saved a decrypted copy of the recording.", "ok");
    } catch (error) {
      toast("Could not save recording: " + errorText(error), "error");
    }
  }

  // ---- refresh / events ------------------------------------------------

  async function refreshStatus(options) {
    const opts = options || {};
    try {
      const status = await call("receiver_snapshot");
      setStatus(status);
    } catch (error) {
      if (opts.notifyError) toast(errorText(error), "error");
    }
  }

  let refreshTimer = null;
  let pendingTabRefresh = false;

  function scheduleRefresh(delay, refreshTab) {
    pendingTabRefresh = pendingTabRefresh || Boolean(refreshTab);
    if (refreshTimer) return;
    refreshTimer = window.setTimeout(async () => {
      refreshTimer = null;
      const doTab = pendingTabRefresh;
      pendingTabRefresh = false;
      await refreshStatus();
      if (doTab) {
        if (state.activeTab === "messages") {
          await loadThreads(true);
          if (state.conversation.key || state.conversation.draft) await loadConversation(true);
        } else if (state.activeTab === "contacts") {
          await loadContacts(true);
        } else if (state.activeTab === "calls") {
          await loadCalls(true);
        } else if (state.activeTab === "devices") {
          await loadRecordings();
        }
      } else if (state.activeTab === "devices" && state.recordings.loading) {
        await loadRecordings();
      }
    }, delay || 180);
  }

  const tabRefreshKinds = new Set([
    "data_changed",
    "sms_received",
    "sms_send_pending",
    "sms_send_status",
    "sms_result",
    "sms_read_issue",
    "sms_delete_result",
    "call_updated",
    "call_action_completed",
    "call_error",
    "call_resumed",
    "recordings",
    "recordings_error",
    "recordings_loading",
    "recording_downloaded",
    "recording_download_error",
    "capabilities",
    "pairing_forgotten",
    "unpaired",
    "connected",
    "disconnected",
  ]);

  function handleReceiverEvent(payload) {
    const kind = payload && payload.kind ? payload.kind : "";
    const message = payload && payload.message ? payload.message : "";
    if (kind === "sms_received") {
      toast("New message received.", "info");
    } else if (kind === "sms_result") {
      if (payload.ok === true) toast("Message sent.", "ok");
      else if (payload.state === "unconfirmed") toast(message || "Message delivery could not be confirmed.", "warn");
      else toast(message || "Message was not sent.", "error");
    } else if (kind === "sms_delete_result" && payload.ok === false) {
      toast("Some messages could not be deleted.", "warn");
    } else if (kind === "sms_read_issue") {
      toast(message || "Some read changes were not confirmed.", "warn");
    } else if (kind === "connected") {
      toast("Connected to the Sender. Syncing…", "ok");
    } else if (kind === "pairing_updated") {
      toast("Pairing secured and saved.", "ok");
    } else if (kind === "handshake_failed") {
      toast(message || "Pairing handshake failed.", "error");
    } else if (kind === "disconnected" && message && message !== "Disconnected.") {
      toast(message, "warn");
    } else if (kind === "unpaired") {
      toast(message || "The Sender removed this pairing.", "warn");
    } else if (kind === "pairing_forgotten") {
      toast(message || "Pairing and synced data were cleared.", "ok");
    } else if (kind === "call_updated") {
      if (payload.call && payload.call.state === "ringing" && payload.call.address) {
        toast("Incoming call from " + payload.call.address, "warn");
      }
    } else if (
      kind === "call_error" ||
      kind === "sync_failed" ||
      kind === "storage_error" ||
      kind === "recordings_error" ||
      kind === "recording_download_error" ||
      kind === "protocol_notice"
    ) {
      toast(message || "Receiver reported a problem.", "error");
    } else if (kind === "recording_downloaded") {
      toast("Recording downloaded and stored encrypted.", "ok");
    } else if (kind === "status_changed" && message) {
      const lower = message.toLowerCase();
      if (lower.includes("failed") || lower.includes("error") || lower.includes("cancel")) {
        toast(message, "warn");
      }
    }
    const touchesTab = tabRefreshKinds.has(kind);
    if (kind === "recordings" || kind === "recordings_error" || kind === "recordings_loading") {
      scheduleRefresh(120, state.activeTab === "devices");
      return;
    }
    scheduleRefresh(180, touchesTab);
  }

  async function pollStatus() {
    try {
      const status = await call("receiver_status");
      if (status) setStatus(status);
    } catch (_) {
      // The service may be starting or shutting down; manual retry remains.
    }
  }

  // ---- binding ---------------------------------------------------------

  function setupSearch(input, onSearch) {
    let timer = null;
    input.addEventListener("input", () => {
      window.clearTimeout(timer);
      timer = window.setTimeout(onSearch, 260);
    });
  }

  function bindEvents() {
    setupTabs();
    el("thread-search-form").addEventListener("submit", (event) => {
      event.preventDefault();
      state.threads.search = ui.threadSearch.value;
      loadThreads(true);
    });
    setupSearch(ui.threadSearch, () => {
      state.threads.search = ui.threadSearch.value;
      loadThreads(true);
    });
    ui.threadLoadMore.addEventListener("click", () => loadThreads(false));
    ui.markAllRead.addEventListener("click", markAllRead);
    ui.loadOlderMessages.addEventListener("click", () => loadConversation(false, true));
    ui.composeBody.addEventListener("input", () => {
      updateComposeCounter();
      if (!ui.composeError.hidden) setError(ui.composeError, "");
    });
    ui.composeAddress.addEventListener("input", () => {
      if (!ui.composeError.hidden) setError(ui.composeError, "");
    });
    ui.composeSim.addEventListener("change", () => {
      state.composeSim = ui.composeSim.value;
    });
    ui.composeForm.addEventListener("submit", sendCompose);

    el("contact-search-form").addEventListener("submit", (event) => {
      event.preventDefault();
      state.contacts.search = ui.contactSearch.value;
      loadContacts(true);
    });
    setupSearch(ui.contactSearch, () => {
      state.contacts.search = ui.contactSearch.value;
      loadContacts(true);
    });
    ui.contactLoadMore.addEventListener("click", () => loadContacts(false));

    el("call-search-form").addEventListener("submit", (event) => {
      event.preventDefault();
      state.calls.search = ui.callSearch.value;
      loadCalls(true);
    });
    setupSearch(ui.callSearch, () => {
      state.calls.search = ui.callSearch.value;
      loadCalls(true);
    });
    ui.callLoadMore.addEventListener("click", () => loadCalls(false));
    ui.dialerForm.addEventListener("submit", submitDialer);
    ui.dialerSim.addEventListener("change", () => {
      state.dialerSim = ui.dialerSim.value;
    });

    ui.declineSmsForm.addEventListener("submit", submitDeclineSms);
    ui.declineSmsInput.addEventListener("input", () => {
      if (!ui.declineSmsError.hidden) setError(ui.declineSmsError, "");
    });

    ui.retryStorage.addEventListener("click", async () => {
      setBusy(ui.retryStorage, true, "Retrying…");
      try {
        const status = await call("receiver_retry_storage");
        setStatus(status);
        toast("Receiver storage is ready.", "ok");
        refreshActiveTab();
      } catch (error) {
        toast(errorText(error), "error");
        await refreshStatus();
      } finally {
        setBusy(ui.retryStorage, false);
      }
    });

    ui.syncButton.addEventListener("click", async () => {
      setBusy(ui.syncButton, true, "Syncing…");
      try {
        const result = await call("receiver_request_sync");
        toast(result.started ? "Sync started." : result.queued ? "Sync queued." : "Sync requested.", "info");
        await refreshStatus();
      } catch (error) {
        toast(errorText(error), "error");
      } finally {
        setBusy(ui.syncButton, false);
        renderStatus();
      }
    });

    ui.scanStart.addEventListener("click", startScan);
    ui.scanStop.addEventListener("click", stopScan);
    ui.pairForm.addEventListener("submit", submitPair);
    ui.pairPayload.addEventListener("input", () => {
      if (!ui.pairError.hidden) setError(ui.pairError, "");
    });
    ui.deviceConnect.addEventListener("click", connectDevice);
    ui.deviceDisconnect.addEventListener("click", disconnectDevice);
    attachConfirm(ui.deviceForget, "Forget device", "Confirm forget?", forgetDevice);
    ui.recordingsRefresh.addEventListener("click", requestRecordings);

    setupDtmfPad();
  }

  function init() {
    if (!model) {
      ui.storageBanner.hidden = false;
      setText(ui.storageMessage, "Frontend helper module failed to load.");
      return;
    }
    bindEvents();
    if (!invoke) {
      ui.storageBanner.hidden = false;
      setText(
        ui.storageMessage,
        "Desktop backend not connected. Launch this window through Tauri; a plain browser has no Receiver backend."
      );
      ui.retryStorage.hidden = true;
      for (const button of document.querySelectorAll("button")) button.disabled = true;
      return;
    }
    if (eventApi && typeof eventApi.listen === "function") {
      eventApi
        .listen("receiver-event", (event) => {
          handleReceiverEvent(event && event.payload ? event.payload : {});
        })
        .catch(() => {});
    }
    refreshStatus({ notifyError: true }).then(() => refreshActiveTab());
    window.setInterval(pollStatus, 12000);
  }

  init();
})();
