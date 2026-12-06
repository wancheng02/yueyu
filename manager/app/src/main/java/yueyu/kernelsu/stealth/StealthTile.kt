package yueyu.kernelsu.stealth

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import yueyu.kernelsu.ui.MainActivity

/**
 * 控制中心磁贴：隐藏模式的开关，也是隐藏态下唯一的应用入口。
 *
 * 语义与「定制机模式」参考实现一致：
 * - 点击：切换隐藏模式（开 = 藏桌面图标，关 = 还图标），开启时顺带拉起管理器；
 * - 外观：ACTIVE = 隐藏中，INACTIVE = 显示中，用户下拉就能看出当前态；
 * - 被从控制中心删掉：兜底还图标，绝不留「图标没了磁贴也没了」的死锁。
 */
class StealthTile : TileService() {

    override fun onTileAdded() = render()

    override fun onStartListening() = render()

    override fun onTileRemoved() {
        val c = applicationContext
        if (StealthStore.isIconHidden(c)) {
            StealthStore.setIconHidden(c, false)
            StealthStore.setOn(c, false)
        }
    }

    /**
     * 点击 = 切换隐藏模式，但**不把磁贴自己撤掉**：磁贴要一直留在控制中心，
     * 它既是开关也是隐藏态下唯一的入口。只动桌面图标 + prefs 开关。
     */
    override fun onClick() {
        val c = applicationContext
        // 开关状态以 prefs 为准（装完默认 off），点一下 = 进入隐藏模式并进 App，
        // 再点一下 = 退出隐藏模式（还桌面图标，不跳转）。
        val turningOn = !StealthStore.isOn(c)
        // root 调用会弹授权框并阻塞，绝不能放 UI 线程。
        Thread {
            StealthStore.setOn(c, turningOn)
            StealthStore.setIconHidden(c, turningOn)
            Handler(Looper.getMainLooper()).post {
                render()
                if (turningOn) launch(c)
            }
        }.start()
    }

    private fun launch(c: Context) {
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
            Log.w("StealthTile", "launch failed", t)
            // 兜底：部分 ROM（ZUXOS / MIUI 定制）对 startActivityAndCollapse
            // 的 PendingIntent 路径静默失败，直接 startActivity 仍能进 App。
            try {
                c.startActivity(intent)
            } catch (t2: Throwable) {
                Log.w("StealthTile", "fallback launch failed", t2)
            }
        }
    }

    private fun render() {
        val t = qsTile ?: return
        try {
            val on = StealthStore.isOn(applicationContext)
            t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            t.label = getString(yueyu.kernelsu.R.string.app_name)
            t.updateTile()
        } catch (e: Throwable) {
            Log.w("StealthTile", "render failed", e)
        }
    }
}
