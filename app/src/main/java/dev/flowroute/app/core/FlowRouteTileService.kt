package dev.flowroute.app.core

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.flowroute.app.FlowRouteApp
import dev.flowroute.app.MainActivity
import dev.flowroute.app.R
import dev.flowroute.app.data.VpnStatus
import dev.flowroute.app.data.activeGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FlowRouteTileService : TileService() {
    private var listeningScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope
        scope.launch { FlowRouteVpnService.status.collect { updateTile(it) } }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        when (FlowRouteVpnService.status.value) {
            VpnStatus.CONNECTED -> runCatching { FlowRouteVpnService.stop(this) }
            VpnStatus.BLOCKED -> runCatching { FlowRouteVpnService.retry(this) }
            VpnStatus.CONNECTING -> Unit
            VpnStatus.DISCONNECTED, VpnStatus.ERROR -> {
                val permission = VpnService.prepare(this)
                if (permission != null) {
                    openApplication(requestVpnPermission = true)
                } else {
                    runCatching { FlowRouteVpnService.start(this) }.onFailure { openApplication(requestVpnPermission = false) }
                }
            }
        }
        updateTile(FlowRouteVpnService.status.value)
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApplication(requestVpnPermission: Boolean) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_REQUEST_VPN_PERMISSION, requestVpnPermission)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 10, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile(status: VpnStatus) {
        val tile = qsTile ?: return
        val groupName = runCatching { (application as FlowRouteApp).store.state.value.activeGroup()?.name }.getOrNull()
        val subtitle = when (status) {
            VpnStatus.CONNECTED -> "Подключено"
            VpnStatus.CONNECTING -> "Подключение…"
            VpnStatus.BLOCKED -> "Трафик заблокирован"
            VpnStatus.ERROR -> "Ошибка · нажмите для повтора"
            VpnStatus.DISCONNECTED -> "Отключено"
        }
        val baseLabel = groupName ?: getString(R.string.app_name)
        tile.label = if (Build.VERSION.SDK_INT >= 29) baseLabel else "$baseLabel · $subtitle"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = subtitle
        tile.state = when (status) {
            VpnStatus.CONNECTED, VpnStatus.BLOCKED -> Tile.STATE_ACTIVE
            VpnStatus.CONNECTING, VpnStatus.DISCONNECTED, VpnStatus.ERROR -> Tile.STATE_INACTIVE
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = subtitle
        tile.updateTile()
    }

    companion object {
        fun componentName(context: android.content.Context) = ComponentName(context, FlowRouteTileService::class.java)
    }
}
