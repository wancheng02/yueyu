package yueyu.kernelsu.stealth

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import yueyu.kernelsu.R

/**
 * 组合键白名单的候选集。
 *
 * 语义：组合键**永远**打开越狱；这里选出来的应用表示「在哪个应用里按组合键才认」。
 * 一个都不选 = 任何界面都生效。
 *
 * 只列桌面能点开的应用：queryIntentActivities(MAIN + LAUNCHER)。不列系统里
 * 那些没有入口的包，否则用户会在几百个名字里找。
 *
 * Android 11+ 的包可见性由 AndroidManifest.xml 里的 <queries> 声明放开，
 * 没有那段声明这里只会拿到自己。
 */
object LaunchTargets {

    data class Entry(
        val packageName: String,
        val label: String,
        val applicationInfo: ApplicationInfo,
        /** 排序用：是否首字母是 ASCII，中文名排在英文名之后。 */
        val sortKey: String,
    )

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
            if (pkg == c.packageName) continue // 自己不需要出现在白名单里
            if (!seen.add(pkg)) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }
                .getOrDefault(pkg)
            out.add(
                Entry(
                    packageName = pkg,
                    label = label,
                    applicationInfo = ai,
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

    /** 包名 → 显示名；查不到就退回包名本身。 */
    fun labelOf(c: Context, pkg: String): String {
        if (pkg.isEmpty()) return pkg
        return runCatching {
            val ai = c.packageManager.getApplicationInfo(pkg, 0)
            c.packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
    }

    /** 多个包名 → 一行摘要。空列表显示「任何应用」。 */
    fun summarize(c: Context, pkgs: List<String>): String {
        if (pkgs.isEmpty()) return c.getString(R.string.stealth_launch_any)
        return pkgs.joinToString("、") { labelOf(c, it) }
    }

    /**
     * 紧凑摘要：最多列两个名字，剩下用「等 N 个」带过。
     *
     * 隐藏页的触发应用可能选十几二十个，全列出来会把整行撑开、点不动。
     */
    fun summarizeShort(c: Context, pkgs: List<String>): String {
        if (pkgs.isEmpty()) return c.getString(R.string.stealth_auto_summary_none)
        if (pkgs.size == 1) {
            return c.getString(R.string.stealth_auto_summary_one, labelOf(c, pkgs[0]))
        }
        val head = pkgs.take(2).joinToString("、") { labelOf(c, it) }
        return if (pkgs.size == 2) head
        else c.getString(R.string.stealth_auto_summary_many, head, pkgs.size)
    }
}
