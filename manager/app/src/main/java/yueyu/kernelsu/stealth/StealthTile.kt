package yueyu.kernelsu.stealth

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import yueyu.kernelsu.ui.MainActivity

/**
 * 控制中心磁贴：隐藏模式下唯一的应用入口，点击直接拉起管理器。
 */
class StealthTile : TileService() {

    override fun onTileAdded() = render()

    override fun onStartListening() = render()

    override fun onTileRemoved() {
        // 兜底：磁贴被用户删掉且当前处于隐藏态时，必须还回桌面图标，
        // 否则出现「图标没了、磁贴也没了」的死锁。
        val c = applicationContext
        if (StealthStore.isIconHidden(c)) {
            StealthStore.setIconHidden(c, false)
            StealthStore.setOn(c, false)
        }
    }

    override fun onClick() {
        val c = applicationContext
        val intent = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // SDK 34+ 的 startActivityAndCollapse(Intent) 已废弃且会抛异常
                val pi = PendingIntent.getActivity(
                    c, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            android.util.Log.w("StealthTile", "launch failed", t)
            // 兜底：部分 ROM（如 ZUXOS / MIUI 定制）对 startActivityAndCollapse
            // 的 PendingIntent 路径静默失败，此时直接 startActivity 仍能进 App。
            try {
                c.startActivity(intent)
            } catch (t2: Throwable) {
                android.util.Log.w("StealthTile", "fallback launch failed", t2)
            }
        }
    }

    private fun render() {
        val t = qsTile ?: return
        try {
            t.state = Tile.STATE_ACTIVE
            t.updateTile()
        } catch (_: Throwable) {
        }
    }
}
