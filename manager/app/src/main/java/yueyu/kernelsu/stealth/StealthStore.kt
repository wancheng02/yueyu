package yueyu.kernelsu.stealth

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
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

    /**
     * 用户是否**明确要求**显示桌面图标。
     *
     * 单看组件状态不够：安装时是 DEFAULT（清单 enabled=false → 隐藏），
     * 但任何一次误操作（调试用的 pm enable、某些 ROM 重装后保留的组件
     * 状态）都会把 alias 留在 ENABLED，于是「桌面又冒图标」且再也回不去。
     * 所以用这个 flag 记住用户意图，App 每次启动据此自愈：
     * 没明确要过图标 → 一律回到 DEFAULT（隐藏）。
     */
    private const val KEY_ICON_SHOWN = "icon_shown"

    /** 首次自动进入隐藏模式是否已尝试过（失败则下次启动重试）。 */
    private const val KEY_INIT = "init_done"

    /** 幽灵模式：图标和磁贴都不留，唯一入口是音量键序列。 */
    private const val KEY_GHOST = "ghost"

    /** 幽灵模式的音量键序列，逗号分隔，如 "down,down,down"。 */
    private const val KEY_TRIGGER_SEQ = "trigger_seq"

    /**
     * 组合键生效的应用白名单：逗号分隔的包名。
     *
     * 空字符串 = 不限制（任何界面按组合键都能唤出越狱）。语义上组合键**永远**
     * 打开越狱，这里只是限制「在哪儿按才认」。
     */
    private const val KEY_ALLOW_PKGS = "allow_pkgs"

    /**
     * 应用触发隐身：这些应用在前台时管理器会把自己卸掉，离开后装回。
     *
     * 开关与列表都要能在卸载-装回的来回中活下来，所以守护进程会把整个
     * prefs 文件备份到 /data/adb/yueyu，装回时写回。
     */
    private const val KEY_AUTO_HIDE = "auto_hide"
    private const val KEY_AUTO_HIDE_PKGS = "auto_hide_pkgs"

    const val ALIAS_CLASS = "yueyu.kernelsu.stealth.LauncherAlias"
    const val TILE_CLASS = "yueyu.kernelsu.stealth.StealthTile"

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isOn(c: Context): Boolean = prefs(c).getBoolean(KEY_TILE_ON, false)

    fun setOn(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_TILE_ON, on).apply()
    }

    fun isGhost(c: Context): Boolean = prefs(c).getBoolean(KEY_GHOST, false)

    fun setGhost(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_GHOST, on).apply()
    }

    /**
     * 同步写 ghost（commit）。trigger.sh 是 shell 脚本，它判断「要不要干活」
     * 靠的是直接 grep 磁盘上的 xml；而 apply() 的落盘是异步的，脚本被拉起
     * 的瞬间常常还读不到新值，于是自己 exit 0（2026-12-09 实测）。
     * 凡是「脚本马上要读」的键，都必须在启动脚本之前 commit 落地。
     */
    fun setGhostSync(c: Context, on: Boolean): Boolean =
        prefs(c).edit().putBoolean(KEY_GHOST, on).commit()

    fun triggerSeq(c: Context): String =
        prefs(c).getString(KEY_TRIGGER_SEQ, "down,down,down") ?: "down,down,down"

    fun setTriggerSeq(c: Context, seq: String) {
        prefs(c).edit().putString(KEY_TRIGGER_SEQ, seq).apply()
    }

    /** 组合键生效的应用白名单（包名，逗号分隔）；空 = 任何界面都生效。 */
    fun allowPkgs(c: Context): String = prefs(c).getString(KEY_ALLOW_PKGS, "") ?: ""

    fun setAllowPkgs(c: Context, pkgs: String) {
        prefs(c).edit().putString(KEY_ALLOW_PKGS, pkgs).apply()
    }

    fun allowList(c: Context): List<String> =
        allowPkgs(c).split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun setAllowList(c: Context, pkgs: List<String>) {
        setAllowPkgs(c, pkgs.distinct().joinToString(","))
    }

    /** 应用触发隐身总开关。 */
    fun isAutoHide(c: Context): Boolean = prefs(c).getBoolean(KEY_AUTO_HIDE, false)

    fun setAutoHide(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_AUTO_HIDE, on).apply()
    }

    /** 触发卸载的应用列表（包名，逗号分隔）。 */
    fun autoHidePkgs(c: Context): String = prefs(c).getString(KEY_AUTO_HIDE_PKGS, "") ?: ""

    fun setAutoHidePkgs(c: Context, pkgs: String) {
        prefs(c).edit().putString(KEY_AUTO_HIDE_PKGS, pkgs).apply()
    }

    fun autoHideList(c: Context): List<String> =
        autoHidePkgs(c).split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun setAutoHideTargets(c: Context, pkgs: List<String>) {
        setAutoHidePkgs(c, pkgs.distinct().joinToString(","))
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

    /**
     * 图标当前是否被隐藏。
     *
     * 清单里 alias 是 `android:enabled="false"`，所以 DEFAULT 态本身就是隐藏，
     * 必须算进来 —— 否则刚装完（从未 setComponentEnabledSetting 过）会被判成「显示中」。
     */
    fun isIconHidden(c: Context): Boolean {
        val state = c.packageManager.getComponentEnabledSetting(aliasComponent(c))
        return state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    /** 用户是否明确要求过「显示桌面图标」。 */
    fun isIconWanted(c: Context): Boolean = prefs(c).getBoolean(KEY_ICON_SHOWN, false)

    fun setIconHidden(c: Context, hidden: Boolean) {
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        c.packageManager.setComponentEnabledSetting(
            aliasComponent(c), state, PackageManager.DONT_KILL_APP
        )
        // 记录用户意图：显式要图标 = true；否则回落到「隐藏」意图。
        prefs(c).edit().putBoolean(KEY_ICON_SHOWN, !hidden).apply()
        refreshLauncher(c)
    }

    /**
     * 让桌面立刻重读组件状态。
     *
     * setComponentEnabledSetting 会发 PACKAGE_CHANGED，但 ZUI 桌面（com.zui.launcher）
     * 只在自身启动时枚举图标，收到变更也不刷新：alias 明明已在 disabledComponents
     * 里，图标还挂在桌面上，用户看到的就是「隐藏没生效」。用 root 重启桌面进程
     * 强制它重新枚举。
     *
     * 包名解析全部放在同一条 root 命令里完成：app 侧 resolveActivity 在应用处于前台时
     * 会返回 com.android.settings（home 选择器），而 queryIntentActivities 又受 Android 11+
     * 包可见性限制，两者都不可靠。首次启动 root 授权可能还没就绪，所以重试几次。
     */
    private fun refreshLauncher(c: Context) {
        val cmd = "am force-stop \$(cmd shortcut get-default-launcher" +
            " | sed -n 's/.*ComponentInfo{\\([^/]*\\)\\/.*/\\1/p')"
        Thread {
            repeat(5) { i ->
                val out = runCatching { ShellUtils.fastCmd(getRootShell(), cmd) }.getOrNull()
                if (out != null) {
                    Log.i(TAG, "refreshLauncher #$i -> ${out.replace('\n', ' ')}")
                    if (!out.contains("Error") && !out.contains("Exception")) return@Thread
                }
                Thread.sleep(1500)
            }
            Log.w(TAG, "refreshLauncher: gave up")
        }.start()
    }

    /**
     * 启动自愈：把 alias 拉回用户想要的状态。
     * 覆盖「调试 pm enable」「ROM 重装保留组件状态」等把图标弄回桌面的情况。
     * 返回 true 表示做了修正。
     */
    fun enforceIconState(c: Context): Boolean {
        // 目标态只认两个事实，避免组件状态被外部写脏后长期错位：
        //   用户明确要过图标            → 显示
        //   磁贴确实在控制中心里        → 隐藏（图标由磁贴取代）
        // 两者都不成立时保留图标，否则用户会同时失去桌面图标和磁贴两个入口。
        val wanted = isIconWanted(c)
        val tileOk = isTileShown(c)
        if (tileOk && !isOn(c)) setOn(c, true)
        val target = when {
            wanted -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            // 磁贴在 → 隐藏；磁贴也不在 → 退回清单默认（=隐藏），
            // 但绝不因此放出图标：入口由控制中心「编辑」面板里的磁贴承担。
            else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val current = c.packageManager.getComponentEnabledSetting(aliasComponent(c))
        if (current == target) return false
        c.packageManager.setComponentEnabledSetting(
            aliasComponent(c), target, PackageManager.DONT_KILL_APP
        )
        Log.i(TAG, "enforceIconState: alias $current -> $target (wanted=$wanted, tile=$tileOk)")
        // 组件变了但桌面可能不刷新，主动踢一次。
        refreshLauncher(c)
        return true
    }

    /**
     * 让 SystemUI 重新绑定磁贴服务。
     *
     * 重装/升级后 SystemUI 手里握着的是旧进程的 binder，logcat 里表现为
     * `Unable to launch app yueyu.kernelsu/10331 for service {...QS_TILE}:
     * process is bad`，之后 `unbindService ... not found`：磁贴变成一块
     * 点不动的死砖，且不会自愈（除非重启 SystemUI）。App 启动时主动请求一次
     * 监听状态，SystemUI 会重新 bind，磁贴即恢复可点。
     *
     * 该调用在磁贴未加入控制中心时部分 ROM 会抛异常，一律吞掉。
     */
    fun rebindTile(c: Context) {
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                c, tileComponent(c)
            )
            Log.i(TAG, "rebindTile: requested")
        }.onFailure { Log.w(TAG, "rebindTile failed", it) }
    }

    /**
     * 读控制中心磁贴列表。
     *
     * targetSdk 37 下 Settings.Secure 读 sysui_qs_tiles 直接抛
     * SecurityException("only readable to apps with targetSdkVersion <= 33")，
     * 而非 root 的 `sh -c settings get` 也是以本 app uid 运行，同样被拒。
     * 所以只能走 root shell；拿不到 root 返回 null 表示「情况未知」。
     */
    private fun qsTiles(c: Context): String? {
        val out = runCatching {
            ShellUtils.fastCmd(
                getRootShell(), "settings get secure sysui_qs_tiles"
            )
        }.getOrNull()?.trim() ?: return null
        if (out.isEmpty() || out == "null" || out.contains("__ERR__")) return null
        return out
    }

    fun isTileShown(c: Context): Boolean {
        val tiles = qsTiles(c) ?: return isOn(c)
        return tiles.split(',').any { isOurTileSpec(it.trim(), c) }
    }

    /**
     * 写控制中心磁贴列表。root 不可用时返回 false（此时绝不隐藏桌面图标，
     * 否则用户失去唯一入口）。写完必须同时开关磁贴组件本身，custom(...)
     * spec 只进列表、组件 disabled 时磁贴不渲染。
     */
    fun setTileShown(c: Context, show: Boolean): Boolean {
        val spec = tileSpec(c)
        val current = qsTiles(c)
        if (show && current == null) {
            // 读不到现有列表就盲写会把用户自定义的磁贴全冲掉，宁可失败。
            Log.w(TAG, "setTileShown(true): cannot read sysui_qs_tiles (no root yet)")
            return false
        }
        val items = (current ?: "").split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isOurTileSpec(it, c) && it != "edit" }
        val joined = if (show) (items + spec).joinToString(",") + ",edit" else items.joinToString(",")
        val ok = runCatching {
            val r = ShellUtils.fastCmd(
                getRootShell(), "settings put secure sysui_qs_tiles '$joined'"
            )
            // 写完回读校验，绝不假定成功。
            r != null && qsTiles(c)?.split(',')?.any { isOurTileSpec(it.trim(), c) } == show
        }.getOrDefault(false)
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

    /**
     * 首次运行自动进入隐藏模式（定制机语义：装完打开一次，桌面就不再留图标，
     * 之后唯一入口是控制中心磁贴）。加磁贴需要 root，没授权就下次启动再试，
     * 绝不在磁贴没加上时把图标藏起来。
     */
    fun autoEnableOnce(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val p = prefs(c)
        if (p.getBoolean(KEY_INIT, false)) return false
        if (isIconWanted(c)) {
            p.edit().putBoolean(KEY_INIT, true).apply()
            return false
        }
        val ok = applyStealth(c, true)
        if (ok) p.edit().putBoolean(KEY_INIT, true).apply()
        rebindTile(c)
        Log.i(TAG, "autoEnableOnce ok=$ok")
        return ok
    }
}
