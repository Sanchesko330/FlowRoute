package dev.flowroute.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.flowroute.app.data.AppSettings
import dev.flowroute.app.data.ProfilePart
import dev.flowroute.app.data.ProfilePartType
import dev.flowroute.app.data.RoutingProfile
import dev.flowroute.app.data.WireGuardConfig
import dev.flowroute.app.data.ServerGroup
import dev.flowroute.app.data.ServerNode
import java.util.UUID

@Composable
fun ProfilesDialog(
    settings: AppSettings,
    groups: List<ServerGroup>,
    servers: List<ServerNode>,
    wireguardConfigs: List<WireGuardConfig>,
    onDismiss: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSaveProfile: (RoutingProfile) -> Unit,
    onDeleteProfile: (String) -> Unit,
) {
    var editing by remember { mutableStateOf<RoutingProfile?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Профили") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingSwitch(
                    "Режим профилей",
                    "Каждому приложению назначается свой профиль-цепочка. Приложения без профиля обходят VPN.",
                    settings.profilesEnabled,
                ) { onSetEnabled(it) }
                Text(
                    "Профиль — это цепочка из одной или нескольких частей: QWDTT, VLESS-сервер или группа серверов. " +
                        "В многозвенной цепочке QWDTT может быть только первым звеном, группы допустимы только как единственная часть. " +
                        "Если любое звено недоступно, трафик приложения блокируется.",
                    color = SecondaryText,
                    style = MaterialTheme.typography.bodySmall,
                )
                HorizontalDivider()
                if (settings.profiles.isEmpty()) {
                    Text("Профилей пока нет", color = SecondaryText, style = MaterialTheme.typography.bodySmall)
                }
                settings.profiles.forEach { profile ->
                    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = PanelLight)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Text(
                                    profile.parts.joinToString(" → ") { partLabel(it, groups, servers, wireguardConfigs) },
                                    color = Mint,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            IconButton(onClick = { editing = profile; showEditor = true }) { Icon(Icons.Rounded.Edit, "Изменить") }
                            IconButton(onClick = { onDeleteProfile(profile.id) }) { Icon(Icons.Rounded.DeleteOutline, "Удалить") }
                        }
                    }
                }
                OutlinedButton(onClick = { editing = null; showEditor = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Add, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Добавить профиль")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
    )
    if (showEditor) ProfileEditorDialog(
        initial = editing,
        groups = groups,
        servers = servers,
        wireguardConfigs = wireguardConfigs,
        onDismiss = { showEditor = false },
        onSave = { profile -> onSaveProfile(profile); showEditor = false },
    )
}

internal fun profileStructureError(parts: List<ProfilePart>): String? = when {
    parts.any { it.type != ProfilePartType.QWDTT && it.id.isBlank() } ->
        "Выберите сервер, конфиг или группу для каждого звена"
    parts.withIndex().any { (index, part) -> part.type == ProfilePartType.QWDTT && index != 0 } ->
        "QWDTT может быть только первым звеном цепочки"
    parts.size > 1 && parts.any { it.type == ProfilePartType.GROUP } ->
        "Группа серверов должна быть единственным звеном профиля"
    else -> null
}

@Composable
fun ProfileEditorDialog(
    initial: RoutingProfile?,
    groups: List<ServerGroup>,
    servers: List<ServerNode>,
    wireguardConfigs: List<WireGuardConfig>,
    onDismiss: () -> Unit,
    onSave: (RoutingProfile) -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var parts by remember { mutableStateOf(initial?.parts.orEmpty()) }
    var addingType by remember { mutableStateOf(false) }
    var tunnelPrivateNetworks by remember { mutableStateOf(initial?.tunnelPrivateNetworks ?: false) }
    var backup by remember { mutableStateOf(initial?.allowQwdttBackup == true) }
    val supportsBackup = parts.singleOrNull()?.type in setOf(ProfilePartType.SERVER, ProfilePartType.GROUP)
    val structureError = profileStructureError(parts)
    val valid = name.isNotBlank() && parts.isNotEmpty() && structureError == null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Новый профиль" else "Профиль: ${initial.name}") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                SettingSwitch(
                    "Локальные адреса через профиль",
                    "Заворачивать частные и локальные адреса (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 127.0.0.0/8 и др.) в маршрут профиля вместо прямого выхода.",
                    tunnelPrivateNetworks,
                ) { tunnelPrivateNetworks = it }
                if (supportsBackup) SettingSwitch("Резерв QWDTT",
                    "В режиме «Авто» разрешить переход на QWDTT активной группы при отказе этого маршрута.",
                    backup) { backup = it }
                Text("Цепочка (сверху вниз)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                if (parts.isEmpty()) Text("Добавьте хотя бы одно звено", color = SecondaryText, style = MaterialTheme.typography.bodySmall)
                else if (structureError != null) Text(structureError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                parts.forEachIndexed { index, part ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${index + 1}. ${part.type.title}", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        IconButton(
                            onClick = { if (index > 0) parts = parts.toMutableList().also { list -> val moved = list.removeAt(index); list.add(index - 1, moved) } },
                            enabled = index > 0,
                        ) { Icon(Icons.Rounded.ArrowUpward, "Выше") }
                        IconButton(
                            onClick = { if (index < parts.lastIndex) parts = parts.toMutableList().also { list -> val moved = list.removeAt(index); list.add(index + 1, moved) } },
                            enabled = index < parts.lastIndex,
                        ) { Icon(Icons.Rounded.ArrowDownward, "Ниже") }
                        IconButton(onClick = { parts = parts.toMutableList().also { it.removeAt(index) } }) { Icon(Icons.Rounded.Close, "Убрать") }
                    }
                    if (part.type != ProfilePartType.QWDTT) PartTargetDropdown(
                        part = part,
                        options = when (part.type) {
                            ProfilePartType.SERVER -> servers.map { it.id to it.name }
                            ProfilePartType.WIREGUARD -> wireguardConfigs.map { it.id to it.name }
                            else -> groups.map { it.id to it.name }
                        },
                        onPick = { id -> parts = parts.toMutableList().also { it[index] = part.copy(id = id) } },
                    )
                }
                Box {
                    OutlinedButton(onClick = { addingType = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Add, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Добавить звено")
                    }
                    DropdownMenu(expanded = addingType, onDismissRequest = { addingType = false }) {
                        ProfilePartType.entries.forEach { type ->
                            DropdownMenuItem(
                                text = { Text(type.title) },
                                onClick = { parts = parts + ProfilePart(type); addingType = false },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(RoutingProfile(initial?.id ?: UUID.randomUUID().toString(), name.trim(), parts.toList(), tunnelPrivateNetworks = tunnelPrivateNetworks, allowQwdttBackup = supportsBackup && backup)) }, enabled = valid) {
                Text("Сохранить")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PartTargetDropdown(part: ProfilePart, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = options.firstOrNull { it.first == part.id }?.second ?: "Выберите…",
            onValueChange = {},
            readOnly = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor().fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodySmall,
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick = { onPick(id); expanded = false })
            }
        }
    }
}

private fun partLabel(part: ProfilePart, groups: List<ServerGroup>, servers: List<ServerNode>, wireguardConfigs: List<WireGuardConfig>): String = when (part.type) {
    ProfilePartType.QWDTT -> "QWDTT"
    ProfilePartType.SERVER -> servers.firstOrNull { it.id == part.id }?.name ?: "сервер не найден"
    ProfilePartType.WIREGUARD -> wireguardConfigs.firstOrNull { it.id == part.id }?.name ?: "конфиг не найден"
    ProfilePartType.GROUP -> groups.firstOrNull { it.id == part.id }?.name ?: "группа не найдена"
}