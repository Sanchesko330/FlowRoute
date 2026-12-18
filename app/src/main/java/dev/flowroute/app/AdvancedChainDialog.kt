package dev.flowroute.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.flowroute.app.data.AppSettings
import dev.flowroute.app.data.BalanceStrategy
import dev.flowroute.app.data.ChainPoolPolicy
import dev.flowroute.app.data.ServerNode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdvancedChainDialog(
    settings: AppSettings,
    servers: List<ServerNode>,
    onDismiss: () -> Unit,
    onSave: (AppSettings) -> Unit,
) {
    val enabledServers = remember(servers) { servers.filter { it.enabled }.sortedBy { it.name.lowercase() } }
    var enabled by remember { mutableStateOf(settings.strategy == BalanceStrategy.CHAIN) }
    var autoRotate by remember { mutableStateOf(settings.chainAutoRotate) }
    var exitId by remember { mutableStateOf(settings.chainExitId) }
    var entryIds by remember { mutableStateOf(settings.chainEntryIds) }
    var exitExpanded by remember { mutableStateOf(false) }
    val previousStrategy = if (settings.strategy != BalanceStrategy.CHAIN) settings.strategy
        else settings.chainPreviousStrategy.takeUnless { it == BalanceStrategy.CHAIN } ?: BalanceStrategy.ROUND_ROBIN

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Цепочка серверов") },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Несколько входов передают трафик в один фиксированный выход. Внешний IP остаётся постоянным.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Использовать цепочку", fontWeight = FontWeight.SemiBold)
                        Text("Заменяет текущую стратегию VLESS", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = enabled, onCheckedChange = {
                        enabled = it
                        if (it && exitId == null) exitId = enabledServers.firstOrNull()?.id
                    })
                }
                if (enabled) {
                    if (enabledServers.size < 2) {
                        Text(
                            "Для цепочки нужны минимум два включённых сервера в активной группе.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ExposedDropdownMenuBox(expanded = exitExpanded, onExpandedChange = { exitExpanded = it }) {
                        OutlinedTextField(
                            value = enabledServers.firstOrNull { it.id == exitId }?.name ?: "Выберите сервер",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Фиксированный выход") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(exitExpanded) },
                            modifier = Modifier.menuAnchor().fillMaxWidth(),
                        )
                        ExposedDropdownMenu(expanded = exitExpanded, onDismissRequest = { exitExpanded = false }) {
                            enabledServers.forEach { server ->
                                DropdownMenuItem(text = { Text(server.name) }, onClick = {
                                    exitId = server.id
                                    entryIds = entryIds.filterNot { it == server.id }
                                    exitExpanded = false
                                })
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Автоматический пул", fontWeight = FontWeight.SemiBold)
                            Text(
                                "До ${ChainPoolPolicy.MAX_ENTRIES} входов, периодическая замена части серверов",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = autoRotate, onCheckedChange = { autoRotate = it })
                    }
                    if (!autoRotate) {
                        Text("Входные серверы", fontWeight = FontWeight.SemiBold)
                        enabledServers.filterNot { it.id == exitId }.forEach { server ->
                            val selected = server.id in entryIds
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = selected,
                                    enabled = selected || entryIds.size < ChainPoolPolicy.MAX_ENTRIES,
                                    onCheckedChange = { checked ->
                                        entryIds = if (checked) entryIds + server.id else entryIds - server.id
                                    },
                                )
                                Column(Modifier.padding(start = 4.dp)) {
                                    Text(server.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        server.host,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (entryIds.isEmpty()) {
                            Text(
                                "Если ничего не выбрано, будет использован первый доступный вход.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        "Изменения применятся при следующем подключении. Sticky session в этом режиме не используется.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !enabled || enabledServers.size >= 2,
                onClick = {
                    val updated = settings.copy(
                        strategy = if (enabled) BalanceStrategy.CHAIN else previousStrategy,
                        chainExitId = exitId,
                        chainEntryIds = entryIds,
                        chainAutoRotate = autoRotate,
                        chainPreviousStrategy = previousStrategy,
                    )
                    onSave(if (enabled) ChainPoolPolicy.resolve(updated, enabledServers) else updated)
                },
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
