package yueyu.kernelsu.ui.screen.stealth

import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.automirrored.filled.Launch
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import yueyu.kernelsu.R
import yueyu.kernelsu.stealth.AppPickerDialog
import yueyu.kernelsu.stealth.AutoHide
import yueyu.kernelsu.stealth.GhostTrigger
import yueyu.kernelsu.stealth.LaunchTargets
import yueyu.kernelsu.stealth.StealthStore
import yueyu.kernelsu.ui.component.material.ExpressiveScaffold
import yueyu.kernelsu.ui.component.material.SegmentedColumn
import yueyu.kernelsu.ui.component.material.SegmentedDropdownItem
import yueyu.kernelsu.ui.component.material.SegmentedListItem
import yueyu.kernelsu.ui.component.material.SegmentedSwitchItem
import yueyu.kernelsu.ui.component.material.expressiveTopAppBarColors

/**
 * 隐藏页（Material 版）。
 *
 * 分两块：
 * 1. 磁贴隐藏 —— 藏图标，控制中心留磁贴当入口。
 * 2. 音量键隐藏 —— 磁贴也撤掉，改用音量键序列唤出。
 *
 * 所有写入都是 root 操作，统一丢到 Thread 里跑，结果回主线程再改 UI 状态。
 */
@Composable
fun StealthPagerMaterial(bottomInnerPadding: Dp) {
    val context = LocalContext.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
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

    ExpressiveScaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(id = R.string.stealth)) },
                colors = expressiveTopAppBarColors(),
                scrollBehavior = scrollBehavior,
                windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .padding(paddingValues)
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .verticalScroll(rememberScrollState()),
        ) {
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 13.dp),
                title = stringResource(id = R.string.stealth_tile_group),
                content = listOf {
                    SegmentedSwitchItem(
                        icon = Icons.Filled.VisibilityOff,
                        title = stringResource(id = R.string.settings_stealth),
                        summary = stringResource(
                            id = when {
                                ghostOn -> R.string.settings_ghost_on_summary
                                stealthOn -> R.string.settings_stealth_on_summary
                                StealthStore.isOn(context) -> R.string.settings_stealth_failed
                                else -> R.string.settings_stealth_off_summary
                            }
                        ),
                        checked = stealthOn && !ghostOn,
                        enabled = Build.VERSION.SDK_INT >= 33 && !busy && !ghostOn,
                        onCheckedChange = { target ->
                            run({ StealthStore.applyStealth(context, target) }) { ok ->
                                stealthOn = if (target) ok else false
                            }
                        },
                    )
                },
            )

            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 13.dp),
                title = stringResource(id = R.string.stealth_ghost_group),
                content = buildList {
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Hearing,
                            title = stringResource(id = R.string.settings_ghost),
                            summary = stringResource(
                                id = if (ghostOn) R.string.settings_ghost_on_summary
                                else R.string.settings_ghost_off_summary
                            ),
                            checked = ghostOn,
                            enabled = !busy,
                            onCheckedChange = { target ->
                                run({ GhostTrigger.apply(context, target, seq, allowList) }) { ok ->
                                    ghostOn = if (target) ok else false
                                    stealthOn = StealthStore.isIconHidden(context)
                                }
                            },
                        )
                    }
                    if (ghostOn) {
                        add {
                            SegmentedDropdownItem(
                                icon = Icons.Filled.Tune,
                                title = stringResource(id = R.string.settings_ghost_key),
                                summary = stringResource(id = R.string.settings_ghost_key_summary),
                                items = keyLabels,
                                enabled = !busy,
                                selectedIndex = GhostTrigger.keyIndexOf(seq),
                                onItemSelected = { index ->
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
                        }
                        add {
                            SegmentedDropdownItem(
                                icon = Icons.Filled.Tune,
                                title = stringResource(id = R.string.settings_ghost_count),
                                summary = stringResource(id = R.string.settings_ghost_count_summary),
                                items = countLabels,
                                enabled = !busy,
                                selectedIndex = GhostTrigger.countOf(seq) - 1,
                                onItemSelected = { index ->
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
                        }
                        add {
                            // 组合键打开谁：默认是越狱自己，也可以选桌面上的任意应用。
                            SegmentedListItem(
                                onClick = { showPicker = true },
                                enabled = !busy,
                                headlineContent = { Text(stringResource(id = R.string.stealth_launch_app)) },
                                supportingContent = { Text(allowLabel) },
                                leadingContent = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Launch,
                                        stringResource(id = R.string.stealth_launch_app),
                                    )
                                },
                                trailingContent = {
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                                },
                            )
                        }
                    }
                },
            )

            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 13.dp),
                title = stringResource(id = R.string.stealth_auto_group),
                content = listOf(
                    {
                        SegmentedSwitchItem(
                            icon = Icons.AutoMirrored.Filled.Launch,
                            title = stringResource(id = R.string.settings_auto_hide),
                            summary = stringResource(
                                id = when {
                                    autoHideOn && autoTargets.isEmpty() ->
                                        R.string.settings_auto_hide_no_targets
                                    autoHideOn -> R.string.settings_auto_hide_on_summary
                                    else -> R.string.settings_auto_hide_off_summary
                                }
                            ),
                            checked = autoHideOn,
                            enabled = !busy,
                            onCheckedChange = { target ->
                                if (target && autoTargets.isEmpty()) {
                                    // 没有目标等于不生效：先让用户选，选完再开。
                                    showAutoPicker = true
                                } else {
                                    run({ AutoHide.apply(context, target, autoTargets) }) { ok ->
                                        autoHideOn = if (target) ok else false
                                    }
                                }
                            },
                        )
                    },
                    {
                        SegmentedListItem(
                            onClick = { showAutoPicker = true },
                            enabled = !busy,
                            headlineContent = { Text(stringResource(id = R.string.settings_auto_hide_apps)) },
                            supportingContent = { Text(autoLabel) },
                            leadingContent = {
                                Icon(
                                    Icons.Filled.Tune,
                                    stringResource(id = R.string.settings_auto_hide_apps),
                                )
                            },
                            trailingContent = {
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                            },
                        )
                    },
                ),
            )

            Spacer(Modifier.height(bottomInnerPadding + 8.dp))
        }
    }

    if (showAutoPicker) {
        AppPickerDialog(
            selected = autoTargets,
            onConfirm = { next ->
                val list = next.distinct()
                autoPkgs = list.joinToString(",")
                showAutoPicker = false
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
                val joined = next.distinct().joinToString(",")
                allow = joined
                // 白名单变了：launch.sh 每次命中都会重读 allow.list，不必重启监听。
                run({ GhostTrigger.apply(context, true, seq, next) }) { ok ->
                    if (!ok) allow = StealthStore.allowPkgs(context)
                }
            },
            onDismiss = { showPicker = false },
        )
    }
}
