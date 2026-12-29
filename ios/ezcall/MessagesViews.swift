import Contacts
import SwiftUI

private struct SMSForwardActionKey: EnvironmentKey {
    static let defaultValue: ((String) -> Void)? = nil
}

extension EnvironmentValues {
    var openSMSForward: ((String) -> Void)? {
        get { self[SMSForwardActionKey.self] }
        set { self[SMSForwardActionKey.self] = newValue }
    }
}
import UIKit

struct MessageInboxActions: View {
    @Binding var search: String
    let canCompose: Bool
    let height: CGFloat
    let compose: () -> Void
    @FocusState private var searching: Bool

    var body: some View {
        HStack(spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .accessibilityHidden(true)
                TextField("Search messages", text: $search)
                    .focused($searching)
                    .submitLabel(.search)
                    .onSubmit { searching = false }
                if !search.isEmpty {
                    Button { search = "" } label: {
                        Image(systemName: "xmark.circle.fill").frame(width: 44, height: 44)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear search")
                }
            }
            .padding(.leading, 14)
            .padding(.trailing, 8)
            .frame(maxWidth: .infinity, minHeight: height)

            newMessage
        }
        .capsuleGlass()
    }

    private var newMessage: some View {
        Button {
            searching = false
            compose()
        } label: {
            Image(systemName: "square.and.pencil")
                .font(.system(size: height * 0.4, weight: .semibold))
                .frame(width: height, height: height)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("New Message")
        .disabled(!canCompose)
    }
}

struct MessageDestination: Hashable {
    let address: String
    let messageID: String?

    init(address: String, messageID: String? = nil) {
        self.address = address
        self.messageID = messageID
    }
}

@MainActor
struct MessagesView: View {
    @ObservedObject var relay: RelayController
    @Binding var search: String
    @Binding var selectingThreads: Bool
    @Binding var filter: String
    @Binding var showingScheduledSMS: Bool
    @Environment(\.layoutDirection) private var layoutDirection
    @State private var deleteIDs: Set<String> = []
    @State private var selectedThreads: Set<String> = []
    @State private var visibleLimit = Self.pageSize
    @State private var searchResult: (request: SearchRequest, ids: Set<String>)?

    private static let pageSize = 40
    private typealias Thread = SMSInbox.Thread

    private struct SearchRequest: Equatable {
        let query: String
        let inbox: UUID?
        let contacts: Int
    }

    var body: some View {
        let inbox = relay.smsInbox
        let request = SearchRequest(query: search, inbox: inbox?.id, contacts: relay.smsContactRevision)
        let matches = searchResult?.request == request ? searchResult?.ids : nil
        let limit = visibleLimit
        let page = Array((inbox?.threads ?? []).lazy.filter { thread in
            (filter == "blocked") == thread.blocked && (filter != "unread" || thread.unread) &&
                (request.query.isEmpty || matches?.contains(thread.id) == true)
        }.prefix(limit + 1))
        let rows = page.prefix(limit)
        let expandAfter = page.count > limit ? rows.last?.id : nil

        // Native multi-selection supports the system two-finger selection gesture.
        List(rows, selection: $selectedThreads) { thread in
            Group {
                if selectingThreads { row(thread).contentShape(Rectangle()) }
                else { threadRow(thread) }
            }
            .tag(thread.id)
            .onAppear {
                if thread.id == expandAfter && visibleLimit == limit {
                    visibleLimit += Self.pageSize
                }
            }
        }
        .environment(\.editMode, Binding(
            get: { selectingThreads ? .active : .inactive },
            set: { selectingThreads = $0.isEditing }))
        .listStyle(.plain)
        .overlay {
            if relay.data.messages.isEmpty {
                EzcallEmptyState("No Messages", systemImage: "message",
                    description: Text("SMS shared from your Android will appear here."))
            } else if inbox == nil || (!request.query.isEmpty && matches == nil) {
                ProgressView().accessibilityLabel("Messages")
            } else if rows.isEmpty {
                if request.query.isEmpty { EzcallEmptyState("No Conversations in This Filter", systemImage: "line.3.horizontal.decrease") }
                else { EzcallEmptyState.search(text: request.query) }
            }
        }
        .navigationTitle("Messages")
        .navigationDestination(for: MessageDestination.self) { destination in
            ConversationView(relay: relay, address: destination.address, messageID: destination.messageID)
        }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if selectingThreads {
                threadSelectionActions
            }
        }
        .confirmationDialog("Delete Messages?", isPresented: Binding(
            get: { !deleteIDs.isEmpty }, set: { if !$0 { deleteIDs = [] } }
        ), titleVisibility: .visible, presenting: deleteIDs) { ids in
            Button("Delete", role: .destructive) { relay.deleteSMS(ids) }
        } message: { ids in
            Text(LocalizedStringKey(relay.retainedSMSOnly(ids) ? "Delete the selected messages from this iPhone?" :
                    "Permanently delete the selected SMS from this iPhone and the sending Android?"))
        }
        .onChange(of: selectingThreads) { active in if !active { selectedThreads.removeAll() } }
        .onChange(of: search) { _ in visibleLimit = Self.pageSize }
        .onChange(of: filter) { _ in visibleLimit = Self.pageSize }
        .task(id: request) {
            guard let inbox, !request.query.isEmpty else {
                searchResult = nil
                return
            }
            do { try await Task.sleep(for: .milliseconds(150)) } catch { return }
            let ids = await relay.searchSMSInbox(inbox, query: request.query)
            guard !Task.isCancelled else { return }
            searchResult = (request, ids)
        }
        .onDisappear { selectingThreads = false }
        .sheet(isPresented: $showingScheduledSMS) { ScheduledSMSList(relay: relay) }
        .refreshable { await relay.refresh() }
    }

    private func messageIDs(for addresses: Set<String>) -> Set<String> {
        if addresses.count == 1, let key = addresses.first, let messages = relay.smsInbox?.messages(for: key, in: relay.data) {
            return Set(messages.map(\.id))
        }
        return Set(relay.data.messages.lazy.filter { addresses.contains(relay.data.threadKey($0.address)) }.map(\.id))
    }

    private var threadSelectionActions: some View {
        let ids = messageIDs(for: selectedThreads)
        return HStack {
            Button("Done") {
                selectingThreads = false
                selectedThreads.removeAll()
            }
            Spacer()
            Menu {
                Button("Mark as Read") { relay.markSMS(ids, read: true) }
                Button("Mark as Unread") { relay.markSMS(ids, read: false) }
                Button("Delete", role: .destructive) { deleteIDs = ids }
                    .disabled(relay.deletingSMS)
            } label: {
                Label("Selected Messages", systemImage: "ellipsis.circle")
            }
            .disabled(ids.isEmpty)
        }
        .padding(.horizontal)
        .frame(minHeight: 48)
        .background(.bar)
    }

    private func threadRow(_ thread: Thread) -> some View {
        NavigationLink(value: MessageDestination(address: thread.latest.address)) { row(thread) }
            .swipeActions(edge: layoutDirection == .leftToRight ? .trailing : .leading) {
                Button { deleteIDs = messageIDs(for: [thread.id]) } label: { Label("Delete", systemImage: "trash") }
                    .disabled(relay.deletingSMS)
                    .tint(.red)
                alertsButton(thread).tint(.indigo)
            }
            .contextMenu {
                Button {
                    relay.editSMSLocal { $0.togglePin(thread.id) }
                } label: {
                    Label(LocalizedStringKey(thread.pinned ? "Unpin" : "Pin"),
                          systemImage: thread.pinned ? "pin.slash" : "pin")
                }
                Button {
                    let ids = messageIDs(for: [thread.id])
                    relay.markSMS(ids, read: thread.unread)
                } label: {
                    Label(LocalizedStringKey(thread.unread ? "Mark as Read" : "Mark as Unread"),
                          systemImage: thread.unread ? "envelope.open" : "envelope.badge")
                }
                alertsButton(thread)
                Button(role: .destructive) { deleteIDs = messageIDs(for: [thread.id]) } label: { Label("Delete", systemImage: "trash") }
                    .disabled(relay.deletingSMS)
            } preview: {
                preview(thread)
            }
    }

    private func alertsButton(_ thread: Thread) -> some View {
        Button {
            relay.editSMSLocal {
                if $0.muted.remove(thread.id) == nil { $0.muted.insert(thread.id) }
            }
        } label: {
            Label(LocalizedStringKey(thread.muted ? "Show Alerts" : "Hide Alerts"),
                  systemImage: thread.muted ? "bell" : "bell.slash")
        }
    }

    private func preview(_ thread: Thread) -> some View {
        let messages = relay.smsInbox?.messages(for: thread.id, in: relay.data) ??
            Array(relay.data.messages.lazy.filter { relay.data.threadKey($0.address) == thread.id }.prefix(4))
        let recent = messages.prefix(4).reversed()
        return VStack(alignment: .leading, spacing: 8) {
            Text(relay.name(for: thread.latest.address)).font(.headline).lineLimit(1).accessibilityAddTraits(.isHeader)
            ForEach(recent) { message in
                let received = message.direction == "in"
                Text(verbatim: message.body)
                    .font(.subheadline)
                    .lineLimit(3)
                    .foregroundStyle(received ? Color.primary : .white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(BubbleShape(received: received).fill(
                        Color(uiColor: received ? .systemGray5 : .systemGreen)))
                    .frame(maxWidth: .infinity, alignment: received ? .leading : .trailing)
            }
        }
        .padding(16)
        .frame(width: 290)
        .background(Color(uiColor: .systemBackground))
    }

    private func row(_ thread: Thread) -> some View {
        let address = thread.latest.address
        let contact = relay.contact(for: address)
        let name = contact.flatMap { $0.name.isEmpty ? nil : $0.name }
        return HStack(spacing: 12) {
            Avatar(name: name, size: 44, photo: contact?.photo)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Text(name ?? (address.isEmpty ? ezText("Unknown") : address))
                        .font(.body.weight(thread.unread ? .bold : .medium))
                        .lineLimit(1)
                    if thread.pinned {
                        Image(systemName: "pin.fill").font(.caption).foregroundStyle(.secondary)
                            .accessibilityLabel("Pinned")
                    }
                    if thread.muted {
                        Image(systemName: "bell.slash.fill").font(.caption).foregroundStyle(.secondary)
                            .accessibilityLabel("Alerts Hidden")
                    }
                    Spacer(minLength: 4)
                    Text(RelayDates.list(thread.latest.timestamp))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    Image(systemName: "chevron.forward")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.tertiary)
                }
                HStack(spacing: 8) {
                    Text(verbatim: thread.latest.body)
                        .font(.subheadline.weight(thread.unread ? .semibold : .regular))
                        .foregroundStyle(thread.unread ? Color.primary : Color.secondary)
                        .lineLimit(2, reservesSpace: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    if thread.unread {
                        Text(thread.unreadCount, format: .number)
                            .font(.caption.bold().monospacedDigit())
                            .foregroundStyle(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 3)
                            .frame(minWidth: 22, minHeight: 22)
                            .background(Color.blue, in: Capsule())
                            .fixedSize()
                            .accessibilityLabel(Text("Unread"))
                            .accessibilityValue(Text(thread.unreadCount, format: .number))
                    }
                }
            }
            .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
        }
        .padding(.vertical, 2)
        .accessibilityElement(children: .combine)
    }
}

@MainActor
struct ConversationView: View {
    private struct ReactionSource: PreferenceKey {
        static var defaultValue: Anchor<CGRect>? { nil }
        static func reduce(value: inout Anchor<CGRect>?, nextValue: () -> Anchor<CGRect>?) {
            value = nextValue() ?? value
        }
    }

    @ScaledMetric(relativeTo: .body) private var messageActionHeight: CGFloat = 44
    @Environment(\.layoutDirection) private var layoutDirection
    @Environment(\.relaySceneID) private var sceneID
    @ObservedObject var relay: RelayController
    let address: String
    private let messageID: String?
    @State private var showContact = false
    @State private var confirmRetry = false
    @State private var confirmBlock = false
    @State private var deleteIDs: Set<String> = []
    @State private var selectedMessages: Set<String> = []
    @State private var selectingMessages = false
    @State private var reactionMessageID: String?
    @Environment(\.openSMSForward) private var openSMSForward
    @State private var scrollPosition: String?
    @State private var messageLimit = 150

    init(relay: RelayController, address: String, messageID: String? = nil) {
        self.relay = relay
        self.address = smsDestination(address) ?? address
        self.messageID = messageID
        _scrollPosition = State(initialValue: messageID)
    }

    @ViewBuilder
    private func conversationScroll(_ rows: [Row]) -> some View {
        if #available(iOS 17, *), messageID == nil {
            // A center-tracking scroll position fights the initial bottom anchor as lazy
            // rows are measured. Only track a specific row when opening a deep link.
            ScrollViewReader { reader in
                ScrollView {
                    bubbleList(rows).padding(.horizontal, 16).padding(.vertical, 8)
                }
                .defaultScrollAnchor(.bottom)
                .onChange(of: rows.last?.id) { [previous = rows.last?.id] latest in
                    guard reactionMessageID == nil, latest != nil else { return }
                    if previous == nil { reader.scrollTo("bottom", anchor: .bottom) }
                    else { withAnimation(.easeOut(duration: 0.25)) { reader.scrollTo("bottom", anchor: .bottom) } }
                }
            }
        } else if #available(iOS 17, *) {
            ScrollView {
                bubbleList(rows).scrollTargetLayout().padding(.horizontal, 16).padding(.vertical, 8)
            }
            .scrollPosition(id: $scrollPosition, anchor: .center)
            .onChange(of: messageID, initial: true) { _, id in scrollPosition = id }
        } else {
            ScrollViewReader { reader in
                ScrollView {
                    bubbleList(rows).padding(.horizontal, 16).padding(.vertical, 8)
                }
                .onAppear { reader.scrollTo(messageID ?? "bottom", anchor: messageID == nil ? .bottom : .center) }
                .onChange(of: messageID) { id in
                    reader.scrollTo(id ?? "bottom", anchor: id == nil ? .bottom : .center)
                }
                .onChange(of: rows.last?.id) { _ in
                    guard reactionMessageID == nil else { return }
                    if let messageID {
                        reader.scrollTo(messageID, anchor: .center)
                    } else {
                        withAnimation(.easeOut(duration: 0.25)) { reader.scrollTo("bottom", anchor: .bottom) }
                    }
                }
            }
        }
    }

    private func bubbleList(_ rows: [Row]) -> some View {
        LazyVStack(spacing: 0) {
            if messageID == nil && conversation.rows.count > messageLimit {
                Button(receiverText("Show older messages")) { messageLimit += 150 }
                    .frame(minHeight: 44)
            }
            ForEach(rows) { row in
                VStack(spacing: 0) {
                    if row.separator { separator(row.date, first: row.id == rows.first?.id) }
                    if selectingMessages && !row.pending {
                        Button {
                            if selectedMessages.remove(row.id) == nil { selectedMessages.insert(row.id) }
                        } label: {
                            HStack {
                                Image(systemName: selectedMessages.contains(row.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(Color.accentColor)
                                bubbleRow(row).allowsHitTesting(false)
                            }
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selectedMessages.contains(row.id) ? .isSelected : [])
                    } else {
                        bubbleRow(row)
                            .font(.body)
                            .padding(.top, row.separator ? 0 : 10)
                    }
                    if !row.reactions.isEmpty {
                        HStack(spacing: 4) {
                            ForEach(Array(row.reactions.enumerated()), id: \.offset) { _, reaction in
                                reactionIcon(reaction, size: 15)
                            }
                        }
                            .padding(6)
                            .background(.thinMaterial, in: Capsule())
                            .frame(maxWidth: .infinity, alignment: row.received ? .leading : .trailing)
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel(row.reactions.map { ezText($0.label) }.joined(separator: ", "))
                    }
                    if !selectingMessages, row.received, SMSCode.copyable(row.body, receivedAt: row.date) != nil {
                        let expiry = row.date.addingTimeInterval(SMSCode.copyLifetime)
                        TimelineView(.explicit([expiry])) { context in
                            if context.date < expiry { copyCodeButton(row) }
                        }
                    }
                }
                .id(row.id)
            }
            status
            Color.clear.frame(height: 1).id("bottom")
        }
    }

    private func copyCodeButton(_ row: Row) -> some View {
        let copied = relay.copiedSMSCodeMessageID == row.id
        return Button {
            relay.copySMSCode(in: row.body, receivedAt: row.date, messageID: row.id)
        } label: {
            Label {
                Text(copied ? LocalizedStringKey("Code Copied") : "Copy Code")
            } icon: {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
            }
            .font(.subheadline.weight(.semibold))
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
            .background(Color.accentColor.opacity(0.13), in: Capsule())
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .foregroundStyle(Color.accentColor)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private typealias Row = SMSConversation.Row
    private var threadID: String { relay.data.threadKey(address) }
    private var conversation: SMSConversation { relay.conversation(key: threadID, showing: messageID) }
    private var pending: RelayController.OutgoingSMS? { conversation.showsPending ? relay.outgoingSMS : nil }

    private var pendingFailed: Bool {
        guard let pending, let result = relay.smsStatus else { return false }
        return result.id == pending.id && !result.sent
    }

    private var pendingUnconfirmed: Bool {
        pendingFailed && relay.smsStatus?.message.contains("Check Android before") == true
    }

    private var blocked: Bool { relay.data.smsLocal?.isBlocked(address) == true }
    private var canReact: Bool {
        !blocked && !selectingMessages && relay.canSendSMS && !relay.sendingSMS && smsDestination(address) != nil
    }

    private var contact: RelayContact? { relay.contact(for: address) }
    private var contactName: String? { relay.contactName(for: address) }

    var body: some View {
        let snapshot = conversation
        let visibleRows = messageID == nil ? Array(snapshot.rows.suffix(messageLimit)) : snapshot.rows
        let threadIDs = snapshot.ids
        return conversationScroll(visibleRows)
            .scrollDismissesKeyboard(.interactively)
            .scrollDisabled(reactionMessageID != nil)
            .accessibilityHidden(reactionMessageID != nil)
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .toolbarBackground(.hidden, for: .navigationBar)
        .toolbar {
            ToolbarItem(placement: .principal) {
                Button { showContact = true } label: {
                    Avatar(name: contactName, size: 44, photo: relay.photo(for: address))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(relay.name(for: address))
                .accessibilityHint("Shows contact details")
            }
            ToolbarItemGroup(placement: .navigationBarTrailing) {
                Button { relay.dial(address, sceneID: sceneID) } label: { Label("Call", systemImage: "phone") }
                    .tint(Color.primary)
                Menu {
                    if blocked {
                        Button {
                            relay.editSMSLocal { $0.blocked.remove(threadID) }
                        } label: { Label("Unblock Sender", systemImage: "person.crop.circle.badge.checkmark") }
                    } else {
                        Button(role: .destructive) { confirmBlock = true } label: { Label("Block Sender", systemImage: "hand.raised") }
                    }
                } label: { Label("Message Options", systemImage: "ellipsis.circle") }
                .tint(Color.primary)
            }
        }
        .task(id: blocked ? nil : threadID) {
            if !blocked { relay.markSMS(conversation.ids, read: true, manual: false) }
        }
        .onChange(of: threadIDs) { [threadIDs] current in
            selectedMessages.formIntersection(current)
            deleteIDs.formIntersection(current)
            if let id = reactionMessageID, !current.contains(id) { reactionMessageID = nil }
            if !blocked { relay.markSMS(current.subtracting(threadIDs), read: true, manual: false) }
        }
        .onChange(of: canReact) { available in
            if !available { reactionMessageID = nil }
        }
        .confirmationDialog("Delete Messages?", isPresented: Binding(
            get: { !deleteIDs.isEmpty }, set: { if !$0 { deleteIDs = [] } }
        ), titleVisibility: .visible, presenting: deleteIDs) { ids in
            Button("Delete", role: .destructive) { relay.deleteSMS(ids) }
        } message: { ids in
            Text(LocalizedStringKey(relay.retainedSMSOnly(ids) ? "Delete the selected messages from this iPhone?" :
                    "Permanently delete the selected SMS from this iPhone and the sending Android?"))
        }
        .confirmationDialog("Block Sender in EZcall?", isPresented: $confirmBlock, titleVisibility: .visible) {
            Button("Block Sender", role: .destructive) { relay.editSMSLocal { $0.blocked.insert(threadID) } }
        } message: { Text("This hides the conversation and silences alerts on this iPhone.") }
        .safeAreaInset(edge: .top, spacing: 0) {
            header
                .padding(.bottom, 8)
                .frame(maxWidth: .infinity)
        }
        .navigationDestination(isPresented: $showContact) {
            ContactCard(relay: relay, name: contactName,
                        numbers: contact.map { Array(Set($0.numbers)).sorted() } ?? [address],
                        showsMessage: false)
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if selectingMessages {
                messageSelectionActions
            } else if blocked {
                Label("Blocked", systemImage: "hand.raised").font(.footnote).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity).padding()
            } else {
                SMSComposer(relay: relay, address: address, isNewMessage: false)
            }
        }
        .overlayPreferenceValue(ReactionSource.self) { source in
            if let source, let row = visibleRows.first(where: { $0.id == reactionMessageID }) {
                GeometryReader { geometry in
                    reactionOverlay(row, bubble: geometry[source], viewport: geometry.size)
                }
            }
        }
        .confirmationDialog(pendingUnconfirmed ? ezText("Android didn’t confirm the SMS. Check Android before retrying.")
                                               : ezText("Your message was not delivered."),
                            isPresented: $confirmRetry,
                            titleVisibility: .visible) {
            if let message = relay.smsStatus?.message, !message.contains("Check Android before") {
                Button("Try Again") { retry() }
            }
            if let pending {
                Button("Delete Message", role: .destructive) { relay.discardOutgoingSMS(pending.id) }
            }
        } message: {
            if let message = relay.smsStatus?.message { Text(ezText(message)) }
        }
    }

    private var header: some View {
        Button { showContact = true } label: {
            HStack(spacing: 4) {
                Text(relay.name(for: address)).lineLimit(1)
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.bold))
                    .foregroundStyle(.secondary)
            }
            .font(.headline)
            .foregroundStyle(.primary)
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .capsuleGlass()
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 16)
        .accessibilityLabel(relay.name(for: address))
        .accessibilityHint("Shows contact details")
    }

    private func separator(_ date: Date, first: Bool) -> some View {
        let time = RelayDates.time(date)
        return VStack(spacing: 2) {
            if first { Text("Text Message · SMS") }
            Text("\(Text(RelayDates.day(date)).fontWeight(.semibold)) \(time)")
        }
            .font(.caption)
            .foregroundStyle(.secondary)
            .frame(maxWidth: .infinity)
            .padding(.top, first ? 4 : 18)
            .padding(.bottom, 8)
    }

    @ViewBuilder
    private func messageInteraction<Content: View>(_ bubble: Content, row: Row) -> some View {
        if canReact, !row.pending {
            bubble
                .onLongPressGesture { openReactions(for: row) }
                .accessibilityAction(named: Text("React")) { openReactions(for: row) }
                .anchorPreference(key: ReactionSource.self, value: .bounds) {
                    reactionMessageID == row.id ? $0 : nil
                }
        } else {
            bubble.contextMenu { messageActions(row) }
        }
    }

    private func openReactions(for row: Row) {
        UIImpactFeedbackGenerator(style: .soft).impactOccurred()
        reactionMessageID = row.id
    }

    private func reactionOverlay(_ row: Row, bubble: CGRect, viewport: CGSize) -> some View {
        let margin: CGFloat = 12
        let gap: CGFloat = 8
        let railHeight: CGFloat = 52
        let width = max(1, viewport.width - 2 * margin)
        let railWidth = min(280, width)
        let menuWidth = min(236, width)
        let bubbleWidth = min(bubble.width, width)
        let actionCount: CGFloat = row.received ? 5 : 4
        let menuLimit = min(viewport.height * 0.53, viewport.height - railHeight - 24 - 2 * (margin + gap))
        let menuHeight = min(actionCount * messageActionHeight + 8, max(44, menuLimit))
        let previewHeight = min(bubble.height, max(24, viewport.height - railHeight - menuHeight - 2 * (margin + gap)))
        let stackHeight = railHeight + previewHeight + menuHeight + 2 * gap
        let y = min(max(margin, bubble.midY - previewHeight / 2 - railHeight - gap),
                    max(margin, viewport.height - margin - stackHeight))
        let layoutWidth = max(bubbleWidth, railWidth, menuWidth)
        let alignsLeft = row.received == (layoutDirection == .leftToRight)
        let preferredX = alignsLeft ? bubble.minX : bubble.maxX - layoutWidth
        let x = min(max(margin, preferredX), max(margin, viewport.width - margin - layoutWidth))
        return ZStack(alignment: .topLeading) {
            Rectangle().fill(.black.opacity(0.20))
                .ignoresSafeArea()
                .onTapGesture { reactionMessageID = nil }
                .accessibilityHidden(true)

            VStack(alignment: row.received ? .leading : .trailing, spacing: gap) {
                reactionRail(row)
                    .frame(width: railWidth, height: railHeight)
                    .capsuleGlass()

                messageBubble(row)
                    .frame(width: bubbleWidth, height: previewHeight, alignment: .top)
                    .clipped()
                    .allowsHitTesting(false)

                let actions = ScrollView {
                    VStack(spacing: 0) { messageActions(row) }
                        .buttonStyle(ReactionActionStyle(height: messageActionHeight))
                        .padding(.vertical, 4)
                }
                .frame(width: menuWidth, height: menuHeight)
                if #available(iOS 26, *) {
                    actions.glassEffect(.regular.interactive(), in: .rect(cornerRadius: 20))
                } else {
                    actions.background(.regularMaterial, in: RoundedRectangle(cornerRadius: 20))
                }
            }
            .environment(\.layoutDirection, layoutDirection)
            .offset(x: x, y: y)
            .accessibilityAction(.escape) { reactionMessageID = nil }
        }
        .environment(\.layoutDirection, .leftToRight)
    }

    private struct ReactionActionStyle: ButtonStyle {
        let height: CGFloat

        func makeBody(configuration: Configuration) -> some View {
            configuration.label
                .foregroundStyle(configuration.role == .destructive ? Color.red : Color.primary)
                .padding(.horizontal, 16)
                .frame(maxWidth: .infinity, minHeight: height, alignment: .leading)
                .background(Color.primary.opacity(configuration.isPressed ? 0.08 : 0))
                .contentShape(Rectangle())
        }
    }

    private func reactionRail(_ row: Row) -> some View {
        let buttons = HStack(spacing: 0) {
            ForEach(SMSReaction.allCases, id: \.self) { reaction in
                Button {
                    guard reactionMessageID == row.id else { return }
                    UISelectionFeedbackGenerator().selectionChanged()
                    reactionMessageID = nil
                    if !relay.sendReaction(reaction, to: row.id, in: address) {
                        relay.notice = ezText("Could not send this reaction. Check the connection and message length.")
                    }
                } label: {
                    reactionIcon(reaction, size: 25)
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(ezText(reaction.label))
            }
        }
        return ViewThatFits(in: .horizontal) {
            buttons.fixedSize(horizontal: true, vertical: false)
            ScrollView(.horizontal, showsIndicators: false) { buttons }
                .frame(height: 44)
        }
        .accessibilityAction(.escape) { reactionMessageID = nil }
    }

    @ViewBuilder
    private func reactionIcon(_ reaction: SMSReaction, size: CGFloat) -> some View {
        switch reaction {
        case .love:
            shadedReaction("heart.fill", color: .pink, size: size)
        case .like:
            shadedReaction("hand.thumbsup.fill", color: .yellow, size: size)
        case .dislike:
            shadedReaction("hand.thumbsdown.fill", color: .orange, size: size)
        case .laugh:
            Text(verbatim: "HA\nHA")
                .font(.system(size: size * 0.43, weight: .black, design: .rounded))
                .lineSpacing(-1)
                .foregroundStyle(.cyan)
        case .emphasize:
            Image(systemName: "exclamationmark.2")
                .font(.system(size: size * 0.78, weight: .heavy, design: .rounded))
                .foregroundStyle(.red)
        case .question:
            Image(systemName: "questionmark")
                .font(.system(size: size * 0.78, weight: .heavy, design: .rounded))
                .foregroundStyle(.purple)
        }
    }

    private func shadedReaction(_ symbol: String, color: Color, size: CGFloat) -> some View {
        Image(systemName: symbol)
            .font(.system(size: size, weight: .semibold))
            .foregroundStyle(LinearGradient(colors: [color.opacity(0.65), color],
                                            startPoint: .topLeading, endPoint: .bottomTrailing))
    }

    @ViewBuilder
    private func messageActions(_ row: Row) -> some View {
        Button {
            reactionMessageID = nil
            if !relay.copySMSCode(in: row.body, receivedAt: row.date, messageID: row.id) {
                if SMSCode.extract(row.body) != nil { relay.copySensitiveSMSText(row.body) }
                else { UIPasteboard.general.string = row.body }
            }
        } label: { Label("Copy", systemImage: "doc.on.doc") }
        Button {
            reactionMessageID = nil
            openSMSForward?(row.body)
        } label: { Label("Forward", systemImage: "arrowshape.turn.up.right") }
        if !row.pending && !selectingMessages {
            Button {
                reactionMessageID = nil
                selectedMessages = [row.id]
                selectingMessages = true
            } label: { Label("Select", systemImage: "checkmark.circle") }
            if let sms = relay.data.messages.first(where: { $0.id == row.id }), row.received {
                let unread = relay.data.unread(sms)
                Button {
                    reactionMessageID = nil
                    relay.markSMS([row.id], read: unread)
                } label: {
                    Label(unread ? LocalizedStringKey("Mark as Read") : LocalizedStringKey("Mark as Unread"),
                          systemImage: "envelope")
                }
            }
            Button(role: .destructive) {
                reactionMessageID = nil
                deleteIDs = [row.id]
            } label: { Label("Delete Message", systemImage: "trash") }
            .disabled(relay.deletingSMS)
        }
    }

    private func messageBubble(_ row: Row) -> some View {
        let unattachedReaction = row.pending ? nil : SMSReaction.parse(row.body)
        let text = Self.linked(row.body)
        let url = text.runs.count == 1 ? text.runs.first?.link : nil
        let webLink = url?.scheme?.lowercased() == "https" || url?.scheme?.lowercased() == "http"
        let shape = BubbleShape(received: row.received)
        return Group {
                if let (reaction, quoted) = unattachedReaction {
                    HStack(spacing: 8) {
                        reactionIcon(reaction, size: 18)
                        Text(verbatim: quoted).foregroundStyle(.secondary)
                    }
                } else if webLink, let url {
                    Link(destination: url) {
                        HStack(spacing: 10) {
                            Text(verbatim: row.body)
                            Image(systemName: "safari.fill").accessibilityHidden(true)
                        }
                        .padding(.vertical, 6)
                    }
                    .foregroundStyle(.secondary)
                } else {
                    Text(text)
                        .foregroundStyle(row.received ? Color.primary : Color.white)
                        .tint(row.received ? Color.accentColor : Color.white)
                }
            }
                .frame(minWidth: 14)
                .padding(.horizontal, 15)
                .padding(.vertical, 9)
                .background(shape.fill(row.received || webLink || unattachedReaction != nil ?
                                       Color(uiColor: .systemGray5) : Color(uiColor: .systemGreen)))
                .contentShape(.contextMenuPreview, shape)
                .accessibilityLabel((row.received ? relay.name(for: address) : ezText("You")) + ", " +
                                    (unattachedReaction.map { ezText($0.0.label) + ", " + $0.1 } ?? row.body))
    }

    private func bubbleRow(_ row: Row) -> some View {
        let interactiveBubble = messageInteraction(messageBubble(row), row: row)
        return VStack(alignment: row.received ? .leading : .trailing, spacing: 3) {
            bubbleContent(interactiveBubble, row: row)
            HStack(spacing: 5) {
                Text(row.date, style: .time)
                if !row.received, let delivered = row.delivered {
                    Text(delivered ? receiverText("Delivered") : ezText("Not Delivered"))
                }
            }
            .font(.caption)
            .foregroundStyle(.secondary)
            .accessibilityElement(children: .combine)
        }
    }

    private func bubbleContent(_ interactiveBubble: some View, row: Row) -> some View {
        HStack(alignment: .center, spacing: 8) {
            if #available(iOS 17, *) {
                interactiveBubble.containerRelativeFrame(.horizontal, count: 4, span: 3, spacing: 0,
                                                         alignment: row.received ? .leading : .trailing)
            } else {
                interactiveBubble.padding(row.received ? .trailing : .leading, 48)
            }
            if row.pending && pendingFailed {
                Button { confirmRetry = true } label: {
                    Image(systemName: "exclamationmark.circle.fill")
                        .font(.title2)
                        .foregroundStyle(.red)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Not Delivered")
                .accessibilityHint("Shows options to send the message again")
            }
        }
        .frame(maxWidth: .infinity, alignment: row.received ? .leading : .trailing)
    }

    @ViewBuilder
    private var status: some View {
        if let pending {
            Group {
                if pendingFailed {
                    Text(pendingUnconfirmed ? ezText("Sending status unknown") : ezText("Not Delivered"))
                        .foregroundStyle(.red)
                } else if relay.smsStatus?.id == pending.id {
                    Text("Sent")
                } else {
                    Text("Sending…")
                }
            }
            .font(.footnote.weight(.medium))
            .foregroundStyle(.secondary)
            .frame(maxWidth: .infinity, alignment: .trailing)
            .padding(.trailing, pendingFailed ? 34 : 4)
            .padding(.top, 3)
        }
    }

    private var messageSelectionActions: some View {
        let selection = relay.data.messages.filter { selectedMessages.contains($0.id) }.sorted { $0.date < $1.date }
        let ids = Set(selection.map(\.id))
        let text = selection.map(\.body).joined(separator: "\n\n")
        return HStack {
            Button("Done") {
                selectingMessages = false
                selectedMessages.removeAll()
            }
            Spacer()
            Menu {
                Button("Copy") {
                    if selection.contains(where: { SMSCode.extract($0.body) != nil }) { relay.copySensitiveSMSText(text) }
                    else { UIPasteboard.general.string = text }
                }
                Button("Forward") { openSMSForward?(text) }
                Button("Mark as Read") { relay.markSMS(ids, read: true) }
                Button("Mark as Unread") { relay.markSMS(ids, read: false) }
                Button("Delete", role: .destructive) { deleteIDs = ids }
                    .disabled(relay.deletingSMS)
            } label: {
                Label("Selected Messages", systemImage: "ellipsis.circle")
            }
            .disabled(ids.isEmpty)
        }
        .padding(.horizontal)
        .frame(minHeight: 48)
        .background(.bar)
    }

    private func retry() {
        guard let pending else { return }
        if relay.sendSMS(to: address, body: pending.body, sim: pending.sim) == nil {
            relay.notice = ezText("Android isn’t ready to send SMS. Check the connection and try again.")
        }
    }

    private static let linkDetector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)

    /// Message text with tappable web links, as in Messages.
    static func linked(_ text: String) -> AttributedString {
        var result = AttributedString(text)
        guard let detector = linkDetector else { return result }
        for match in detector.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            guard let url = match.url, let range = Range(match.range, in: result) else { continue }
            result[range].link = url
            result[range].underlineStyle = .single
        }
        return result
    }
}

private struct BubbleShape: Shape {
    let received: Bool

    func path(in rect: CGRect) -> Path {
        let width = rect.width, height = rect.height
        let radius = min(20, min(width, height) / 2)
        var path = Path(roundedRect: CGRect(origin: .zero, size: rect.size),
                        cornerRadius: radius, style: .circular)
        var tail = Path()
        tail.move(to: CGPoint(x: width - 11, y: height - 10))
        tail.addQuadCurve(to: CGPoint(x: width - 7, y: height + 5),
                          control: CGPoint(x: width - 12, y: height - 1))
        tail.addQuadCurve(to: CGPoint(x: width - 22, y: height - 2),
                          control: CGPoint(x: width - 13, y: height + 5))
        tail.closeSubpath()
        if #available(iOS 17, *) {
            path = path.union(tail)
        } else {
            path.addPath(tail)
        }
        if received {
            path = path.applying(CGAffineTransform(translationX: width, y: 0).scaledBy(x: -1, y: 1))
        }
        return path.offsetBy(dx: rect.minX, dy: rect.minY)
    }
}

@MainActor
struct NewMessageView: View {
    @ObservedObject var relay: RelayController
    @Environment(\.dismiss) private var dismiss
    @State private var recipient: String
    @State private var choosing = false
    @FocusState private var recipientFocused: Bool
    let initialText: String

    init(relay: RelayController, initialText: String = "", initialRecipient: String = "") {
        self.relay = relay
        self.initialText = initialText
        _recipient = State(initialValue: initialRecipient)
    }

    private struct Suggestion: Identifiable {
        let id: String
        let name: String
        let number: String
    }

    private var suggestions: [Suggestion] {
        let query = recipient.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return [] }
        let digits = query.filter(\.isNumber)
        return Array(relay.data.visibleContacts.lazy.flatMap { contact -> [Suggestion] in
            let nameMatches = contact.name.localizedCaseInsensitiveContains(query)
            return Array(Set(contact.numbers)).sorted().compactMap { number -> Suggestion? in
                let numberMatches = !digits.isEmpty && number.filter(\.isNumber).contains(digits)
                guard nameMatches || numberMatches else { return nil }
                return Suggestion(id: contact.id + "|" + number,
                                  name: contact.name.isEmpty ? ezText("No Name") : contact.name,
                                  number: number)
            }
        }.prefix(50))
    }

    var body: some View {
        let suggestions = self.suggestions
        List(suggestions) { suggestion in
            Button {
                recipient = suggestion.number
                recipientFocused = false
            } label: {
                HStack(spacing: 12) {
                    Avatar(name: suggestion.name, size: 36)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(suggestion.name).foregroundStyle(.primary)
                        Text(suggestion.number).font(.subheadline).foregroundStyle(.secondary)
                    }
                }
            }
        }
        .listStyle(.plain)
        .safeAreaInset(edge: .top, spacing: 0) { recipientField }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            SMSComposer(relay: relay, address: recipient, isNewMessage: true, initialText: initialText) { dismiss() }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("New Message")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button("Cancel") { dismiss() }.disabled(relay.sendingSMS)
            }
        }
        .interactiveDismissDisabled(relay.sendingSMS)
        .sheet(isPresented: $choosing) {
            NavigationStack {
                ContactNumberPicker(contacts: relay.data.visibleContacts) { number, _ in
                    if let number { recipient = number }
                    choosing = false
                }
            }
        }
        .onAppear { recipientFocused = recipient.isEmpty }
    }

    private var recipientField: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Text("To:").foregroundStyle(.secondary)
                TextField("", text: $recipient)
                    .focused($recipientFocused)
                    .textContentType(.telephoneNumber)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .disabled(relay.sendingSMS)
                    .accessibilityLabel("To")
                Button {
                    recipientFocused = false
                    choosing = true
                } label: {
                    Label("Choose Contact", systemImage: "plus.circle")
                }
                    .labelStyle(.iconOnly)
                    .font(.title3)
                    .frame(minWidth: 44, minHeight: 44)
                    .disabled(relay.sendingSMS)
            }
            .padding(.leading, 12)
            .padding(.trailing, 4)
            .frame(minHeight: 48)
            .capsuleGlass()
            Text("SMS is sent from your Android’s SIM. Carrier charges may apply.")
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(Color(uiColor: .systemBackground))
    }
}

@MainActor
struct ContactNumberPicker: View {
    let contacts: [RelayContact]
    let finish: (String?, String?) -> Void
    @Environment(\.relaySceneID) private var sceneID
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @State private var search = ""
    @State private var phoneContacts: [RelayContact] = []

    var body: some View {
        let imported = Set(contacts.map(\.id))
        let visible = (phoneContacts.filter { !imported.contains(RelayData.keptIDPrefix + $0.id) } + contacts).filter(matches)
        List {
            if !canReadPhoneContacts {
                Button("iPhone Contacts", action: openPhoneContacts)
            }
            if visible.isEmpty {
                if search.isEmpty {
                    EzcallEmptyState("No Contacts", systemImage: "person.crop.circle")
                } else {
                    EzcallEmptyState.search(text: search)
                }
            }
            ForEach(visible) { contact in
                ForEach(Array(Set(contact.numbers)).sorted(), id: \.self) { number in
                    Button { finish(number, sceneID) } label: {
                        VStack(alignment: .leading, spacing: 1) {
                            Text(contact.name.isEmpty ? ezText("No Name") : contact.name)
                                .foregroundStyle(.primary)
                            Text(number).font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .listStyle(.plain)
        .navigationTitle("Contacts")
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search")
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { finish(nil, sceneID) } }
        }
        .task(id: scenePhase) {
            if scenePhase == .active { await loadPhoneContacts() }
            else { phoneContacts = [] }
        }
    }

    private func openPhoneContacts() {
        if CNContactStore.authorizationStatus(for: .contacts) == .notDetermined {
            Task {
                _ = try? await CNContactStore().requestAccess(for: .contacts)
                await loadPhoneContacts()
            }
        } else if let url = URL(string: UIApplication.openSettingsURLString) {
            openURL(url)
        }
    }

    private func loadPhoneContacts() async {
        let fetched = await fetchPhoneContacts()
        if !Task.isCancelled, scenePhase == .active { phoneContacts = fetched }
    }

    private func matches(_ contact: RelayContact) -> Bool {
        search.isEmpty || contact.name.localizedCaseInsensitiveContains(search)
            || contact.numbers.contains { $0.localizedCaseInsensitiveContains(search) }
    }
}

private var canReadPhoneContacts: Bool {
    let status = CNContactStore.authorizationStatus(for: .contacts)
    if #available(iOS 18, *), status == .limited { return true }
    return status == .authorized
}

func fetchPhoneContacts(excludingManagedCopies: Bool = false) async -> [RelayContact] {
    await Task.detached(priority: .userInitiated) {
        guard canReadPhoneContacts else { return [RelayContact]() }
        var keys: [CNKeyDescriptor] = [CNContactFormatter.descriptorForRequiredKeys(for: .fullName),
                                       CNContactPhoneNumbersKey as NSString]
        if excludingManagedCopies { keys.append(CNContactUrlAddressesKey as NSString) }
        let request = CNContactFetchRequest(keysToFetch: keys)
        request.sortOrder = .userDefault
        var contacts: [RelayContact] = []
        do {
            try CNContactStore().enumerateContacts(with: request) { contact, _ in
                if excludingManagedCopies,
                   contact.urlAddresses.contains(where: { ($0.value as String).hasPrefix("x-easycall-managed:") }) { return }
                let numbers = contact.phoneNumbers.map { $0.value.stringValue }
                guard !numbers.isEmpty else { return }
                contacts.append(RelayContact(id: "iphone:" + contact.identifier,
                                             name: CNContactFormatter.string(from: contact, style: .fullName) ?? "",
                                             numbers: numbers))
            }
            return contacts
        } catch {
            return []
        }
    }.value
}

/// The Messages-style text field with an inline send button.
@MainActor
private struct SMSComposer: View {
    @ObservedObject var relay: RelayController
    let address: String
    /// New Message checks the typed recipient and waits for Android before closing.
    /// A conversation clears the field at once and shows the bubble with its delivery state.
    let isNewMessage: Bool
    let sent: () -> Void
    @State private var text = ""
    @State private var requestID: String?
    @State private var problem: String?
    @State private var chosenLine: Int?
    @State private var lineChosen = false
    @AppStorage("ezcall.smsLine") private var preferredLine = -1

    private var sim: Int? {
        if lineChosen { return chosenLine }
        guard relay.senderStatus != nil else { return nil }
        let key = relay.data.threadKey(address)
        let thread = relay.smsInbox?.messages(for: key, in: relay.data) ??
            relay.data.messages.filter { relay.data.threadKey($0.address) == key }
        let incoming = thread.lazy.filter { $0.direction == "in" }.max { $0.date < $1.date }
        // An unavailable saved line stays visible until the person chooses a replacement.
        return incoming?.sim ?? (preferredLine >= 0 ? preferredLine : nil)
    }
    @State private var unconfirmedSend = false
    @State private var confirmResend = false
    @State private var showingSchedule = false
    @State private var scheduleDate = Date.now.addingTimeInterval(3_600)
    @State private var scheduleBounds: ClosedRange<Date> = Date.distantPast...Date.distantFuture
    @State private var scheduling = false
    @State private var scheduleError: String?

    init(relay: RelayController, address: String, isNewMessage: Bool, initialText: String = "", sent: @escaping () -> Void = {}) {
        self.relay = relay
        self.address = address
        self.isNewMessage = isNewMessage
        _text = State(initialValue: initialText)
        self.sent = sent
    }

    private var waiting: Bool { relay.sendingSMS && requestID != nil && isNewMessage }
    private var hasText: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    private var ready: Bool {
        relay.status == .connected && !relay.awaitingSIMStatus && relay.canSendSMS && (isNewMessage || smsDestination(address) != nil) &&
            SimLinePicker.canUse(relay.senderStatus?.sim_routes, calls: false, selected: sim)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let hint {
                Text(ezText(hint))
                    .font(.footnote)
                    .foregroundStyle(problem == nil ? Color.secondary : Color.red)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            if relay.canSendSMS {
                SimLinePicker(routes: relay.senderStatus?.sim_routes, calls: false, selected: Binding(
                    get: { sim }, set: { chosenLine = $0; lineChosen = true }))
                    .frame(maxWidth: 240, alignment: .leading)
                    .disabled(waiting)
            }
            field
        }
        .padding(.horizontal, 12)
        .padding(.top, 6)
        .padding(.bottom, 8)
        .onChange(of: address) { _ in lineChosen = false; chosenLine = nil }
        .onChange(of: relay.smsStatus?.id) { _ in
            guard let result = relay.smsStatus, result.id == requestID, isNewMessage else { return }
            requestID = nil
            if result.sent {
                text = ""
                sent()
            } else {
                problem = result.message
                unconfirmedSend = result.message.contains("Check Android before")
            }
        }
        .onChange(of: text) { _ in problem = nil }
        .confirmationDialog("Android didn’t confirm the SMS. Check Android before retrying.",
                            isPresented: $confirmResend, titleVisibility: .visible) {
            Button("Try Again") { send() }
        }
        .sheet(isPresented: $showingSchedule) { scheduleSheet }
    }

    private var hint: String? {
        if let problem { return problem }
        if relay.status != .connected { return ezText("Waiting for your Android to connect") }
        if !relay.canSendSMS { return ezText("Turn on Send SMS in ezcall on the sending phone.") }
        if !isNewMessage && smsDestination(address) == nil { return ezText("This sender can’t receive replies.") }
        return nil
    }

    @ViewBuilder
    private var field: some View {
        let content = HStack(alignment: .bottom, spacing: 4) {
            TextField("Text Message · SMS", text: $text, axis: .vertical)
                .textFieldStyle(.plain)
                .font(.body)
                .lineLimit(1...6)
                .disabled(waiting)
                .padding(.vertical, 10)
                .padding(.leading, 14)
            if waiting {
                ProgressView().frame(width: 44, height: 44)
            } else if hasText || isNewMessage {
                if relay.canScheduleSMS && hasText {
                    Button {
                        let now = Date.now
                        scheduleDate = now.addingTimeInterval(3_600)
                        scheduleBounds = now.addingTimeInterval(60)...now.addingTimeInterval(2_591_940)
                        scheduleError = nil
                        showingSchedule = true
                    } label: {
                        Image(systemName: "clock")
                            .font(.title3)
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(!ready || smsDestination(address) == nil || text.utf8.count > 1_024 || relay.sendingSMS)
                    .accessibilityLabel("Schedule SMS")
                }
                Button {
                    if unconfirmedSend { confirmResend = true } else { send() }
                } label: {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 30))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, ready && hasText ? Color(uiColor: .systemGreen) : Color(uiColor: .systemGray3))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(!hasText || !ready || relay.sendingSMS)
                .accessibilityLabel("Send")
            }
        }
        .padding(.trailing, 3)
        .frame(minHeight: 44)
        .animation(.easeOut(duration: 0.15), value: hasText)

        if #available(iOS 26, *) {
            content.glassEffect(.regular.interactive(), in: .rect(cornerRadius: 20))
        } else {
            content
                .background(Color(uiColor: .systemBackground), in: .rect(cornerRadius: 20))
                .overlay(RoundedRectangle(cornerRadius: 20).strokeBorder(Color(uiColor: .systemGray4)))
        }
    }

    private func send() {
        problem = nil
        let recipient = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !recipient.isEmpty else {
            problem = ezText("Enter a phone number or choose a contact.")
            return
        }
        if smsDestination(recipient) == nil {
            problem = ezText("Choose a contact or enter a phone number.")
            return
        }
        guard text.utf8.count <= 1_024 else {
            problem = ezText("This message is too long to send as SMS.")
            return
        }
        guard let id = relay.sendSMS(to: recipient, body: text, sim: sim) else {
            problem = ezText("Android isn’t ready to send SMS. Try again when connected.")
            return
        }
        requestID = id
        unconfirmedSend = false
        if !isNewMessage { text = "" }
    }

    private var scheduleSheet: some View {
        NavigationStack {
            Form {
                DatePicker("Send at", selection: $scheduleDate, in: scheduleBounds)
                    .disabled(scheduling)
                if scheduling {
                    ProgressView()
                } else if let scheduleError {
                    Text(LocalizedStringKey(scheduleError)).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Schedule SMS")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { showingSchedule = false }.disabled(scheduling)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Schedule SMS", action: requestSchedule)
                        .disabled(scheduling || relay.smsScheduleBusy || !relay.canScheduleSMS)
                }
            }
        }
        .interactiveDismissDisabled(scheduling)
    }

    private func requestSchedule() {
        scheduling = true
        scheduleError = nil
        if !relay.scheduleSMS(to: address, body: text, date: scheduleDate, sim: sim, completion: { ok in
            scheduling = false
            if ok {
                text = ""
                showingSchedule = false
                relay.notice = ezText("SMS scheduled on Android.")
                if isNewMessage { sent() }
            } else {
                scheduleError = relay.smsScheduleError
            }
        }) {
            scheduling = false
            scheduleError = "Choose a future time and check the connection to Android."
        }
    }
}

@MainActor
private struct ScheduledSMSList: View {
    @ObservedObject var relay: RelayController
    @Environment(\.dismiss) private var dismiss
    @State private var canceling: ScheduledSMS?

    var body: some View {
        NavigationStack {
            List {
                if let error = relay.smsScheduleError { Text(LocalizedStringKey(error)).foregroundStyle(.secondary) }
                if relay.status != .connected || !relay.canScheduleSMS {
                    Text("Connect to Android and allow Send SMS to view scheduled messages.")
                } else if let items = relay.scheduledSMS {
                    if items.isEmpty { Text("No Scheduled SMS").foregroundStyle(.secondary) }
                    ForEach(items) { item in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(relay.name(for: item.address))
                                Text(item.date, format: .dateTime.month().day().hour().minute())
                                Text(status(for: item.state))
                            }
                            Spacer()
                            if item.state == "scheduled" {
                                Button("Cancel SMS", role: .destructive) { canceling = item }
                                    .buttonStyle(.borderless)
                                    .disabled(relay.smsScheduleBusy)
                            }
                        }
                    }
                }
                if relay.smsScheduleBusy { ProgressView() }
            }
            .navigationTitle("Scheduled SMS")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Done") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button { relay.refreshScheduledSMS() } label: { Label("Refresh", systemImage: "arrow.clockwise") }
                        .disabled(!relay.canScheduleSMS || relay.smsScheduleBusy)
                }
            }
            .confirmationDialog("Cancel Scheduled SMS?", isPresented: Binding(
                get: { canceling != nil }, set: { if !$0 { canceling = nil } }
            ), titleVisibility: .visible, presenting: canceling) { item in
                Button("Cancel SMS", role: .destructive) { relay.cancelScheduledSMS(item.id) }
                Button("Keep SMS", role: .cancel) {}
            }
        }
        .onAppear { relay.refreshScheduledSMS() }
        .onDisappear { relay.stopWatchingScheduledSMS() }
    }

    private func status(for state: String) -> LocalizedStringKey {
        switch state {
        case "scheduled": "Scheduled"
        case "sending": "Sending…"
        case "sent": "Sent"
        case "failed": "Failed"
        case "canceled": "Canceled"
        default: "Unconfirmed"
        }
    }
}
