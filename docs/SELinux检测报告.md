# 为什么 XhovoSU 不报 SELinux、越狱报 —— 取证报告

日期：2026-12-07
样本：`XhovoSU.apk`（sha256 `0f2d1c77fdada485f493fac13352477d2d0bf150c6ecf52f45fa74a4b516ed87`）
被测设备：Lenovo TB710FU / Android 16 / 内核 `6.1.157-android14-11`
判定工具：Duck Detector（`feature/selinux/EVIDENCE.md`，45,735 B）

---

## 一句话结论

**XhovoSU 不是「藏得比我们好」，而是它把 SELinux 类型名整个换成了自建的 `night_*`，Duck Detector 查的那些固定名字（`ksu`、`ksu_file`）在它身上根本不存在。我们沿用了上游名字，一旦 `selinux_hide` 没开，`ksu_file` 就在已加载策略里对 App 完全可见，一测就红。**

---

## 一、Duck Detector 到底怎么判

它的 SELinux 检测器有 6 条判据，与我们相关的是第 3 条 **Context validity**（`EVIDENCE.md:33`）：

> whether non-stock root-tool or Zygisk contexts (including custom file types such as `u:object_r:zygisk_file:s0`) are valid in the loaded policy

以及 `EVIDENCE.md:159`、`:238` 明确写死要探的两个名字：

- `u:r:ksu:s0`
- `u:object_r:ksu_file:s0`

它的判断方式很朴素：**向 `/sys/fs/selinux/context` 写一个上下文，能写成功（返回长度）就是「该类型存在于已加载策略」，写失败 `EINVAL` 就是「不存在」。** 非法类型（比如 `u:object_r:zzznope_file:s0`）永远 `EINVAL`。所以它是一个「策略里有没有这个名字」的存在性探针。

---

## 二、XhovoSU 做了什么

从它 8 个内核模块（`ko2/xh_*.bin`，从 `libksud.so` 里 deflate 解出）中提取 sepolicy 常量，其中 7 个都有这 12 处：

```
    exec u:r:night_root:s0 root -- /data/adb/ksud boot-completed
    exec u:r:night_root:s0 root -- /data/adb/ksud post-fs-data
    exec u:r:night_root:s0 root -- /data/adb/ksud services
night_private_file
night_root
u:object_r:night_private_file:s0
u:r:night_root:s0
night_kmi=XhovoSU-KMI-v1-android16-6.12
night_origin=Night exclusive; personal hobby; KernelSU-derived
```

**逐文件 grep 结果：`u:r:ksu:s0` 与 `u:object_r:ksu_file:s0` 出现次数 = 0（8 个 ko 全是 0）。**

它把自己的 root domain 叫 `night_root`、文件类型叫 `night_private_file`。Duck 去写 `u:r:ksu:s0` → 策略里没有这个类型 → `EINVAL` → 判「隐藏良好」。

它**确实保留了整套 selinux_hide 实现**（`ksu_selinux_hide_*`、`my_write_context`、`backup_sepolicy` 等符号齐全，源路径 `/__w/xhovosu-build/.../kernel/feature/selinux_hide.c`），所以它不是靠删功能过关，而是 **改名 + 隐藏双保险**。

它比我们多两个符号：`ksu_selinux_inode` / `ksu_selinux_inode_init`。反汇编确认这只是给 `ksu_file_wrapper` 取 `inode_security_struct` 偏移用的（`ksu_install_file_wrapper+0x9c` 是唯一调用点），**与检测压制无关**，属于工程实现质量差异，不是它不报的原因。

---

## 三、我们这边实测（关键证据）

### 3.1 探针

自建 probe，`setgid(10000); setuid(10000)` 后读写 `/sys/fs/selinux/context`（模拟 App UID）。对照组 `u:object_r:system_file:s0`（stock，必然合法），负对照 `u:object_r:zzznope_file:s0`（必然 EINVAL）。

### 3.2 开/关 selinux_hide 的对照

| selinux_hide | `u:object_r:ksu_file:s0` | `u:r:ksu:s0` | `system_file`（对照） | `zzznope_file`（负对照） |
|---|---|---|---|---|
| **0（关）** | w=22 **成功** | w=10 **成功** | w=25 成功 | w=-1 EINVAL |
| **1（开）+ 重启** | w=-1 **EINVAL** | w=-1 **EINVAL** | w=25 成功 | w=-1 EINVAL |

**这就是铁证：**
- `selinux_hide` **关着**时，`ksu_file` / `ksu` 两个类型对 App UID 完全合法 —— Duck 一探就中。
- `selinux_hide` **开着**且重启后（backup sepolicy 在 boot 时被捕获），这两个名字对 App UID 变成 `EINVAL` —— 与「不存在」无法区分，Duck 这条判据就过了。

### 3.3 默认值是关的

- `kernel/feature/selinux_hide.c:35`：`static bool ksu_selinux_hide_enabled __read_mostly = false;`
- `userspace/ksud/src/feature.rs` 的 `load_binary_config()`：`.feature_config` 不存在时「using defaults」（空 map，什么都不设）→ 内核保持 false。
- 上游文档也写：`ksu_selinux_hide_enabled defaults to false, and enabling it fails with "please save feature and reboot" until a backup policy was captured at boot`。

**所以：一台刚刷好的越狱，`selinux_hide` 是关的，`ksu_file` 天然可见 —— 这就是「刷完就报 SELinux」的直接原因。**

（我手上这台设备之前显示 enabled，是因为设置里被手动开过，`.feature_config` 里存着 `id=4 value=1`。）

### 3.4 顺带排除了两个「以为是」的原因

- **`/sys/fs/selinux/policy` 明文泄露类型名**：App UID 打开返回 `errno 13 EACCES`，读不到。不是漏洞。
- **timing 探测**（`EVIDENCE.md:238` 成对计时）：`ksu` 中位 625 ns vs 非法上下文 677 ns，比值 0.923，差异在噪声内。不是被打红的原因。

---

## 四、两条修法

### 方案 A：改类型名（与 Xhovo 同路，推荐）

把 `ksu` / `ksu_file` 换成自建名，比如 `yueyu_root` / `yueyu_file`。

改动点（全仓库就这几处是「名字」本身，其余 61 处都引用宏）：

| 文件 | 行 | 内容 |
|---|---|---|
| `kernel/selinux/selinux.h` | 9 | `#define KERNEL_SU_DOMAIN "ksu"` |
| `kernel/selinux/selinux.h` | 10 | `#define KERNEL_SU_FILE "ksu_file"` |
| `kernel/selinux/selinux.h` | 12 | `#define KERNEL_SU_CONTEXT "u:r:" KERNEL_SU_DOMAIN ":s0"` |
| `kernel/selinux/selinux.h` | 13 | `#define KSU_FILE_CONTEXT "u:object_r:" KERNEL_SU_FILE ":s0"` |
| `userspace/ksud/src/restorecon.rs` | 10 | `pub const KSU_CON: &str = "u:object_r:ksu_file:s0";` |
| `userspace/ksud/src/unload.rs` | 30 | `if context == "u:r:ksu:s0" {` |
| `userspace/ksud/src/late_load.rs` | 73 | 注释里的 `u:r:ksu:s0`（仅注释） |

`kernel/selinux/rules.c:87-119`、`kernel/policy/app_profile.c:203/236` 全部走宏，自动跟随。

**代价与注意：**
1. **必须整包重刷**（ko + ksud + manager 一起），旧 ko 对新 manager 不兼容。
2. **文件上下文迁移**：老设备上被 `restorecon` 写成 `u:object_r:ksu_file:s0` 的文件，换名后需要重新 restorecon，否则 open 会被拒。可在 ksud 首次启动时对 `/data/adb/ksu/bin` 等目录跑一遍新 `KSU_CON`。
3. 已有的 `selinux_hide` 可以继续保留（双保险），也可以不管。

**收益：Duck 的 `:ksu:` / `:ksu_file:` 系列探针（含第四段尾巴探针、embedded-NUL 探针、timing 探针）全部失去目标**，因为它们探的是硬编码名字。

### 方案 B：把 selinux_hide 默认打开

在 `ksu_feature_*` 里给 `selinux_hide` 加默认值 1，或首次启动时自动 set 1（需要 boot 时 backup 已捕获，第二次启动才真正生效）。

**缺点：**
- 类型名没变，Duck 第 4/5 条（`:ksu:` 尾巴探针、embedded-NUL 探针）探的是「解析器行为」，不是「名字是否存在」。我们走的是上游 `write_op` patch 路线，没有 backslashxx 那个整页扫描器，这两条**本来就不会命中**，所以不构成风险。
- 但 `my_write_context` 的 backup 路径只有在 App UID 且 backup 存在时才生效，**任何一次开机时序异常（backup 没捕获）就会退回暴露状态**，比改名脆弱。
- 而且「默认开启一个默认关闭的隐藏特性」这件事本身有风险：backup sepolicy 会常驻内存，`ksu_selinux_hide_drop_backup_if_unused()` 也就永远不会释放。

**结论：A 是根治，B 是缓解。建议 A + 保留 B 作为可选开关。**

---

## 五、附：XhovoSU 的 SELinux 之外，它独有的东西（顺带记录）

| 能力 | 说明 |
|---|---|
| 管理器卸载式隐藏 | 开启隐形模式时 `pm uninstall --user 0` 把管理器整个卸掉，APK 镜像到 `/data/adb/xhovo/manager.apk` |
| 通讯录双因素唤回 | 需要「通讯录里存在完全相等的联系人名」+「当前前台正是目标应用」同时满足才装回 |
| root 侧规则引擎 | `rules.conf` 每行 11 段，按「应用 + 手势（长按/连击）」执行 `launch` 或任意 shell |
| 前台监听 | `assets/foreground_watcher/`，进指定应用自动跑脚本 |
| 内置终端 | Night Terminal，`root@night:` 提示符 |
| 卡密商业化 | `POST https://82.158.231.234/api/license/verify`，14 位码 + `sha256("xhovo-device-v1:"+android_id)`，TLS 指纹固定 `b74f7256f0c4f4773b6c49237b6deae1b88817fd555116d7cefece1bcb78ec8d` |
| 卡密弱点 | `expiresAt` 拿到后不落盘，只看 `remembered_key` 非空即放行 → 一次成功离线永久有效 |

它保留上游自更新（`api.github.com/repos/tiann/KernelSU/releases/latest`），会把管理器覆盖成原版 KSU —— 我们没有这个问题（`Downloader.checkNewVersion()` 已改成直接返回空）。
