package app.ezcall.android

import android.Manifest.permission
import android.os.Build

internal object SharingPermissions {
    fun nearby(sdkInt: Int): Array<String> = if (sdkInt >= Build.VERSION_CODES.S)
        arrayOf(permission.BLUETOOTH_ADVERTISE, permission.BLUETOOTH_CONNECT) else emptyArray()

    fun missing(
        selected: Set<Feature>, includeNearby: Boolean, includeNotifications: Boolean, sdkInt: Int,
        hasPermission: (String) -> Boolean
    ): Array<String> = buildSet {
        selected.forEach { addAll(it.permissions) }
        if (includeNearby) addAll(nearby(sdkInt))
        if (includeNotifications) add(permission.POST_NOTIFICATIONS)
    }.filterNot(hasPermission).toTypedArray()

    fun granted(selected: Set<Feature>, alertsActive: Boolean, hasPermission: (String) -> Boolean): Set<Feature> {
        val granted = selected.filterTo(mutableSetOf()) { it.permissions.any(hasPermission) }
        if (!alertsActive && Feature.CALLS !in granted) granted.removeAll { it.needsCallAlerts }
        return granted
    }
}
