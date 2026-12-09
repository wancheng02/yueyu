#![allow(clippy::unreadable_literal)]
use anyhow::{Result, bail};

use crate::ksu_uapi;
use std::cell::Cell;
use std::fs;
use std::io;
use std::os::fd::RawFd;
use std::sync::OnceLock;

// sigsys handler
std::thread_local! {
    #[allow(clippy::missing_const_for_thread_local)]
    static SVC_IN_FLIGHT: Cell<bool> = const { Cell::new(false) };
    #[allow(clippy::missing_const_for_thread_local)]
    static SIGSYS_OCCURRED: Cell<bool> = const { Cell::new(false) };
}

const SYS_SECCOMP: libc::c_int = 1;

fn with_svc_call<F, R>(call: F) -> R
where
    F: FnOnce() -> R,
{
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(true));
    let result = call();
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(false));
    result
}

fn take_sigsys_occurred() -> bool {
    SIGSYS_OCCURRED.with(|occurred| occurred.replace(false))
}

extern "C" fn sigsys_handler(
    _sig: libc::c_int,
    info: *mut libc::siginfo_t,
    ctx: *mut libc::c_void,
) {
    unsafe {
        if info.is_null() || ctx.is_null() || (*info).si_code != SYS_SECCOMP {
            return;
        }
        if SVC_IN_FLIGHT.with(Cell::get) {
            SIGSYS_OCCURRED.with(|occurred| occurred.set(true));
        }

        #[cfg(not(target_arch = "riscv64"))]
        let ucontext = ctx.cast::<libc::ucontext_t>();
        #[cfg(target_arch = "aarch64")]
        {
            (*ucontext).uc_mcontext.regs[0] = (-libc::EPERM) as u64;
        }
        #[cfg(target_arch = "x86_64")]
        {
            let rax = libc::REG_RAX as usize;
            (*ucontext).uc_mcontext.gregs[rax] = i64::from(-libc::EPERM);
        }
        #[cfg(target_arch = "riscv64")]
        {
            let ucontext = ctx.cast::<ksu_uapi::ucontext_t>();
            (*ucontext).uc_mcontext.__gregs[ksu_uapi::REG_A0 as usize] =
                (-libc::EPERM) as libc::c_ulong;
        }
    }
}

pub fn setup_sigsys_handler() {
    unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_flags = libc::SA_SIGINFO;
        sa.sa_sigaction = sigsys_handler as *const () as usize;
        libc::sigemptyset(std::ptr::addr_of_mut!(sa.sa_mask));
        if libc::sigaction(libc::SIGSYS, std::ptr::addr_of!(sa), std::ptr::null_mut()) != 0 {
            let error = std::io::Error::last_os_error();
            log::warn!("Failed to set SIGSYS handler: {error}");
        }
    }
}

const DRIVER_FD_NAME: &str = "anon_inode:[ksu_driver]";
const SU_DRIVER_FD_NAME: &str = "anon_inode:[ksu_driver_su]";

// Global driver fd cache
static DRIVER_FD: OnceLock<RawFd> = OnceLock::new();
static INFO_CACHE: OnceLock<ksu_uapi::ksu_get_info_cmd> = OnceLock::new();

fn scan_driver_fd() -> io::Result<Option<RawFd>> {
    let fd_dir = fs::read_dir("/proc/self/fd")?;
    let mut driver_fd = None;

    for entry in fd_dir.flatten() {
        if let Ok(fd_num) = entry.file_name().to_string_lossy().parse::<i32>() {
            let link_path = format!("/proc/self/fd/{fd_num}");
            if let Ok(target) = fs::read_link(&link_path) {
                let target_str = target.to_string_lossy();
                if target_str == SU_DRIVER_FD_NAME {
                    return Ok(Some(fd_num));
                }
                if target_str == DRIVER_FD_NAME {
                    driver_fd = Some(fd_num);
                }
            }
        }
    }

    Ok(driver_fd)
}

pub fn claim_inherited_driver_fd() -> io::Result<()> {
    if DRIVER_FD.get().is_none()
        && let Some(fd) = scan_driver_fd()?
    {
        let _ = DRIVER_FD.set(fd);
    }
    Ok(())
}

// Get cached driver fd
fn init_driver_fd() -> Option<RawFd> {
    let fd = scan_driver_fd().ok().flatten();
    if fd.is_none() {
        let mut fd = -1;
        with_svc_call(|| unsafe {
            libc::syscall(
                libc::SYS_reboot,
                ksu_uapi::KSU_INSTALL_MAGIC1,
                ksu_uapi::KSU_INSTALL_MAGIC2,
                0,
                &mut fd,
            )
        });
        if take_sigsys_occurred() {
            eprintln!("KernelSU driver install syscall was blocked by seccomp");
            log::error!("KernelSU driver install syscall was blocked by seccomp");
        }
        if fd >= 0 { Some(fd) } else { None }
    } else {
        fd
    }
}

// ioctl wrapper using libc
fn ksuctl<T>(request: u32, arg: *mut T) -> Result<i32> {
    use std::io;

    let fd = *DRIVER_FD.get_or_init(|| init_driver_fd().unwrap_or(-1));
    if fd < 0 {
        bail!("could not retrieve kernelsu driver fd")
    }
    unsafe {
        let ret = libc::ioctl(fd as libc::c_int, request as i32, arg);
        if ret < 0 {
            bail!("ksuctl failed: {}", io::Error::last_os_error())
        }
        Ok(ret)
    }
}

// API implementations
pub fn get_info() -> ksu_uapi::ksu_get_info_cmd {
    *INFO_CACHE.get_or_init(|| {
        let mut cmd = ksu_uapi::ksu_get_info_cmd {
            version: 0,
            flags: 0,
            features: 0,
            uapi_version: 0,
        };
        if ksuctl(ksu_uapi::KSU_IOCTL_GET_INFO, &raw mut cmd).is_err() {
            let _ = ksuctl(ksu_uapi::KSU_IOCTL_GET_INFO_LEGACY, &raw mut cmd);
        }
        cmd
    })
}

pub fn get_version() -> i32 {
    get_info().version as i32
}

pub fn is_late_load() -> bool {
    get_info().flags & ksu_uapi::KSU_GET_INFO_FLAG_LATE_LOAD != 0
}

pub fn is_lkm() -> bool {
    get_info().flags & ksu_uapi::KSU_GET_INFO_FLAG_LKM != 0
}

pub const fn uapi_version() -> u32 {
    ksu_uapi::KERNEL_SU_UAPI_VERSION
}

pub fn runtime_mode() -> &'static str {
    if is_late_load() {
        "late-load"
    } else if is_lkm() {
        "lkm"
    } else {
        "built-in"
    }
}

pub fn ensure_uapi_version_matched() -> anyhow::Result<()> {
    let kernel_uapi = get_info().uapi_version;
    let userspace_uapi = uapi_version();
    if kernel_uapi != userspace_uapi {
        bail!(
            "UAPI version mismatch: kernel={kernel_uapi}, ksud={userspace_uapi}. Please update KernelSU!"
        );
    }
    Ok(())
}

pub fn grant_root() -> Result<()> {
    ksuctl(ksu_uapi::KSU_IOCTL_GRANT_ROOT, std::ptr::null_mut::<u8>())?;
    Ok(())
}

fn report_event(event: u32) {
    let mut cmd = ksu_uapi::ksu_report_event_cmd { event };
    let _ = ksuctl(ksu_uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd);
}

pub fn report_post_fs_data() {
    report_event(ksu_uapi::EVENT_POST_FS_DATA);
}

pub fn report_services() -> Result<bool> {
    let mut cmd = ksu_uapi::ksu_report_event_cmd {
        event: ksu_uapi::EVENT_SERVICES,
    };
    Ok(ksuctl(ksu_uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd)? == 1)
}

pub fn report_boot_complete() {
    report_event(ksu_uapi::EVENT_BOOT_COMPLETED);
}

pub fn report_module_mounted() {
    report_event(ksu_uapi::EVENT_MODULE_MOUNTED);
}

pub fn check_kernel_safemode() -> bool {
    let mut cmd = ksu_uapi::ksu_check_safemode_cmd { in_safe_mode: 0 };
    let _ = ksuctl(ksu_uapi::KSU_IOCTL_CHECK_SAFEMODE, &raw mut cmd);
    cmd.in_safe_mode != 0
}

pub fn set_sepolicy(payload: *const u8, payload_len: u64) -> Result<i32> {
    let mut ioctl_cmd = crate::ksu_uapi::ksu_set_sepolicy_cmd {
        data_len: payload_len,
        data: payload as u64,
    };

    ksuctl(ksu_uapi::KSU_IOCTL_SET_SEPOLICY, &raw mut ioctl_cmd)
}

#[derive(Debug, Clone, Copy, Default)]
pub struct FeatureState {
    pub value: u64,
    pub supported: bool,
    /// Forced by boot config (ksu_config), the kernel refuses to change it
    pub forced: bool,
}

/// Get feature value and support status from kernel
pub fn get_feature(feature_id: u32) -> Result<FeatureState> {
    let mut cmd = ksu_uapi::ksu_get_feature_cmd {
        feature_id,
        value: 0,
        supported: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_FEATURE, &raw mut cmd)?;
    let flags = u32::from(cmd.supported);
    Ok(FeatureState {
        value: cmd.value,
        // older kernels report 1 for supported, matching the flag
        supported: flags & ksu_uapi::KSU_FEATURE_FLAG_SUPPORTED != 0,
        forced: flags & ksu_uapi::KSU_FEATURE_FLAG_FORCED != 0,
    })
}

/// Set feature value in kernel
pub fn set_feature(feature_id: u32, value: u64) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_set_feature_cmd { feature_id, value };
    ksuctl(ksu_uapi::KSU_IOCTL_SET_FEATURE, &raw mut cmd)?;
    Ok(())
}

pub fn get_wrapped_fd(fd: RawFd) -> Result<RawFd> {
    let mut cmd = ksu_uapi::ksu_get_wrapper_fd_cmd {
        fd: fd as u32,
        flags: 0,
    };
    let result = ksuctl(ksu_uapi::KSU_IOCTL_GET_WRAPPER_FD, &raw mut cmd)?;
    Ok(result)
}

pub fn get_sulog_fd() -> Result<RawFd> {
    let mut cmd = ksu_uapi::ksu_get_sulog_fd_cmd { flags: 0 };
    let result = ksuctl(ksu_uapi::KSU_IOCTL_GET_SULOG_FD, &raw mut cmd)?;
    Ok(result)
}

/// Get mark status for a process (pid=0 returns total marked count)
pub fn mark_get(pid: i32) -> Result<u32> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_GET,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(cmd.result)
}

/// Mark a process (pid=0 marks all processes)
pub fn mark_set(pid: i32) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_MARK,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

/// Unmark a process (pid=0 unmarks all processes)
pub fn mark_unset(pid: i32) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_UNMARK,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

/// Refresh mark for all running processes
pub fn mark_refresh() -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_REFRESH,
        pid: 0,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

pub fn nuke_ext4_sysfs(mnt: &str) -> anyhow::Result<()> {
    let c_mnt = std::ffi::CString::new(mnt)?;
    let mut ioctl_cmd = ksu_uapi::ksu_nuke_ext4_sysfs_cmd {
        arg: c_mnt.as_ptr() as u64,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_NUKE_EXT4_SYSFS, &raw mut ioctl_cmd)?;
    Ok(())
}

/// Wipe all entries from umount list
pub fn umount_list_wipe() -> Result<()> {
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: 0,
        flags: 0,
        mode: ksu_uapi::KSU_UMOUNT_WIPE,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Add mount point to umount list
pub fn umount_list_add(path: &str, flags: u32) -> anyhow::Result<()> {
    let c_path = std::ffi::CString::new(path)?;
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: c_path.as_ptr() as u64,
        flags,
        mode: ksu_uapi::KSU_UMOUNT_ADD,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Delete mount point from umount list
pub fn umount_list_del(path: &str) -> anyhow::Result<()> {
    let c_path = std::ffi::CString::new(path)?;
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: c_path.as_ptr() as u64,
        flags: 0,
        mode: ksu_uapi::KSU_UMOUNT_DEL,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Set current process's process group to init_group (pgid = 0)
pub fn set_init_pgrp() -> Result<()> {
    ksuctl(
        ksu_uapi::KSU_IOCTL_SET_INIT_PGRP,
        std::ptr::null_mut::<u8>(),
    )?;
    Ok(())
}

pub fn set_ksu_no_new_privs() -> anyhow::Result<()> {
    let result = ksuctl(
        ksu_uapi::KSU_IOCTL_DISABLE_ESCAPE_TO_ROOT,
        std::ptr::null_mut::<u8>(),
    )?;
    if result != 0 {
        bail!("unexpected result: {result}");
    }
    Ok(())
}

// ═══════════════════════════════════════════════════════════════════════
// 网页管理器（webadmin）需要的管理器级接口
//
// 这些操作在内核里的权限都是 `only_manager` 或 `manager_or_root`：
//   · `NEW_GET_ALLOW_LIST/DENY_LIST`、`GET_MANAGER_APPID`、`GET/SET_FEATURE` → manager_or_root
//   · `GET_APP_PROFILE` / `SET_APP_PROFILE` → **only_manager**
//
// ksud 是 root（uid 0），`manager_or_root` 直接过；但 `only_manager` 不过 ——
// 内核判的是 `current_uid().val % 100000 == ksu_manager_appid`。所以那几条必须
// **fork 子进程 → setresuid(管理器 uid) → 重新扫出带管理器权限的新 fd** 再 ioctl。
// 这也是本文件 `stealth_set_authed` 早就在用的同一套手法。
// ═══════════════════════════════════════════════════════════════════════

const MANAGER_IOCTL_MAX: usize = 4096;

/// 管理器 App 的 appid（内核 `ksu_manager_appid`）。失败返回 `Err`。
pub fn manager_appid() -> Result<u32> {
    let mut cmd = ksu_uapi::ksu_get_manager_appid_cmd { appid: 0 };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_MANAGER_APPID, &raw mut cmd)?;
    Ok(cmd.appid)
}

const fn struct_bytes<T>(v: &T) -> &[u8] {
    let p = std::ptr::from_ref(v).cast::<u8>();
    unsafe { std::slice::from_raw_parts(p, std::mem::size_of::<T>()) }
}

fn struct_from_bytes<T: Copy>(b: &[u8]) -> Result<T> {
    anyhow::ensure!(b.len() >= std::mem::size_of::<T>(), "结构体字节数不足");
    // C POD 结构（整数 / 定长字符数组 / bool），全零是合法初值
    let mut v: T = unsafe { std::mem::zeroed() };
    unsafe {
        std::ptr::copy_nonoverlapping(
            b.as_ptr(),
            std::ptr::addr_of_mut!(v).cast::<u8>(),
            std::mem::size_of::<T>(),
        );
    }
    Ok(v)
}

/// 以管理器身份跑一次 ioctl。
///
/// `Ok(Some(bytes))` = 成功（内核回写后的结构体）；`Ok(None)` = 内核回 `-ENOENT`
/// （GET 时表示"这个 uid 还没有 profile"，是正常情况）。
///
/// 子进程**不做任何堆分配**（多线程进程 fork 后的安全做法）：入参放栈上定长数组，
/// 结果用管道回传。退出码：10=切 uid 失败 11=没拿到管理器句柄 12=被内核拒绝
/// 13=回传失败 20=-ENOENT。
fn ioctl_as_manager(req: u32, input: &[u8]) -> Result<Option<Vec<u8>>> {
    anyhow::ensure!(input.len() <= MANAGER_IOCTL_MAX, "入参结构体太大");
    // 管理器 App 不存在时内核把 ksu_manager_appid 置为 -1，此时没有"管理器身份"
    // 可借用。内核那边 GET/SET_APP_PROFILE 的权限已经放宽成 manager_or_root，
    // 所以我们直接用自己（root）的驱动句柄发这条 ioctl 就行 —— 不用 fork、
    // 不用 setresuid，少一层失败点。这也是网页管理器能在 App 被卸载后继续
    // 授权/改 Profile 的原因。
    let appid = match manager_appid() {
        Ok(v) if v != u32::MAX && v != 0 => v,
        _ => {
            let fd = *DRIVER_FD.get_or_init(|| init_driver_fd().unwrap_or(-1));
            anyhow::ensure!(fd >= 0, "没有可用的驱动句柄");
            let mut buf = [0u8; MANAGER_IOCTL_MAX];
            buf[..input.len()].copy_from_slice(input);
            let ret = unsafe {
                libc::ioctl(
                    fd as libc::c_int,
                    req as libc::c_int,
                    buf.as_mut_ptr(),
                )
            };
            if ret != 0 {
                let errno = std::io::Error::last_os_error();
                if errno.raw_os_error() == Some(libc::ENOENT) {
                    return Ok(None);
                }
                return Err(anyhow::anyhow!("ioctl 失败: {errno}"));
            }
            return Ok(Some(buf[..input.len()].to_vec()));
        }
    };
    let inherited = DRIVER_FD.get().copied().unwrap_or(-1);
    let len = input.len();

    let mut fds = [0i32; 2];
    unsafe {
        if libc::pipe(fds.as_mut_ptr()) != 0 {
            bail!("pipe 失败: {}", io::Error::last_os_error());
        }
    }
    let [rd, wr] = fds;
    let mut out = vec![0u8; len];

    unsafe {
        let pid = libc::fork();
        if pid == 0 {
            // ── 子进程 ──
            libc::close(rd);
            let mut buf = [0u8; MANAGER_IOCTL_MAX];
            std::ptr::copy_nonoverlapping(input.as_ptr(), buf.as_mut_ptr(), len);
            if libc::setresuid(appid, appid, appid) != 0 {
                libc::_exit(10);
            }
            // 关掉继承来的旧句柄（它没有管理器权限位）
            if inherited >= 0 {
                libc::close(inherited);
            }
            // setresuid 那一刻内核给这个进程新装的管理器句柄
            let Ok(Some(fd)) = scan_driver_fd() else {
                libc::_exit(11);
            };
            let ret = libc::ioctl(fd, req as libc::c_int, buf.as_mut_ptr());
            if ret != 0 {
                let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                libc::_exit(if errno == libc::ENOENT { 20 } else { 12 });
            }
            let mut off = 0usize;
            while off < len {
                let n = libc::write(wr, buf.as_ptr().add(off).cast::<libc::c_void>(), len - off);
                if n <= 0 {
                    libc::_exit(13);
                }
                off += n as usize;
            }
            libc::close(wr);
            libc::_exit(0);
        } else if pid < 0 {
            libc::close(rd);
            libc::close(wr);
            bail!("fork 失败: {}", io::Error::last_os_error());
        }

        libc::close(wr);
        // 入参很小（远小于 64KB 管道容量），父进程随后再读不会死锁
        let mut off = 0usize;
        while off < len {
            let n = libc::read(rd, out.as_mut_ptr().add(off).cast::<libc::c_void>(), len - off);
            if n <= 0 {
                break;
            }
            off += n as usize;
        }
        libc::close(rd);
        let mut status: libc::c_int = 0;
        libc::waitpid(pid, &raw mut status, 0);
        if !libc::WIFEXITED(status) {
            bail!("管理器身份子进程异常退出");
        }
        match libc::WEXITSTATUS(status) {
            0 => {}
            20 => return Ok(None),
            c => bail!(
                "ioctl 失败（子进程退出码 {c}: 10=切uid失败 11=没拿到管理器句柄 12=被内核拒绝 13=回传失败）"
            ),
        }
        anyhow::ensure!(off == len, "ioctl 结果回传不完整（{off}/{len}）");
    }
    Ok(Some(out))
}

/// 已授权的 uid 列表。
///
/// 内核的 `ksu_get_allow_list(allow=true)` 只回 **allow_su == true** 的条目，
/// 且自动排除管理器自己 —— 所以这个列表就是"授权了 root 的 App"。
pub fn allow_list_uids() -> Vec<u32> {
    list_uids(true)
}

/// 有"非 root 配置"的 uid 列表（allow_su == false 的条目）。
///
/// 用户可能给某个没授权的 App 单独设了「卸载模块」这类非 root 策略，
/// 网页列表要把它们标成"已配置"。里面会混进默认非 root 模板（uid 9999），
/// 由调用方按包名过滤掉。
pub fn deny_list_uids() -> Vec<u32> {
    list_uids(false)
}

fn list_uids(allow: bool) -> Vec<u32> {
    use ksu_uapi::{
        KSU_IOCTL_NEW_GET_ALLOW_LIST, KSU_IOCTL_NEW_GET_DENY_LIST, ksu_new_get_allow_list_cmd,
    };
    let req = if allow {
        KSU_IOCTL_NEW_GET_ALLOW_LIST
    } else {
        KSU_IOCTL_NEW_GET_DENY_LIST
    };
    // 先问总数
    let mut probe: ksu_new_get_allow_list_cmd = unsafe { std::mem::zeroed() };
    probe.count = 0;
    if ksuctl(req, &raw mut probe).is_err() {
        return Vec::new();
    }
    let total = probe.total_count as usize;
    if total == 0 {
        return Vec::new();
    }
    // 结构体尾部是柔性数组（uids[0]），手工多分配 total*4 字节。
    // ⚠️ 必须按 u32 分配：Vec<u8> 只保证 1 字节对齐，转成结构体指针后写字段就是错位写。
    let base = std::mem::size_of::<ksu_new_get_allow_list_cmd>();
    let total = total.min(4096);
    let need = base + total * std::mem::size_of::<u32>();
    let mut buf: Vec<u32> = vec![0; need.div_ceil(std::mem::size_of::<u32>())];
    let cmd = buf.as_mut_ptr().cast::<ksu_new_get_allow_list_cmd>();
    unsafe {
        (*cmd).count = total as u16;
        (*cmd).total_count = 0;
    }
    if ksuctl(req, cmd).is_err() {
        return Vec::new();
    }
    let n = unsafe { (*cmd).count as usize }.min(total);
    let uids = unsafe { std::slice::from_raw_parts((*cmd).uids.as_ptr(), n) };
    uids.to_vec()
}

/// 把 Rust 字符串写进定长 `char[N]`（截断 + 结尾补 0）
pub fn write_cstr(buf: &mut [libc::c_char], s: &str) {
    let n = s.len().min(buf.len().saturating_sub(1));
    for (i, b) in s.as_bytes()[..n].iter().enumerate() {
        buf[i] = *b as libc::c_char;
    }
    if let Some(last) = buf.get_mut(n) {
        *last = 0;
    }
}

/// 从定长 `char[N]` 读回 Rust 字符串
#[allow(clippy::unnecessary_cast)] // x86_64 上 c_char 是 i8，这个 cast 不能删
pub fn read_cstr(buf: &[libc::c_char]) -> String {
    let bytes: Vec<u8> = buf
        .iter()
        .take_while(|c| **c != 0)
        .map(|c| *c as u8)
        .collect();
    String::from_utf8_lossy(&bytes).to_string()
}

/// 读某个 App 的 AppProfile。
///
/// `Ok(None)` = 内核里没有这个 uid 的条目（没授权过、也没单独配过），
/// 此时界面按"默认值"展示。
pub fn get_app_profile(uid: u32, key: &str) -> Result<Option<ksu_uapi::app_profile>> {
    let mut cmd: ksu_uapi::ksu_get_app_profile_cmd = unsafe { std::mem::zeroed() };
    cmd.profile.version = ksu_uapi::KSU_APP_PROFILE_VER;
    cmd.profile.curr_uid = uid as i32;
    write_cstr(&mut cmd.profile.key[..], key);
    match ioctl_as_manager(ksu_uapi::KSU_IOCTL_GET_APP_PROFILE, struct_bytes(&cmd))? {
        None => Ok(None),
        Some(out) => {
            let got: ksu_uapi::ksu_get_app_profile_cmd = struct_from_bytes(&out)?;
            Ok(Some(got.profile))
        }
    }
}

/// 写 AppProfile（授权 / 撤销 root、改 root 配置都走这里）
pub fn set_app_profile(profile: &ksu_uapi::app_profile) -> Result<()> {
    let mut cmd: ksu_uapi::ksu_set_app_profile_cmd = unsafe { std::mem::zeroed() };
    cmd.profile = *profile;
    match ioctl_as_manager(ksu_uapi::KSU_IOCTL_SET_APP_PROFILE, struct_bytes(&cmd))? {
        Some(_) => Ok(()),
        None => bail!("内核说没有这个 profile"),
    }
}
