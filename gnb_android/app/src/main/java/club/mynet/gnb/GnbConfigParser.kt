package club.mynet.gnb

import java.io.File
import java.net.Inet4Address
import java.net.InetAddress

enum class GnbRouteMode(val wireValue: String) {
    RULE("rule"),
    BYPASS_LAN("bypass_lan"),
    GLOBAL("global");

    companion object {
        fun fromString(raw: String?): GnbRouteMode? = when (raw?.trim()?.lowercase()) {
            "rule", "split" -> RULE
            "bypass_lan", "smart", "proxy_split" -> BYPASS_LAN
            "global", "all" -> GLOBAL
            else -> null
        }
    }
}

data class GnbRouteEntry(
    val network: String,
    val prefixLength: Int
)

data class GnbTunSpec(
    val nodeId: Long,
    val localIpv4: String,
    val ipv4PrefixLength: Int,
    val localIpv6: String,
    val mtu: Int,
    val routes: List<GnbRouteEntry>,
    val routeMode: GnbRouteMode,
    val enableIpv6Route: Boolean,
    val dnsServers: List<String>,
    val allowedApps: List<String>,
    val disallowedApps: List<String>,
    val hasDefaultGatewayInRouteConf: Boolean,
    val hasProxyExitInProxyConf: Boolean
)

object GnbConfigParser {

    private val DEFAULT_CLEAN_DNS = listOf("1.1.1.1", "8.8.8.8")

    fun parseAndValidate(confDir: File, modeOverride: GnbRouteMode? = null): GnbTunSpec {
        require(confDir.isDirectory) { "Config directory does not exist: ${confDir.absolutePath}" }

        val nodeConf = File(confDir, "node.conf")
        val routeConf = File(confDir, "route.conf")
        val addressConf = File(confDir, "address.conf")
        require(nodeConf.isFile) { "Missing ${nodeConf.absolutePath}" }
        require(routeConf.isFile) { "Missing ${routeConf.absolutePath}" }
        require(addressConf.isFile) { "Missing ${addressConf.absolutePath}" }

        var nodeId: Long? = null
        var mtu = 1280

        nodeConf.forEachLine { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 2) {
                when (parts[0]) {
                    "nodeid" -> nodeId = parts[1].toLongOrNull()
                    "mtu" -> parts[1].toIntOrNull()?.let { if (it in 576..1500) mtu = it }
                }
            }
        }

        val resolvedNodeId = requireNotNull(nodeId) { "nodeid not found in ${nodeConf.absolutePath}" }

        val privKey = File(confDir, "security/$resolvedNodeId.private")
        require(privKey.isFile) { "Missing private key: ${privKey.absolutePath}" }

        var localIpv4: String? = null
        var localPrefix = 32
        var hasDefaultGw = false
        val extraRoutes = linkedSetOf<GnbRouteEntry>()

        routeConf.forEachLine { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine

            val fields = if (line.contains('|')) {
                line.split('|').map { it.trim() }
            } else {
                line.split('/').map { it.trim() }
            }
            if (fields.size < 3) return@forEachLine

            val rowNodeId = fields[0].toLongOrNull() ?: return@forEachLine
            val ip = fields[1]
            val mask = fields[2]
            val prefix = netmaskToPrefixLength(mask)

            if (rowNodeId == resolvedNodeId) {
                localIpv4 = ip
                localPrefix = prefix
            } else if (isValidIpv4(ip)) {
                if (ip == "0.0.0.0" && prefix == 0) {
                    hasDefaultGw = true
                } else if (prefix in 1..32) {
                    extraRoutes.add(GnbRouteEntry(maskNetwork(ip, prefix), prefix))
                }
            }
        }

        val resolvedIpv4 = requireNotNull(localIpv4) {
            "Local node $resolvedNodeId not found in ${routeConf.absolutePath}"
        }

        // Optional Android-specific VPN policy file: conf/android_vpn.conf
        var fileMode = GnbRouteMode.RULE
        var enableIpv6Route = false
        val dnsList = linkedSetOf<String>()
        val allowedApps = linkedSetOf<String>()
        val disallowedApps = linkedSetOf<String>()

        val androidVpnConf = File(confDir, "android_vpn.conf")
        if (androidVpnConf.isFile) {
            androidVpnConf.forEachLine { raw ->
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEachLine
                val parts = line.split(Regex("[\\s=]+"), limit = 2)
                if (parts.size < 2) return@forEachLine
                val key = parts[0].trim().lowercase()
                val value = parts[1].trim()
                when (key) {
                    "mode" -> GnbRouteMode.fromString(value)?.let { fileMode = it }
                    "ipv6_route" -> enableIpv6Route = value.lowercase() in setOf("on", "true", "1", "yes")
                    "dns" -> value.split(',', ' ').map { it.trim() }.filter { isValidIpv4(it) }.forEach { dnsList.add(it) }
                    "allowed_apps" -> value.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }.forEach { allowedApps.add(it) }
                    "disallowed_apps" -> value.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }.forEach { disallowedApps.add(it) }
                }
            }
        }

        require(!(allowedApps.isNotEmpty() && disallowedApps.isNotEmpty())) {
            "android_vpn.conf cannot specify both allowed_apps and disallowed_apps"
        }

        val resolvedMode = modeOverride ?: fileMode
        val hasProxyExit = parseHasProxyExit(File(confDir, "proxy.conf"))
        val localSubnet = GnbRouteEntry(maskNetwork(resolvedIpv4, localPrefix), localPrefix)
        val allRoutes = linkedSetOf(localSubnet).apply { addAll(extraRoutes) }.toList()
        val resolvedDns = when {
            dnsList.isNotEmpty() -> dnsList.toList()
            resolvedMode == GnbRouteMode.GLOBAL || resolvedMode == GnbRouteMode.BYPASS_LAN || hasProxyExit -> DEFAULT_CLEAN_DNS
            else -> emptyList()
        }

        return GnbTunSpec(
            nodeId = resolvedNodeId,
            localIpv4 = resolvedIpv4,
            ipv4PrefixLength = localPrefix,
            localIpv6 = ipv4ToGnbIpv6(resolvedIpv4),
            mtu = mtu,
            routes = allRoutes,
            routeMode = resolvedMode,
            enableIpv6Route = enableIpv6Route,
            dnsServers = resolvedDns,
            allowedApps = allowedApps.toList(),
            disallowedApps = disallowedApps.toList(),
            hasDefaultGatewayInRouteConf = hasDefaultGw,
            hasProxyExitInProxyConf = hasProxyExit
        )
    }

    private fun parseHasProxyExit(proxyConf: File): Boolean {
        if (!proxyConf.isFile) return false
        var proxyOn = false
        var hasExit = false
        proxyConf.forEachLine { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 2) {
                when (parts[0].lowercase()) {
                    "proxy" -> proxyOn = parts[1].lowercase() in setOf("on", "1", "true", "yes")
                    "exit" -> if (parts[1].isNotBlank()) hasExit = true
                }
            }
        }
        return proxyOn && hasExit
    }

    fun isValidIpv4(ip: String): Boolean {
        return try {
            InetAddress.getByName(ip) is Inet4Address
        } catch (_: Exception) {
            false
        }
    }

    private fun netmaskToPrefixLength(mask: String): Int {
        mask.toIntOrNull()?.let { if (it in 0..32) return it }
        val bytes = InetAddress.getByName(mask).address
        var bits = 0
        for (b in bytes) {
            bits += Integer.bitCount(b.toInt() and 0xFF)
        }
        return bits
    }

    private fun maskNetwork(ip: String, prefix: Int): String {
        val bytes = InetAddress.getByName(ip).address
        val ipInt = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val maskInt = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val netInt = ipInt and maskInt
        return "${(netInt ushr 24) and 0xFF}.${(netInt ushr 16) and 0xFF}.${(netInt ushr 8) and 0xFF}.${netInt and 0xFF}"
    }

    private fun ipv4ToGnbIpv6(ipv4: String): String {
        val bytes = InetAddress.getByName(ipv4).address
        val hi = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val lo = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        return String.format("64:ff9b::%x:%x", hi, lo)
    }
}
