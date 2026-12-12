package com.example.usb

import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkInterfaceCandidate(
  val interfaceName: String,
  val displayName: String,
  val ipv4Address: String,
  val isLikelyUsbTether: Boolean,
  val confidenceScore: Int,
  val reason: String
) {
  fun summaryLabel(): String {
    val tag = if (isLikelyUsbTether) "USB Tether" else "Other Interface"
    return "$interfaceName • $ipv4Address ($tag)"
  }
}

/**
 * Enumerates active Android IPv4 network interfaces without hardcoding a single interface name
 * or IP address, ranking probable USB tethering (RNDIS / NCM / USB Ethernet) links first.
 */
object UsbNetworkDiscovery {

  private val USB_NAME_PREFIXES = listOf("rndis", "usb", "ncm", "ecm", "cdc")
  private val EXCLUDED_NAME_PREFIXES = listOf(
    "lo", "rmnet", "ccmni", "pdp", "wwan", "tun", "tap", "ppp", "ipsec", "dummy", "p2p"
  )
  private val WIFI_PREFIXES = listOf("wlan", "swlan", "ap")

  fun discoverCandidates(): List<NetworkInterfaceCandidate> {
    val result = mutableListOf<NetworkInterfaceCandidate>()
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }
      .getOrNull()
      .orEmpty()

    for (iface in interfaces) {
      val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
      if (!up) continue

      val rawName = iface.name.orEmpty()
      val lowerName = rawName.lowercase()
      if (EXCLUDED_NAME_PREFIXES.any { lowerName.startsWith(it) }) continue

      val ipv4s = runCatching { iface.inetAddresses.toList() }.getOrNull().orEmpty()
        .filterIsInstance<Inet4Address>()
        .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }

      for (addr in ipv4s) {
        val ip = addr.hostAddress ?: continue
        val candidate = evaluateInterface(rawName, iface.displayName ?: rawName, ip)
        if (candidate != null) {
          result.add(candidate)
        }
      }
    }

    return result.sortedWith(
      compareByDescending<NetworkInterfaceCandidate> { it.confidenceScore }
        .thenBy { it.interfaceName }
    )
  }

  /**
   * Pure heuristic evaluator (unit-testable across simulated OEM Android interface names).
   */
  fun evaluateInterface(
    interfaceName: String,
    displayName: String,
    ipv4Address: String
  ): NetworkInterfaceCandidate? {
    val lower = interfaceName.lowercase()
    if (EXCLUDED_NAME_PREFIXES.any { lower.startsWith(it) }) return null
    if (!isPrivateIpv4(ipv4Address)) return null

    // Wi-Fi is explicitly NOT used as a fallback for USB mode; mark low score & non-USB.
    if (WIFI_PREFIXES.any { lower.startsWith(it) }) {
      return null
    }

    var score = 0
    var likelyUsb = false
    val reasons = mutableListOf<String>()

    if (USB_NAME_PREFIXES.any { lower.startsWith(it) || lower.contains(it) }) {
      score += 80
      likelyUsb = true
      reasons.add("USB/RNDIS interface name")
    } else if (lower.startsWith("eth")) {
      score += 45
      likelyUsb = true
      reasons.add("USB Ethernet candidate")
    } else {
      score += 15
      reasons.add("Private IPv4 interface")
    }

    // Standard Android USB tethering subnets often use 192.168.42.x or 192.168.x.x / 10.x.x.x
    if (ipv4Address.startsWith("192.168.42.") || ipv4Address.startsWith("192.168.44.")) {
      score += 20
      likelyUsb = true
      reasons.add("Android tether subnet")
    } else if (ipv4Address.startsWith("192.168.") || ipv4Address.startsWith("172.") || ipv4Address.startsWith("10.")) {
      score += 10
    }

    return NetworkInterfaceCandidate(
      interfaceName = interfaceName,
      displayName = displayName,
      ipv4Address = ipv4Address,
      isLikelyUsbTether = likelyUsb,
      confidenceScore = score,
      reason = reasons.joinToString(", ")
    )
  }

  fun bestUsbCandidate(candidates: List<NetworkInterfaceCandidate> = discoverCandidates()): NetworkInterfaceCandidate? {
    return candidates.firstOrNull { it.isLikelyUsbTether }
  }

  fun isInterfaceStillActive(interfaceName: String, ipv4Address: String): Boolean {
    if (ipv4Address == "0.0.0.0") return true
    return discoverCandidates().any {
      it.interfaceName == interfaceName && it.ipv4Address == ipv4Address
    }
  }

  fun isPrivateIpv4(ip: String): Boolean {
    val parts = ip.split('.')
    if (parts.size != 4) return false
    val a = parts[0].toIntOrNull() ?: return false
    val b = parts[1].toIntOrNull() ?: return false
    val c = parts[2].toIntOrNull() ?: return false
    val d = parts[3].toIntOrNull() ?: return false
    if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
    return a == 10 ||
      (a == 172 && b in 16..31) ||
      (a == 192 && b == 168)
  }
}
