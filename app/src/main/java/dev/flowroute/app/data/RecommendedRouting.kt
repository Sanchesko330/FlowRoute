package dev.flowroute.app.data

object RecommendedRouting {
    fun settings(installedApps: List<Pair<String, String>>): AppSettings {
        val blockedApps = BlockedApps.installedMatches(installedApps)
        return AppSettings(
            regionProfile = RegionRouteProfile.BLOCKED_VPN,
            appFilterEnabled = blockedApps.isNotEmpty(),
            appFilterMode = AppFilterMode.INCLUDE_SELECTED,
            selectedApps = blockedApps,
            qwdttRegionProfile = RegionRouteProfile.ALL_VPN,
            qwdttAppFilterEnabled = true,
            qwdttAppFilterMode = AppFilterMode.EXCLUDE_SELECTED,
            qwdttSelectedApps = WhitelistPreset.installedMatches(installedApps),
        )
    }
}
