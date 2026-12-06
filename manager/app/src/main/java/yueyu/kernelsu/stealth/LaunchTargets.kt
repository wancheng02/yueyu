package yueyu.kernelsu.stealth

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import yueyu.kernelsu.R

/**
 * 组合键的「目标应用」候选集。
 *
 * 只列桌面能点开的应用：queryIntentActivities(MAIN + LAUNCHER)。不列系统里
 * 那些没有入口的包，否则用户会在几百个名字里找。
 *
 * Android 11+ 的包可见性由 AndroidManifest.xml 里的 <queries> 声明放开，
 * 没有那段声明这里只会拿到自己。
 */
object LaunchTargets {

    data class Entry(
        /** 空包名 = 打开越狱自己。 */
        val packageName: String,
        val label: String,
        val applicationInfo: ApplicationInfo,
        /**
         * 启动用的组件描述，形如 "pkg/.ui.MainActivity"。
         *
         * 这里存组件而不是只存包名：`am start -a MAIN -c LAUNCHER -p <pkg>` 在
         * 不少应用上解析不到（实测 com.apex.control / com.qihoo.aiwork 都失败，
         * 但 monkey 与 `am start -n` 都能起），所以启动命令必须落到具体 Activity。
         */
        val component: String,
        /** 排序用：是否首字母是 ASCII，中文名排在英文名之后。 */
        val sortKey: String,
    )

    /** 空包名 = 打开越狱自己，界面上显示成一个普通条目。 */
    fun selfEntry(c: Context): Entry? = runCatching {
        val ai = c.applicationInfo ?: return null
        Entry(
            packageName = "",
            label = c.getString(R.string.stealth_launch_self),
            applicationInfo = ai,
            component = "${c.packageName}/.ui.MainActivity",
            sortKey = "",
        )
    }.getOrNull()

    fun list(c: Context): List<Entry> {
        val pm = c.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrElse { emptyList() }

        val seen = HashSet<String>()
        val out = ArrayList<Entry>(resolved.size)
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName
            if (pkg == c.packageName) continue // 自己由 selfEntry 单独提供
            if (!seen.add(pkg)) continue
            // 用 PackageManager 自己解析一次启动组件，保证写进脚本的名字一定存在。
            val component = runCatching {
                pm.getLaunchIntentForPackage(pkg)?.component?.let { "${it.packageName}/${it.className}" }
            }.getOrNull()
            if (component.isNullOrEmpty()) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }
                .getOrDefault(pkg)
            out.add(
                Entry(
                    packageName = pkg,
                    label = label,
                    applicationInfo = ai,
                    component = component,
                    sortKey = sortKeyOf(label),
                )
            )
        }
        out.sortBy { it.sortKey }
        return out
    }

    /** 英文/数字在前，中文在后；同组内按原字符串比。 */
    private fun sortKeyOf(label: String): String {
        val first = label.firstOrNull() ?: ' '
        val ascii = first.code < 128
        return (if (ascii) "0" else "1") + label.lowercase()
    }

    /** 目标串（组件或包名）→ 显示名；查不到就退回包名本身。 */
    fun labelOf(c: Context, target: String): String {
        if (target.isEmpty()) return c.getString(R.string.stealth_launch_self)
        val pkg = target.substringBefore('/')
        return runCatching {
            val ai = c.packageManager.getApplicationInfo(pkg, 0)
            c.packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
    }
}
