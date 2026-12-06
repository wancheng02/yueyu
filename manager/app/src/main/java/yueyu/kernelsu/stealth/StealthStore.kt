package yueyu.kernelsu.stealth

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.topjohnwu.superuser.ShellUtils
import yueyu.kernelsu.ui.util.getRootShell

/**
 * 隐藏模式（定制机模式）：桌面不留本应用图标，唯一入口是控制中心磁贴。
 *
 * 状态存储（全部持久化，无内存态依赖重启恢复）：
 * - 磁贴是否已加入控制中心：prefs tile_on + sysui_qs_tiles + 组件状态
 * - 桌面图标：PackageManager 组件状态（LauncherAlias，清单默认 disabled）
 * - 首次引导提示：prefs entry_hint_shown
 *
 * 注意：activity-alias 的 ActivityInfo.enabled 不可靠，判隐藏状态只用
 * getComponentEnabledSetting()，且 DEFAULT 态按清单默认（=隐藏）解释。
 */
object StealthStore {
    private const val TAG = "StealthStore"
    private const val PREFS = "yueyu_stealth"
    private const val KEY_TILE_ON = "tile_on"
    private const val KEY_HINT = "entry_hint_shown"

    const val ALIAS_CLASS = "yueyu.kernelsu.stealth.LauncherAlias"
    const val TILE_CLASS = "yueyu.kernelsu.stealth.StealthTile"

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isOn(c: Context): Boolean = prefs(c).getBoolean(KEY_TILE_ON, false)

    fun setOn(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_TILE_ON, on).apply()
    }

    fun isEntryHintShown(c: Context): Boolean = prefs(c).getBoolean(KEY_HINT, false)

    fun setEntryHintShown(c: Context) {
        prefs(c).edit().putBoolean(KEY_HINT, true).apply()
    }

    fun aliasComponent(c: Context): ComponentName = ComponentName(c.packageName, ALIAS_CLASS)

    fun tileComponent(c: Context): ComponentName = ComponentName(c.packageName, TILE_CLASS)

    fun tileSpec(c: Context): String = "custom(${c.packageName}/.stealth.StealthTile)"

    /**
     * 系统写入 sysui_qs_tiles 的 custom() spec 有两种形态：
     * - 短形 custom(pkg/.stealth.StealthTile)（cmd statusbar add-tile 与 QS 编辑写入）
     * - 长形 custom(pkg/yueyu.kernelsu.stealth.StealthTile)
     * 两者指向同一组件，判断/清理时必须两种都认，否则删除磁贴会漏。
     */
    fun isOurTileSpec(spec: String, c: Context): Boolean {
        if (!spec.startsWith("custom(") || !spec.endsWith(")")) return false
        val body = spec.removePrefix("custom(").removeSuffix(")")
        val slash = body.indexOf('/')
        if (slash <= 0) return false
        val pkg = body.substring(0, slash)
        if (pkg != c.packageName) return false
        var cls = body.substring(slash + 1)
        if (cls.startsWith(".")) cls = pkg + cls
        return cls == TILE_CLASS
    }

    fun isIconHidden(c: Context): Boolean {
        val state = c.packageManager.getComponentEnabledSetting(aliasComponent(c))
        return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT // 清单默认 enabled=false
    }

    fun setIconHidden(c: Context, hidden: Boolean) {
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        c.packageManager.setComponentEnabledSetting(
            aliasComponent(c), state, PackageManager.DONT_KILL_APP
        )
    }

    /** 非 root 的 sh 子进程：settings get 任意 uid 可读。 */
    fun sh(cmd: String): String? = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        if (p.exitValue() == 0 && out != "null") out else null
    } catch (t: Throwable) {
        Log.w(TAG, "sh failed: $cmd", t)
        null
    }

    private fun qsTiles(c: Context): String {
        val v = sh("settings get secure sysui_qs_tiles")
            ?: Settings.Secure.getString(c.contentResolver, "sysui_qs_tiles")
            ?: return ""
        return v
    }

    fun isTileShown(c: Context): Boolean {
        return qsTiles(c).split(',').any { isOurTileSpec(it.trim(), c) }
    }

    /**
     * 写控制中心磁贴列表。root 不可用时返回 false（此时绝不隐藏桌面图标，
     * 否则用户失去唯一入口）。写完必须同时开关磁贴组件本身，custom(...)
     * spec 只进列表、组件 disabled 时磁贴不渲染。
     */
    fun setTileShown(c: Context, show: Boolean): Boolean {
        val spec = tileSpec(c)
        val items = qsTiles(c).split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isOurTileSpec(it, c) && it != "edit" }
        val joined = if (show) (items + spec).joinToString(",") + ",edit" else items.joinToString(",")
        val ok = ShellUtils.fastCmdResult(
            getRootShell(), "settings put secure sysui_qs_tiles '$joined'"
        )
        val state = if (show) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        c.packageManager.setComponentEnabledSetting(
            tileComponent(c), state, PackageManager.DONT_KILL_APP
        )
        setOn(c, show && ok)
        Log.i(TAG, "setTileShown($show) ok=$ok tiles='$joined'")
        return ok
    }

    /** 总开关：开 = 加磁贴（校验成功）后藏图标；关 = 先还图标再撤磁贴。 */
    fun applyStealth(c: Context, on: Boolean): Boolean = if (on) {
        if (Build.VERSION.SDK_INT < 33) return false // custom() spec 需要 Android 13+
        val ok = setTileShown(c, true)
        if (ok) setIconHidden(c, true)
        ok
    } else {
        setIconHidden(c, false)
        setTileShown(c, false)
        true
    }
}
