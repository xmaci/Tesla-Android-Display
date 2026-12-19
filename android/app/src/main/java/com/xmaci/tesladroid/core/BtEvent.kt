package com.xmaci.tesladroid.core

/**
 * What a system Bluetooth broadcast means for the linked Tesla. A backup for the companion presence events, which Android
 * did not send after airplane mode on → off (report 19.12 16:16: Bluetooth back, the car connected, no start at all).
 */
object BtEvent {
    const val ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
    const val ACL_DISCONNECTED = "android.bluetooth.device.action.ACL_DISCONNECTED"
    const val STATE_CHANGED = "android.bluetooth.adapter.action.STATE_CHANGED"
    const val STATE_OFF = 10
    const val STATE_TURNING_OFF = 13

    enum class Kind { HERE, GONE }

    fun decide(action: String?, deviceMac: String?, carMac: String?, adapterState: Int = -1): Kind? {
        if (carMac.isNullOrBlank()) return null
        return when (action) {
            ACL_CONNECTED -> if (deviceMac.equals(carMac, true)) Kind.HERE else null
            ACL_DISCONNECTED -> if (deviceMac.equals(carMac, true)) Kind.GONE else null
            STATE_CHANGED -> if (adapterState == STATE_OFF || adapterState == STATE_TURNING_OFF) Kind.GONE else null
            else -> null
        }
    }
}
