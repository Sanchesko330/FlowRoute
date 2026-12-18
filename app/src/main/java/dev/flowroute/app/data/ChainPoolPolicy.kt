package dev.flowroute.app.data

import kotlin.random.Random

object ChainPoolPolicy {
    const val MAX_ENTRIES = 6

    fun resolve(settings: AppSettings, servers: List<ServerNode>): AppSettings {
        val enabled = servers.filter { it.enabled }
        if (enabled.size < 2) return settings.copy(chainExitId = null, chainEntryIds = emptyList())
        val candidates = enabled.filter { !settings.autoFailover || it.available != false }.ifEmpty { enabled }
        val exit = enabled.firstOrNull { it.id == settings.chainExitId } ?: candidates.first()
        val availableEntries = candidates.filter { it.id != exit.id }.ifEmpty { enabled.filter { it.id != exit.id } }
        val retained = settings.chainEntryIds.distinct().mapNotNull { id ->
            availableEntries.firstOrNull { it.id == id }
        }.take(MAX_ENTRIES)
        val additions = if (settings.chainAutoRotate) {
            val missing = MAX_ENTRIES - retained.size
            availableEntries.filter { entry -> retained.none { it.id == entry.id } }
                .shuffled(Random(exit.id.hashCode())).take(missing)
        } else {
            availableEntries.filter { entry -> retained.none { it.id == entry.id } }.take(if (retained.isEmpty()) 1 else 0)
        }
        return settings.copy(chainExitId = exit.id, chainEntryIds = (retained + additions).map { it.id })
    }

    fun rotate(entryIds: List<String>, candidateIds: List<String>, exitId: String, random: Random): List<String> {
        val retainedSize = entryIds.distinct().filter { it in candidateIds && it != exitId }.size
        val targetSize = retainedSize.coerceAtMost(MAX_ENTRIES)
        if (targetSize == 0) return emptyList()
        val replacements = (targetSize / 3).coerceAtLeast(1)
        val retained = entryIds.distinct().filter { it in candidateIds && it != exitId }
            .shuffled(random).drop(replacements)
        val additions = candidateIds.filter { it != exitId && it !in retained }.shuffled(random)
        return (retained + additions).distinct().take(targetSize)
    }
}
