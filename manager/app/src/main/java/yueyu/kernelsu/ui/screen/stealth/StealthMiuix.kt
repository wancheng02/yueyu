package yueyu.kernelsu.ui.screen.stealth

import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.automirrored.rounded.Launch
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import yueyu.kernelsu.R
import yueyu.kernelsu.stealth.AppPickerDialog
import yueyu.kernelsu.stealth.AutoHide
import yueyu.kernelsu.stealth.GhostTrigger
import yueyu.kernelsu.stealth.LaunchTargets
import yueyu.kernelsu.stealth.StealthStore
import yueyu.kernelsu.ui.theme.LocalEnableBlur
import yueyu.kernelsu.ui.util.BlurredBar
import yueyu.kernelsu.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 隐藏页（Miuix 版）。
 *
 * 分两块，各自一张卡片：
 * 1. 磁贴隐藏 —— 藏图标，控制中心留磁贴当入口。
 * 2. 音量键隐藏 —— 磁贴也撤掉，改用音量键序列唤出。
 *
 * 所有写入都是 root 操作，统一丢到 Thread 里跑，结果回主线程再改 UI 状态。
 */
@Composable
fun StealthPagerMiuix(bottomInnerPadding: Dp) {
    val context = LocalContext.current
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val barColor = if (backdrop != null) Color.Transparent else colorScheme.surface
    var busy by remember { mutableStateOf(false) }
    var stealthOn by rememberSaveable { mutableStateOf(StealthStore.isIconHidden(context)) }
    var ghostOn by rememberSaveable { mutableStateOf(StealthStore.isGhost(context)) }
    var seq by rememberSaveable { mutableStateOf(StealthStore.triggerSeq(context)) }
    var allow by rememberSaveable { mutableStateOf(StealthStore.allowPkgs(context)) }
    var showPicker by remember { mutableStateOf(false) }
    var autoHideOn by rememberSaveable { mutableStateOf(StealthStore.isAutoHide(context)) }
    // List<String> 无法直接被 rememberSaveable 保存，这里用逗号串承载。
    var autoPkgs by rememberSaveable { mutableStateOf(StealthStore.autoHidePkgs(context)) }
    var showAutoPicker by remember { mutableStateOf(false) }
    val autoTargets = remember(autoPkgs) {
        autoPkgs.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
    val autoLabel = remember(autoPkgs) { LaunchTargets.summarizeShort(context, autoTargets) }
    val keyLabels = GhostTrigger.KEYS.map {
        if (it.first == "up") stringResource(R.string.stealth_key_up)
        else stringResource(R.string.stealth_key_down)
    }
    val countLabels = (1..GhostTrigger.MAX_COUNT).map { stringResource(R.string.stealth_times, it) }
    val allowList = remember(allow) { allow.split(',').filter { it.isNotEmpty() } }
    val allowLabel = remember(allow) { LaunchTargets.summarize(context, allowList) }

    fun run(action: () -> Boolean, after: (Boolean) -> Unit) {
        if (busy) return
        busy = true
        Thread {
            // action 里全是 root 调用，抛异常也要把 busy 放回来，
            // 否则开关会一直灰着，只能退出页面再进。
            val ok = runCatching { action() }.getOrDefault(false)
            Handler(Looper.getMainLooper()).post {
                after(ok)
                busy = false
            }
        }.start()
    }

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    color = barColor,
                    title = stringResource(R.string.stealth),
                    scrollBehavior = scrollBehavior,
                )
            }
        },
        popupHost = { },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal),
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
            ) {
                item {
                    GroupLabel(
                        text = stringResource(id = R.string.stealth_tile_group),
                        modifier = Modifier.padding(start = 6.dp, top = 14.dp, bottom = 6.dp),
                    )
                    Card(modifier = Modifier.fillMaxWidth()) {
                        SwitchPreference(
                            title = stringResource(id = R.string.settings_stealth),
                            summary = stringResource(
                                id = when {
                                    ghostOn -> R.string.settings_ghost_on_summary
                                    stealthOn -> R.string.settings_stealth_on_summary
                                    StealthStore.isOn(context) -> R.string.settings_stealth_failed
                                    else -> R.string.settings_stealth_off_summary
                                }
                            ),
                            startAction = {
                                Icon(
                                    Icons.Rounded.VisibilityOff,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = stringResource(id = R.string.settings_stealth),
                                    tint = colorScheme.onBackground,
                                )
                            },
                            enabled = Build.VERSION.SDK_INT >= 33 && !busy && !ghostOn,
                            checked = stealthOn && !ghostOn,
                            onCheckedChange = { target ->
                                run({ StealthStore.applyStealth(context, target) }) { ok ->
                                    stealthOn = if (target) ok else false
                                }
                            },
                        )
                    }
                }

                item {
                    GroupLabel(
                        text = stringResource(id = R.string.stealth_ghost_group),
                        modifier = Modifier.padding(start = 6.dp, top = 18.dp, bottom = 6.dp),
                    )
                    Card(modifier = Modifier.fillMaxWidth()) {
                        SwitchPreference(
                            title = stringResource(id = R.string.settings_ghost),
                            summary = stringResource(
                                id = if (ghostOn) R.string.settings_ghost_on_summary
                                else R.string.settings_ghost_off_summary
                            ),
                            startAction = {
                                Icon(
                                    Icons.Rounded.Hearing,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = stringResource(id = R.string.settings_ghost),
                                    tint = colorScheme.onBackground,
                                )
                            },
                            enabled = !busy,
                            checked = ghostOn,
                            onCheckedChange = { target ->
                                run({ GhostTrigger.apply(context, target, seq, allowList) }) { ok ->
                                    ghostOn = if (target) ok else false
                                    stealthOn = StealthStore.isIconHidden(context)
                                }
                            },
                        )
                        if (ghostOn) {
                            OverlayDropdownPreference(
                                title = stringResource(id = R.string.settings_ghost_key),
                                summary = stringResource(id = R.string.settings_ghost_key_summary),
                                items = keyLabels,
                                startAction = {
                                    Icon(
                                        Icons.Rounded.Tune,
                                        modifier = Modifier.padding(end = 6.dp),
                                        contentDescription = stringResource(id = R.string.settings_ghost_key),
                                        tint = colorScheme.onBackground,
                                    )
                                },
                                enabled = !busy,
                                selectedIndex = GhostTrigger.keyIndexOf(seq),
                                onSelectedIndexChange = { index ->
                                    val next = GhostTrigger.buildSeq(
                                        GhostTrigger.KEYS[index].first,
                                        GhostTrigger.countOf(seq),
                                    )
                                    seq = next
                                    // 换组合必须重装脚本并重启监听，否则旧序列仍在生效。
                                    run({ GhostTrigger.apply(context, true, next, allowList) }) { ok ->
                                        if (!ok) seq = StealthStore.triggerSeq(context)
                                    }
                                },
                            )
                            OverlayDropdownPreference(
                                title = stringResource(id = R.string.settings_ghost_count),
                                summary = stringResource(id = R.string.settings_ghost_count_summary),
                                items = countLabels,
                                startAction = {
                                    Icon(
                                        Icons.Rounded.Tune,
                                        modifier = Modifier.padding(end = 6.dp),
                                        contentDescription = stringResource(id = R.string.settings_ghost_count),
                                        tint = colorScheme.onBackground,
                                    )
                                },
                                enabled = !busy,
                                selectedIndex = GhostTrigger.countOf(seq) - 1,
                                onSelectedIndexChange = { index ->
                                    val next = GhostTrigger.buildSeq(
                                        GhostTrigger.keyOf(seq),
                                        index + 1,
                                    )
                                    seq = next
                                    run({ GhostTrigger.apply(context, true, next, allowList) }) { ok ->
                                        if (!ok) seq = StealthStore.triggerSeq(context)
                                    }
                                },
                            )
                            // 组合键生效范围：不选 = 任何界面都生效。
                            ArrowPreference(
                                title = stringResource(id = R.string.stealth_launch_app),
                                summary = allowLabel,
                                startAction = {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.Launch,
                                        modifier = Modifier.padding(end = 6.dp),
                                        contentDescription = stringResource(id = R.string.stealth_launch_app),
                                        tint = colorScheme.onBackground,
                                    )
                                },
                                enabled = !busy,
                                onClick = { showPicker = true },
                            )
                        }
                    }
                }

                item {
                    GroupLabel(
                        text = stringResource(id = R.string.stealth_auto_group),
                        modifier = Modifier.padding(start = 6.dp, top = 18.dp, bottom = 6.dp),
                    )
                    Card(modifier = Modifier.fillMaxWidth()) {
                        SwitchPreference(
                            title = stringResource(id = R.string.settings_auto_hide),
                            summary = stringResource(
                                id = when {
                                    autoHideOn && autoTargets.isEmpty() ->
                                        R.string.settings_auto_hide_no_targets
                                    autoHideOn -> R.string.settings_auto_hide_on_summary
                                    else -> R.string.settings_auto_hide_off_summary
                                }
                            ),
                            startAction = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.Launch,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = stringResource(id = R.string.settings_auto_hide),
                                    tint = colorScheme.onBackground,
                                )
                            },
                            enabled = !busy,
                            checked = autoHideOn,
                            onCheckedChange = { target ->
                                if (target && autoTargets.isEmpty()) {
                                    // 没有目标就等于不开：直接弹选择器，选完再开。
                                    showAutoPicker = true
                                } else {
                                    run({ AutoHide.apply(context, target, autoTargets) }) { ok ->
                                        autoHideOn = if (target) ok else false
                                    }
                                }
                            },
                        )
                        ArrowPreference(
                            title = stringResource(id = R.string.settings_auto_hide_apps),
                            summary = autoLabel,
                            startAction = {
                                Icon(
                                    Icons.Rounded.Tune,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = stringResource(id = R.string.settings_auto_hide_apps),
                                    tint = colorScheme.onBackground,
                                )
                            },
                            enabled = !busy,
                            onClick = { showAutoPicker = true },
                        )
                    }
                }

                item {
                    Spacer(Modifier.height(bottomInnerPadding + 12.dp))
                }
            }
        }
    }

    if (showAutoPicker) {
        AppPickerDialog(
            selected = autoTargets,
            onConfirm = { next ->
                val list = next.distinct()
                autoPkgs = list.joinToString(",")
                showAutoPicker = false
                // 选完立刻生效（此时开关可能是刚被点开的），列表为空则顺手关掉，
                // 避免「开着但没有目标」这种空转状态。
                val wantOn = list.isNotEmpty()
                run({ AutoHide.apply(context, wantOn, list) }) { ok ->
                    autoHideOn = if (wantOn) ok else false
                    if (!wantOn) autoPkgs = StealthStore.autoHidePkgs(context)
                }
            },
            onDismiss = { showAutoPicker = false },
        )
    }

    if (showPicker) {
        AppPickerDialog(
            selected = allowList,
            onConfirm = { next ->
                allow = next.distinct().joinToString(",")
                // 白名单变了：launch.sh 每次命中都重读 allow.list，不必重启监听。
                run({ GhostTrigger.apply(context, true, seq, next) }) { ok ->
                    if (!ok) allow = StealthStore.allowPkgs(context)
                }
            },
            onDismiss = { showPicker = false },
        )
    }
}

/** 分组标题：弱化色、小号，和卡片一起构成「标题 + 卡片」的分块感。 */
@Composable
private fun GroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = colorScheme.onSurfaceVariantSummary,
    )
}
