package dev.flowroute.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.flowroute.app.core.FlowRouteVpnService
import dev.flowroute.app.data.*
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun ModeSelector(mode: ConnectionMode, onSelect: (ConnectionMode) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth.value / LocalDensity.current.fontScale < 158f
        val choices: @Composable (Modifier) -> Unit = { buttonModifier ->
            ConnectionMode.entries.forEach { option ->
                val current = option == mode
                TextButton(
                    onClick = { onSelect(option) },
                    modifier = buttonModifier.heightIn(min = 48.dp).semantics { selected = current },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 2.dp),
                    colors = ButtonDefaults.textButtonColors(containerColor = if (current) Mint else Color.Transparent,
                        contentColor = if (current) Ink else SecondaryText),
                ) { Text(option.title, fontWeight = FontWeight.SemiBold) }
            }
        }
        val panel = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Ink).padding(4.dp)
        if (stack) Column(panel) { choices(Modifier.fillMaxWidth()) }
        else Row(panel) { choices(Modifier.weight(1f)) }
    }
}

@Composable
internal fun ConnectionHero(
    state: AppState,
    status: VpnStatus,
    main: RoutingChannel?,
    qwdtt: QwdttRuntimeState,
    connectedAt: Long,
    onToggle: () -> Unit,
    onSelect: (ConnectionMode) -> Unit,
) {
    val group = state.activeGroup()
    val mode = group?.mode ?: ConnectionMode.VLESS
    val hasBackup = group != null && state.qwdttConfigs.any { it.groupId == group.id }
    val servers = FailoverPolicy.monitoredServers(state)
    val connected = status == VpnStatus.CONNECTED
    val profiles = state.settings.profilesEnabled
    val canConnect = if (mode == ConnectionMode.QWDTT) hasBackup else profiles ||
        state.activeServers().any { it.enabled } || state.settings.regionProfile == RegionRouteProfile.ALL_DIRECT
    val offline = connected && (FailoverPolicy.noUsableChannel(state, main) ||
        (main == RoutingChannel.QWDTT && qwdtt.status != QwdttStatus.CONNECTED))
    val retrying = connected && main == RoutingChannel.VLESS && !profiles && !offline &&
        servers.isNotEmpty() && servers.all { it.failedChecks > 0 }
    val accent = when {
        retrying -> Color(0xFFFFCB79)
        offline || status == VpnStatus.ERROR || status == VpnStatus.BLOCKED -> Color(0xFFFF9999)
        status == VpnStatus.CONNECTING -> Color(0xFF86B5FF)
        else -> Mint
    }
    val title = when (status) {
        VpnStatus.DISCONNECTED -> if (canConnect) "Готов к подключению" else "Нужна настройка"
        VpnStatus.CONNECTING -> "Подключение…"
        VpnStatus.BLOCKED -> "Трафик заблокирован"
        VpnStatus.ERROR -> "Ошибка подключения"
        VpnStatus.CONNECTED -> when {
            offline -> "Нет связи"
            retrying -> "Проверяем связь"
            main == null -> "Смена канала…"
            profiles -> "Профили активны"
            main == RoutingChannel.QWDTT && mode == ConnectionMode.AUTO -> "Резерв · QWDTT"
            else -> "Подключено · ${main.title}"
        }
    }
    val elapsed by produceState(0L, connectedAt, connected) {
        while (connected && connectedAt > 0) {
            value = (System.currentTimeMillis() - connectedAt) / 1000
            delay(1000)
        }
    }
    val subtitle = when {
        !canConnect -> "Добавьте сервер в разделе «Группы»"
        qwdtt.status in setOf(QwdttStatus.CHECKING_DNS, QwdttStatus.CHECKING_VK, QwdttStatus.STARTING) -> "Подключаем QWDTT…"
        qwdtt.status == QwdttStatus.ERROR -> qwdtt.detail
        retrying -> "Повторная проверка VLESS"
        profiles -> "Для приложений действуют маршруты профилей"
        mode == ConnectionMode.AUTO && main == RoutingChannel.QWDTT -> "Проверяем восстановление VLESS"
        mode == ConnectionMode.AUTO -> "VLESS с резервом QWDTT"
        mode == ConnectionMode.VLESS -> "Только VLESS"
        else -> "Только QWDTT"
    }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (group != null) ModeSelector(mode, onSelect)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth.value / LocalDensity.current.fontScale < 310f
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(title, style = if (stacked) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = SecondaryText)
                        if (connected && stacked) Text(formatElapsed(elapsed), color = accent)
                    }
                    if (connected && !stacked) Text(formatElapsed(elapsed), color = accent, fontWeight = FontWeight.Medium)
                }
            }
            Button(onClick = onToggle, enabled = canToggleVpn(status, canConnect),
                shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Ink)) {
                if (status == VpnStatus.CONNECTING) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.PowerSettingsNew, null)
                Spacer(Modifier.width(8.dp))
                Text(when (status) {
                    VpnStatus.CONNECTED, VpnStatus.BLOCKED -> "Отключить"
                    VpnStatus.CONNECTING -> "Подключение…"
                    else -> "Подключить"
                }, fontWeight = FontWeight.Bold)
            }
            val speeds by FlowRouteVpnService.speeds.collectAsStateWithLifecycle()
            val latency by FlowRouteVpnService.qwdttLatency.collectAsStateWithLifecycle()
            val vless = servers.filter { it.available == true && it.failedChecks == 0 }
            val delayMs = if (main == RoutingChannel.QWDTT) latency else vless.mapNotNull { it.latencyMs }.minOrNull()
            val largeText = LocalDensity.current.fontScale > 1.2f
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat("↓ Приём", if (connected) formatBytes(speeds.values.sumOf { it.downlink }) + "/с" else "—")
                Stat("↑ Отдача", if (connected) formatBytes(speeds.values.sumOf { it.uplink }) + "/с" else "—")
            }
            HorizontalDivider(color = PanelLight)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(if (largeText) "VLESS" else "VLESS · доступны", if (mode == ConnectionMode.QWDTT || servers.isEmpty() || servers.all { it.available == null }) "—" else "${vless.size} из ${servers.size}")
                Stat(if (largeText) "Задержка" else if (main == RoutingChannel.QWDTT) "Задержка QWDTT" else "Мин. задержка VLESS",
                    if (connected && delayMs != null && !offline) "$delayMs мс" else "—")
            }
        }
    }
}

@Composable
private fun RowScope.Stat(label: String, value: String) {
    Column(Modifier.weight(1f)) {
        Text(label, color = SecondaryText, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun SwitchHistory() {
    val events by FlowRouteVpnService.switches.collectAsStateWithLifecycle()
    if (events.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("История переключений", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            events.asReversed().take(if (expanded) events.size else 3).forEach {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(it.take(8), color = Mint, style = MaterialTheme.typography.bodySmall)
                    Text(it.drop(10), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (events.size > 3) TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Свернуть" else "Все события (${events.size})")
            }
        }
    }
}

internal fun canToggleVpn(status: VpnStatus, canConnect: Boolean): Boolean =
    status == VpnStatus.CONNECTED || status == VpnStatus.BLOCKED || (canConnect && status != VpnStatus.CONNECTING)

internal fun formatElapsed(totalSeconds: Long): String {
    val s = totalSeconds.coerceAtLeast(0L)
    val hours = s / 3600
    val minutes = (s % 3600) / 60
    val seconds = s % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
}
