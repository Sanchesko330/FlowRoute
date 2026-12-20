package dev.flowroute.app.data

fun parseWireGuardList(raw: String): List<String> =
    raw.split(',', ';', ' ', '\t', '\n', '\r')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

fun isWireGuardIpLiteral(value: String): Boolean = isIpv4Literal(value) || isIpv6Literal(value)

fun isWireGuardCidr(value: String): Boolean {
    val slash = value.indexOf('/')
    if (slash <= 0 || slash != value.lastIndexOf('/')) return false
    val ip = value.substring(0, slash)
    val prefixText = value.substring(slash + 1)
    if (prefixText.isEmpty() || prefixText.length > 3 || !prefixText.all { it.isDigit() }) return false
    if (prefixText.length > 1 && prefixText.startsWith('0')) return false
    val prefix = prefixText.toIntOrNull() ?: return false
    return when {
        isIpv4Literal(ip) -> prefix in 0..32
        isIpv6Literal(ip) -> prefix in 0..128
        else -> false
    }
}

private fun isIpv4Literal(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
            (part.length == 1 || !part.startsWith('0')) && part.toInt() <= 255
    }
}

private fun isIpv6Literal(value: String): Boolean {
    if (!value.contains(':')) return false
    if (value.length > 45 || value.contains(":::")) return false
    val doubleColon = value.indexOf("::")
    if (doubleColon >= 0) {
        if (value.indexOf("::", doubleColon + 1) >= 0) return false
    } else if (value.count { it == ':' } != 7) {
        return false
    }
    val rawParts = if (doubleColon >= 0) {
        val left = value.substring(0, doubleColon)
        val right = value.substring(doubleColon + 2)
        buildList {
            if (left.isNotEmpty()) addAll(left.split(':'))
            if (right.isNotEmpty()) addAll(right.split(':'))
        }
    } else {
        value.split(':')
    }
    var groups = 0
    rawParts.forEachIndexed { index, part ->
        if (part.contains('.')) {
            if (index != rawParts.lastIndex || !isIpv4Literal(part)) return false
            groups += 2
        } else {
            if (part.isEmpty() || part.length > 4 || !part.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return false
            groups += 1
        }
    }
    return if (doubleColon >= 0) groups <= 7 else groups == 8
}
