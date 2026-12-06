package yueyu.kernelsu.ui.screen.stealth

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import yueyu.kernelsu.ui.LocalUiMode
import yueyu.kernelsu.ui.UiMode

/**
 * 隐藏页（底部导航第五页）。
 *
 * 两件事分成两组，互不掺杂：
 * - 磁贴隐藏：桌面图标消失，控制中心留一个磁贴当唯一入口。
 * - 音量键隐藏：磁贴也撤掉，只剩音量键序列能唤出。
 *
 * 每组的状态判断与写入都在 [yueyu.kernelsu.stealth.StealthStore] /
 * [yueyu.kernelsu.stealth.GhostTrigger] 里，这里只负责展示与交互。
 */
@Composable
fun StealthPager(bottomInnerPadding: Dp) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> StealthPagerMiuix(bottomInnerPadding)
        UiMode.Material -> StealthPagerMaterial(bottomInnerPadding)
    }
}
