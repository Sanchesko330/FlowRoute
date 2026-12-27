package dev.flowroute.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun HelpScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Назад")
                }
                Column {
                    Text("FLOWROUTE", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text("Справка", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                }
            }
        }
        item {
            Card(
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("С чего начать", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Выберите группу и режим на главном экране. Стратегия балансировки доступна в разделе «Настройки». Затем настройте маршрутизацию и приложения отдельно для VLESS и QWDTT. Для большинства случаев подходит кнопка «Настроить автоматически» на вкладке «Правила».",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        item { HelpSection("Типы подключений", Icons.Rounded.Hub) {
            HelpItem("VLESS", "Основной канал через серверы из активной группы. Поддерживаются отдельные VLESS-конфиги и подписки. Несколько серверов можно объединять балансировкой.")
            HelpItem("QWDTT", "Резервный канал через VK Teams. Можно включить вручную, использовать постоянно или активировать автоматически, когда все VLESS-серверы недоступны. Перед запуском приложение проверяет DNS и доступность VK.")
            HelpItem("Напрямую", "Трафик идёт без VPN-сервера. Это направление можно выбрать правилами для ресурсов РФ, белых списков или отдельных приложений.")
        } }
        item { HelpSection("Стратегии балансировки", Icons.Rounded.Shuffle) {
            HelpItem("По очереди", "Распределяет новые соединения между серверами по кругу. Подходит для равномерного распределения трафика.")
            HelpItem("Случайно", "Выбирает сервер случайным образом для новых соединений.")
            HelpItem("Минимальная задержка", "Учитывает результаты проверок и отдаёт предпочтение серверам с меньшим пингом.")
            HelpItem("Минимальная нагрузка", "Учитывает состояние серверов и их вес. Вес можно изменить в карточке сервера внутри группы.")
            HelpItem("Вручную · один сервер", "Отключает распределение: весь основной трафик идёт через выбранный выходной сервер.")
            HelpItem("По GeoIP назначения", "Выбирает страну выхода по стране IP-адреса назначения, а не по задержке или сетевой близости. Страна сервера определяется по флагу в названии или задаётся вручную. Серверы без страны не входят в географические пулы. Если правило не сработало или подходящего выхода нет, используется общий балансировщик. При первом использовании загружается база GeoIP.")
            Text(
                "Балансируются включённые серверы активной группы. При автоматическом обходе сбоев недоступные серверы исключаются. Если сервер только один, выбор стратегии не меняет маршрут.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        } }
        item { HelpSection("Sticky session и обход сбоев", Icons.Rounded.Shield) {
            HelpItem("Sticky session", "Закрепляет приложение за одним сервером, чтобы его внешний IP не менялся между соединениями. Полезно для банков, почты и сервисов, чувствительных к смене IP. В ручном и GeoIP-режимах закрепление не требуется.")
            HelpItem("Авто", "При двух подряд неудачных проверках маршрута VLESS включается QWDTT активной группы. Для возврата нужно три успешные проверки. В ручной стратегии учитывается выбранный сервер.")
            HelpItem("Фиксированный режим", "VLESS и QWDTT не переключаются друг на друга автоматически. Явные маршруты приложений в профилях сохраняются.")
            HelpItem("Резерв профиля", "В режиме «Авто» профиль с одним сервером или группой может использовать резерв QWDTT, если вы включили его в редакторе профиля. Цепочки и WireGuard при сбое не обходятся.")
            HelpItem("Блокировка трафика при обрыве VPN", "Если VLESS и QWDTT отказали, приложение сохраняет VPN-интерфейс и блокирует весь поступающий в него трафик. Переподключение повторяется автоматически с паузами до 60 секунд; в уведомлении есть кнопка немедленного повтора. Прямые маршруты и приложения, исключённые из VPN, не меняются.")
            HelpItem("Плитка быстрых настроек", "FlowRoute можно добавить в шторку Android. Плитка включает и выключает последнюю активную группу, а при блокировке запускает повторное подключение.")
        } }
        item { HelpSection("Маршрутизация и приложения", Icons.Rounded.AltRoute) {
            HelpItem("Правила", "Определяют направление трафика по адресу назначения: через выбранный канал, напрямую или через конкретный сервер. Готовые пресеты находятся на вкладке «Правила».")
            HelpItem("Сплит-туннелирование", "Определяет, какие приложения используют VPN. Можно исключить выбранные приложения или, наоборот, пустить через VPN только выбранные.")
            HelpItem("Как они работают вместе", "Сначала Android решает, попадает ли приложение в VPN. Затем правила выбирают направление каждого соединения. Поэтому приложение может быть допущено в VPN, но его российские ресурсы всё равно пойдут напрямую.")
            HelpItem("Настройки каналов", "VLESS и QWDTT имеют независимые пресеты маршрутизации и списки приложений. Переключатель канала находится сверху вкладок «Правила» и «Приложения».")
        } }
        item { HelpSection("Рекомендуемые настройки", Icons.Rounded.Tune) {
            HelpItem("Для VLESS", "Заблокированные ресурсы и приложения — через VPN, остальное — напрямую. Это уменьшает нагрузку на серверы и снижает лишние срабатывания защиты российских сервисов.")
            HelpItem("Для QWDTT", "Весь трафик через канал, кроме приложений из белого списка. Правила для ресурсов можно оставить в режиме «Всё через VPN».")
            HelpItem("Если что-то не работает", "Проверьте задержку серверов, откройте «Обзор» и журнал ошибок. Для диагностики временно выберите «Вручную · один сервер» и «Всё через VPN», затем возвращайте правила по одному.")
        } }
    }
}

@Composable
private fun HelpSection(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

@Composable
private fun HelpItem(title: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}
