package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.ezcall.shared.R as SharedR

@SuppressLint("MissingPermission")
internal class SenderSim(context: Context) {
    private val preferences = context.getSharedPreferences("sender_sim", Context.MODE_PRIVATE)
    val configured = SimRoutes.subscriptionID(preferences.getInt("subscription", -1))
    private val subscriptions = if (context.hasPermission(permission.READ_PHONE_STATE)) runCatching {
        context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
    }.getOrDefault(emptyList()) else emptyList()

    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val systemSms = runCatching { SubscriptionManager.getDefaultSmsSubscriptionId() }
        .getOrNull()?.let(SimRoutes::subscriptionID)
    @Suppress("DEPRECATION")
    private val accounts = if (subscriptions.isEmpty()) emptyMap() else runCatching {
        val handles = telecom.callCapablePhoneAccounts
        val matched = if (Build.VERSION.SDK_INT >= 30) {
            handles.mapNotNull { handle ->
                runCatching { telephony.getSubscriptionId(handle) }.getOrNull()
                    ?.let(SimRoutes::subscriptionID)?.let { it to handle }
            }
        } else {
            matchLegacySimAccounts(
                subscriptions.map { it.subscriptionId to PhoneNumberUtils.normalizeNumber(it.number.orEmpty()) },
                handles.mapNotNull { handle ->
                    val account = runCatching { telecom.getPhoneAccount(handle) }.getOrNull() ?: return@mapNotNull null
                    val address = account.subscriptionAddress ?: return@mapNotNull null
                    if (!account.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) ||
                        address.scheme != PhoneAccount.SCHEME_TEL) return@mapNotNull null
                    PhoneNumberUtils.normalizeNumber(address.schemeSpecificPart.orEmpty()) to handle
                }
            )
        }
        val active = subscriptions.mapTo(mutableSetOf()) { it.subscriptionId }
        matched.toMap().filterKeys { it in active }
    }.getOrDefault(emptyMap())

    private val systemCall = runCatching { telecom.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL) }

    val routes = SimRoutes(
        subscriptions.sortedBy { it.simSlotIndex }.mapNotNull {
            val id = SimRoutes.subscriptionID(it.subscriptionId) ?: return@mapNotNull null
            val slot = it.simSlotIndex + 1
            val name = it.displayName?.toString().orEmpty().trim().take(48)
            val label = context.ezcallContext().getString(SharedR.string.ez_sim_slot, slot)
            SimLine(id, if (name.isBlank() || name.equals(label, ignoreCase = true)) label else "$label · $name", id in accounts)
        },
        systemCall.getOrNull()
            ?.let { account -> accounts.entries.firstOrNull { it.value == account }?.key },
        systemSms.takeIf { id -> subscriptions.any { it.subscriptionId == id } },
        configured,
        accounts.size > 1 && configured?.let(accounts::containsKey) != true &&
            systemCall.isSuccess && systemCall.getOrNull() == null
    )

    @Suppress("DEPRECATION")
    private fun modemCount() = if (Build.VERSION.SDK_INT >= 30) telephony.activeModemCount else telephony.phoneCount

    fun hasMultipleModems() = runCatching {
        (if (Build.VERSION.SDK_INT >= 30) telephony.supportedModemCount else modemCount()) > 1
    }.getOrDefault(false)

    fun setDefault(id: Int?) {
        preferences.edit().putInt("subscription", id ?: -1).apply()
    }

    fun callAccount(id: Int): PhoneAccountHandle? = accounts[id]

    fun resolve(request: Any?, calls: Boolean): Int? {
        val target = if (request == null) routes.default(calls) else requireNotNull(SimRoutes.subscriptionID(request))
        if (target != null) {
            require(routes.available(calls).any { it.id == target })
            return target
        }
        require(if (calls) !routes.requiresCallSelection else routes.available(false).size <= 1)
        if (calls || subscriptions.isNotEmpty()) return null
        return systemSms.also {
            require(it != null || runCatching { modemCount() <= 1 }.getOrDefault(true))
        }
    }
}

// Older Android versions only expose the line number on a Telecom account, when the carrier supplies it.
internal fun <T> matchLegacySimAccounts(lines: List<Pair<Int, String>>, handles: List<Pair<String, T>>): List<Pair<Int, T>> =
    lines.mapNotNull { (id, number) ->
        val digits = number.removePrefix("+")
        if (digits.length !in 7..15 || digits.any { it !in '0'..'9' } ||
            lines.count { it.second == number } != 1) return@mapNotNull null
        handles.singleOrNull { it.first == number }?.let { id to it.second }
    }
