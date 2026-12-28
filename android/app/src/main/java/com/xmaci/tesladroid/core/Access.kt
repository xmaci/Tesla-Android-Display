package com.xmaci.tesladroid.core

/**
 * Who may talk to the phone's car server. The browser says which page a request comes from (Origin) and which name it
 * used (Host): only our own page counts. Without this any site open in the car's browser could connect and start apps
 * or touch the screen (audit 28.12).
 */
object Access {
    private val HOSTS = setOf(Prefs.CAR_IP, "${Prefs.CAR_IP}.sslip.io", "${Prefs.CAR_IP}.nip.io", "localhost", "127.0.0.1", "[::1]")

    private fun name(hostPort: String) = (if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')).trimEnd('.').lowercase()

    /** Host header: none (not a browser) or ours. A foreign name pointing at 7.7.7.8 is refused. */
    fun hostOk(host: String?) = host.isNullOrBlank() || name(host.trim()) in HOSTS

    /** Origin header: none (same page or not a browser) or our page. «null» (a data: page, a sandboxed frame) is not ours. */
    fun originOk(origin: String?): Boolean {
        val o = origin?.trim() ?: return true
        return o.startsWith("http://") && name(o.substring(7)) in HOSTS
    }

    fun isTesla(userAgent: String?) = userAgent != null && (userAgent.contains("Tesla") || userAgent.contains("QtCarBrowser"))

    /** The Tesla's page is open: another device on the hotspot (a passenger's phone) does not take its place. */
    fun taken(carOpen: Boolean, carIsTesla: Boolean, carIp: String, ip: String, userAgent: String?) =
        carOpen && carIsTesla && ip != carIp && !isTesla(userAgent)
}
