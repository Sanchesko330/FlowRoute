package dev.flowroute.app

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import dev.flowroute.app.data.WireGuardConfig
import dev.flowroute.app.data.WireGuardPeer
import dev.flowroute.app.data.isWireGuardCidr
import dev.flowroute.app.data.isWireGuardIpLiteral
import dev.flowroute.app.data.parseWireGuardList
import java.util.UUID

@Composable
fun WireGuardDialog(
    configs: List<WireGuardConfig>,
    onDismiss: () -> Unit,
    onSave: (WireGuardConfig) -> Unit,
    onDelete: (String) -> Unit,
) {
    var editing by remember { mutableStateOf<WireGuardConfig?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("WireGuard") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Конфиги WireGuard используются звеньями цепочек в профилях. Ключи хранятся в настройках приложения на устройстве.",
                    color = SecondaryText,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (configs.isEmpty()) {
                    Text("Конфигов пока нет", color = SecondaryText, style = MaterialTheme.typography.bodySmall)
                }
                configs.forEach { config ->
                    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = PanelLight)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(config.name, fontWeight = FontWeight.SemiBold)
                                Text(
                                    config.peers.firstOrNull()?.endpoint.orEmpty(),
                                    color = Mint,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { editing = config; showEditor = true }) { Icon(Icons.Rounded.Edit, "Изменить") }
                            IconButton(onClick = { onDelete(config.id) }) { Icon(Icons.Rounded.DeleteOutline, "Удалить") }
                        }
                    }
                }
                OutlinedButton(onClick = { editing = null; showEditor = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Add, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Добавить конфиг")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
    )
    if (showEditor) WireGuardConfigEditorDialog(
        initial = editing,
        onDismiss = { showEditor = false },
        onSave = { config -> onSave(config); showEditor = false },
    )
}

@Composable
private fun WireGuardConfigEditorDialog(
    initial: WireGuardConfig?,
    onDismiss: () -> Unit,
    onSave: (WireGuardConfig) -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var secretKey by remember { mutableStateOf(initial?.secretKey.orEmpty()) }
    var address by remember { mutableStateOf(initial?.address.orEmpty()) }
    var dns by remember { mutableStateOf(initial?.dns?.joinToString(", ").orEmpty()) }
    var publicKey by remember { mutableStateOf(initial?.peers?.firstOrNull()?.publicKey.orEmpty()) }
    var endpoint by remember { mutableStateOf(initial?.peers?.firstOrNull()?.endpoint.orEmpty()) }
    var allowedIPs by remember {
        mutableStateOf(
            initial?.peers?.firstOrNull()?.allowedIPs?.takeIf { it.isNotEmpty() }?.joinToString(", ")
                ?: "0.0.0.0/0, ::/0"
        )
    }
    val dnsList = parseWireGuardList(dns)
    val allowedIPsList = parseWireGuardList(allowedIPs)
    val dnsValid = dnsList.all(::isWireGuardIpLiteral)
    val allowedIPsValid = allowedIPsList.all(::isWireGuardCidr)
    val valid = name.isNotBlank() && secretKey.isNotBlank() && address.isNotBlank() &&
        publicKey.isNotBlank() && endpoint.isNotBlank() && dnsValid && allowedIPsValid
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Новый WireGuard-конфиг" else "WireGuard: ${initial.name}") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    secretKey, { secretKey = it },
                    label = { Text("Приватный ключ (PrivateKey)") },
                    placeholder = { Text("base64 или hex") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    address, { address = it },
                    label = { Text("Адрес интерфейса") },
                    placeholder = { Text("10.6.0.2/32") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    dns, { dns = it },
                    label = { Text("DNS-серверы") },
                    placeholder = { Text("1.1.1.1, 1.0.0.1") },
                    isError = dns.isNotBlank() && !dnsValid,
                    supportingText = if (dns.isNotBlank() && !dnsValid) {
                        { Text("Только IP-адреса через запятую") }
                    } else null,
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    publicKey, { publicKey = it },
                    label = { Text("Публичный ключ пира (PublicKey)") },
                    placeholder = { Text("base64") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    endpoint, { endpoint = it },
                    label = { Text("Endpoint пира") },
                    placeholder = { Text("wg.example.com:51820") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    allowedIPs, { allowedIPs = it },
                    label = { Text("Разрешённые IP (AllowedIPs)") },
                    placeholder = { Text("0.0.0.0/0, ::/0") },
                    isError = allowedIPs.isNotBlank() && !allowedIPsValid,
                    supportingText = if (allowedIPs.isNotBlank() && !allowedIPsValid) {
                        { Text("Только CIDR (IP/префикс) через запятую") }
                    } else null,
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val peer = (initial?.peers?.firstOrNull() ?: WireGuardPeer()).copy(
                    publicKey = publicKey.trim(),
                    endpoint = endpoint.trim(),
                    allowedIPs = allowedIPsList,
                )
                val base = initial ?: WireGuardConfig(id = UUID.randomUUID().toString(), name = "")
                onSave(base.copy(
                    name = name.trim(),
                    secretKey = secretKey.trim(),
                    address = address.trim(),
                    dns = dnsList,
                    peers = listOf(peer),
                ))
            }, enabled = valid) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}