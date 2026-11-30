package dev.flowroute.app.core

object QwdttDnsPolicy {
    fun argument(availableServers: List<String>): String {
        val servers = availableServers.map(String::trim).filter(String::isNotEmpty).distinct()
        require(servers.isNotEmpty()) { "Нет доступных DNS-серверов" }
        return "custom:${servers.joinToString(",")}"
    }
}
