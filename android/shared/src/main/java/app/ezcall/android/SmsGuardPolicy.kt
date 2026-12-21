package app.ezcall.android

import java.util.concurrent.atomic.AtomicReference

/** Host-provided local policy lookup. Senders are passed already normalized as sender keys. */
interface SmsGuardPolicyStore {
    fun isBlacklisted(senderKey: String): Boolean
    fun isWhitelisted(senderKey: String): Boolean

    companion object {
        val EMPTY: SmsGuardPolicyStore = object : SmsGuardPolicyStore {
            override fun isBlacklisted(senderKey: String) = false
            override fun isWhitelisted(senderKey: String) = false
        }
    }
}

/**
 * Immutable snapshot policy used by tests, background tasks and hosts that already hold local
 * sets in memory. Updates replace the snapshot atomically so classification stays race-free.
 */
class MutableSmsGuardPolicyStore(
    blacklist: Iterable<String> = emptyList(),
    whitelist: Iterable<String> = emptyList(),
) : SmsGuardPolicyStore {
    private val keys = AtomicReference(PolicyKeys(normalize(blacklist), normalize(whitelist)))

    override fun isBlacklisted(senderKey: String): Boolean = senderKey.isNotEmpty() && senderKey in keys.get().blacklist
    override fun isWhitelisted(senderKey: String): Boolean = senderKey.isNotEmpty() && senderKey in keys.get().whitelist

    fun replace(blacklist: Iterable<String>, whitelist: Iterable<String>) {
        synchronized(this) { keys.set(PolicyKeys(normalize(blacklist), normalize(whitelist))) }
    }

    fun blacklist(sender: String) { add(true, sender) }
    fun whitelist(sender: String) { add(false, sender) }
    fun removeBlacklist(sender: String) { remove(true, sender) }
    fun removeWhitelist(sender: String) { remove(false, sender) }

    @Synchronized
    private fun add(toBlacklist: Boolean, sender: String) {
        val key = SmsGuardText.normalizeSender(sender)
        if (key.isEmpty()) return
        val current = keys.get()
        keys.set(if (toBlacklist) current.copy(blacklist = current.blacklist + key) else current.copy(whitelist = current.whitelist + key))
    }

    @Synchronized
    private fun remove(fromBlacklist: Boolean, sender: String) {
        val key = SmsGuardText.normalizeSender(sender)
        if (key.isEmpty()) return
        val current = keys.get()
        keys.set(
            if (fromBlacklist) current.copy(blacklist = current.blacklist - key)
            else current.copy(whitelist = current.whitelist - key)
        )
    }

    private data class PolicyKeys(val blacklist: Set<String>, val whitelist: Set<String>)

    companion object {
        private fun normalize(values: Iterable<String>): Set<String> =
            values.mapTo(HashSet()) { SmsGuardText.normalizeSender(it) }.apply { remove("") }
    }
}

/** Immutable policy snapshot convenience wrapper. */
class SnapshotSmsGuardPolicyStore(
    blacklist: Set<String> = emptySet(),
    whitelist: Set<String> = emptySet(),
) : SmsGuardPolicyStore {
    private val blacklist = blacklist.mapTo(HashSet()) { SmsGuardText.normalizeSender(it) }.apply { remove("") }
    private val whitelist = whitelist.mapTo(HashSet()) { SmsGuardText.normalizeSender(it) }.apply { remove("") }
    override fun isBlacklisted(senderKey: String) = senderKey in blacklist
    override fun isWhitelisted(senderKey: String) = senderKey in whitelist
}
