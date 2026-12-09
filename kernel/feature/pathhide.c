// SPDX-License-Identifier: GPL-2.0
/*
 * path_hide - answer the access oracle like a stock boot.
 *
 * A device that never had a root manager has no /data/adb at all, so every
 * probe of that path returns -ENOENT. A device running us returns a directory,
 * which is exactly the signal detectors look for. SELinux can only deny an
 * access (-EACCES), and -EACCES versus -ENOENT is itself a fingerprint, so the
 * hiding has to happen in the syscall path where we can forge ENOENT.
 *
 * Scope: /data/adb and everything below it. Root, the manager and allowlisted
 * uids keep the real view (they need to read modules, scripts and mirrors).
 */

#include <linux/cred.h>
#include <linux/dcache.h>
#include <linux/file.h>
#include <linux/fs.h>
#include <linux/kernel.h>
#include <linux/kstrtox.h>
#include <linux/limits.h>
#include <linux/mm.h>
#include <linux/atomic.h>
#include <linux/namei.h>
#include <linux/path.h>
#include <linux/slab.h>
#include <linux/string.h>
#include <linux/types.h>
#include <linux/uaccess.h>
#include <linux/version.h>
#include <linux/rcupdate.h>
#include <linux/sched.h>

#include "arch.h"
#include "klog.h" // IWYU pragma: keep
#include "policy/allowlist.h"
#include "policy/feature.h"
#include "manager/manager_identity.h"
#include "hook/syscall_hook.h"
#include "feature/pathhide.h"

/* First app uid; below this we are root/system/shell and must see the truth. */
#define KSU_PATH_HIDE_APP_UID 10000
#define KSU_PATH_HIDE_MAX 128

static bool ksu_path_hide_enabled __read_mostly = true;

static int path_hide_feature_get(u64 *value)
{
    *value = ksu_path_hide_enabled ? 1 : 0;
    return 0;
}

static void path_hide_load_forced(void);
static void path_hide_load_paths(void);

static int path_hide_feature_set(u64 value)
{
    bool enable = value != 0;

    if (value == 2) {
        path_hide_load_forced();
        path_hide_load_paths();
        return 0;
    }
    ksu_path_hide_enabled = enable;
    pr_info("path_hide: set to %d\n", enable);
    return 0;
}

/* ---- per-app forced list ------------------------------------------------
 * The manager keeps a list of app uids that must not see /data/adb even when
 * the global switch is off. Reload happens only on demand (feature value 2),
 * never on the syscall path.
 */
#define PATH_HIDE_FORCED_MAX 64
#define PATH_HIDE_FORCED_BUF 1024
#define PATH_HIDE_FORCED_FILE "/data/adb/yueyu/pathhide.list"

static uid_t path_hide_forced[PATH_HIDE_FORCED_MAX];
static int path_hide_forced_count;

static void path_hide_load_forced(void)
{
    struct file *f;
    char *buf;
    loff_t pos = 0;
    ssize_t n;
    int count = 0;
    char *p;

    buf = kmalloc(PATH_HIDE_FORCED_BUF, GFP_KERNEL);
    if (!buf)
        return;
    f = filp_open(PATH_HIDE_FORCED_FILE, O_RDONLY, 0);
    if (IS_ERR(f)) {
        kfree(buf);
        path_hide_forced_count = 0;
        pr_info("path_hide: no forced list (%ld)\n", PTR_ERR(f));
        return;
    }
    n = kernel_read(f, buf, PATH_HIDE_FORCED_BUF - 1, &pos);
    filp_close(f, NULL);
    if (n <= 0) {
        kfree(buf);
        path_hide_forced_count = 0;
        return;
    }
    buf[n] = '\0';
    p = buf;
    for (;;) {
        unsigned long long v;
        char *tok;

        while (*p == '\n' || *p == '\r' || *p == ' ' || *p == '\t')
            p++;
        if (!*p)
            break;
        tok = p;
        while (*p && *p != '\n' && *p != '\r' && *p != ' ' && *p != '\t')
            p++;
        if (*p)
            *p++ = '\0';
        if (kstrtoull(tok, 10, &v) == 0 && v >= 10000 && v < 200000 &&
            count < PATH_HIDE_FORCED_MAX)
            path_hide_forced[count++] = (uid_t)v;
    }
    kfree(buf);
    path_hide_forced_count = count;
    pr_info("path_hide: loaded %d forced uid(s)\n", count);
}

static bool uid_is_forced(uid_t uid)
{
    int i;

    for (i = 0; i < path_hide_forced_count; i++)
        if (path_hide_forced[i] == uid)
            return true;
    return false;
}

static const struct ksu_feature_handler path_hide_handler = {
    .feature_id = KSU_FEATURE_PATH_HIDE,
    .name = "path_hide",
    .get_handler = path_hide_feature_get,
    .set_handler = path_hide_feature_set,
};


/* ---- global layer -------------------------------------------------------
 * The dispatcher above only runs for tasks KSU marked (root/shell/zygote/
 * allowlisted), so plain apps never reached it. These wrappers replace the
 * syscall table entries themselves, which every task goes through.
 */
static syscall_fn_t path_hide_orig_newfstatat;
static syscall_fn_t path_hide_orig_faccessat;
static syscall_fn_t path_hide_orig_openat;
static syscall_fn_t path_hide_orig_statx;
static syscall_fn_t path_hide_orig_statfs;
static syscall_fn_t path_hide_orig_getdents64;
#ifdef __NR_faccessat2
static syscall_fn_t path_hide_orig_faccessat2;
#endif

long __nocfi path_hide_sys_newfstatat(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 2))
        return -ENOENT;
    return path_hide_orig_newfstatat(regs);
}

long __nocfi path_hide_sys_faccessat(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 2))
        return -ENOENT;
    return path_hide_orig_faccessat(regs);
}

#ifdef __NR_faccessat2
long __nocfi path_hide_sys_faccessat2(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 2))
        return -ENOENT;
    return path_hide_orig_faccessat2(regs);
}
#endif

long __nocfi path_hide_sys_openat(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 2))
        return -ENOENT;
    return path_hide_orig_openat(regs);
}

long __nocfi path_hide_sys_statx(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 2))
        return -ENOENT;
    return path_hide_orig_statx(regs);
}

long __nocfi path_hide_sys_statfs(const struct pt_regs *regs)
{
    if (ksu_path_hide_block(regs, 1))
        return -ENOENT;
    return path_hide_orig_statfs(regs);
}

long __nocfi path_hide_sys_getdents64(const struct pt_regs *regs)
{
    return ksu_path_hide_getdents64_orig(path_hide_orig_getdents64, (struct pt_regs *)regs);
}

static void path_hide_install_global(void)
{
    ksu_syscall_table_hook(__NR_newfstatat, path_hide_sys_newfstatat, &path_hide_orig_newfstatat);
    ksu_syscall_table_hook(__NR_faccessat, path_hide_sys_faccessat, &path_hide_orig_faccessat);
#ifdef __NR_faccessat2
    ksu_syscall_table_hook(__NR_faccessat2, path_hide_sys_faccessat2, &path_hide_orig_faccessat2);
#endif
    ksu_syscall_table_hook(__NR_openat, path_hide_sys_openat, &path_hide_orig_openat);
    ksu_syscall_table_hook(__NR_statx, path_hide_sys_statx, &path_hide_orig_statx);
    ksu_syscall_table_hook(__NR_statfs, path_hide_sys_statfs, &path_hide_orig_statfs);
    ksu_syscall_table_hook(__NR_getdents64, path_hide_sys_getdents64, &path_hide_orig_getdents64);
    pr_info("path_hide: global syscall table layer installed\n");
}

static void path_hide_remove_global(void)
{
    ksu_syscall_table_unhook(__NR_newfstatat);
    ksu_syscall_table_unhook(__NR_faccessat);
#ifdef __NR_faccessat2
    ksu_syscall_table_unhook(__NR_faccessat2);
#endif
    ksu_syscall_table_unhook(__NR_openat);
    ksu_syscall_table_unhook(__NR_statx);
    ksu_syscall_table_unhook(__NR_statfs);
    ksu_syscall_table_unhook(__NR_getdents64);
}

/* ---- hidden path list ---------------------------------------------------
 * Default entry is /data/adb (the stock device never had it, so -ENOENT is the
 * honest answer). The manager may append extra absolute paths to
 * /data/adb/yueyu/pathhide.paths, one per line; entries are canonicalised and
 * matched by string prefix on a '/' boundary, with a dentry fallback for
 * aliases such as /proc/1/root/x.
 */
#define KSU_PATH_HIDE_LIST_MAX 16
#define KSU_PATH_HIDE_ENTRY_MAX 192
#define KSU_PATH_HIDE_FILE "/data/adb/yueyu/pathhide.paths"

static char ksu_hidden[KSU_PATH_HIDE_LIST_MAX][KSU_PATH_HIDE_ENTRY_MAX];
static int ksu_hidden_count;
static struct path ksu_hidden_path[KSU_PATH_HIDE_LIST_MAX];
static bool ksu_hidden_path_ok[KSU_PATH_HIDE_LIST_MAX];

static bool ksu_hidden_ready;

/*
 * Canonicalise an absolute path: collapse duplicate '/', drop "/./" and refuse
 * anything containing "..". Returns false when the input is not usable.
 */
static bool path_hide_canon(const char *raw, char *out, int cap)
{
    int o = 0;

    if (!raw || raw[0] != '/' || cap < 2)
        return false;
    out[o++] = '/';
    raw++;
    while (*raw) {
        const char *seg = raw;
        int len;

        while (*raw && *raw != '/')
            raw++;
        len = (int)(raw - seg);
        if (len == 0) {
            if (*raw)
                raw++;
            continue;
        }
        if (len == 1 && seg[0] == '.') {
            if (*raw)
                raw++;
            continue;
        }
        if (len == 2 && seg[0] == '.' && seg[1] == '.')
            return false;
        if (o > 1) {
            if (o + 1 >= cap)
                return false;
            out[o++] = '/';
        }
        if (o + len >= cap)
            return false;
        memcpy(out + o, seg, len);
        o += len;
        if (*raw)
            raw++;
    }
    out[o] = '\0';
    return true;
}

static bool path_hide_prefix(const char *path, const char *base)
{
    size_t n = strlen(base);

    if (strncmp(path, base, n) != 0)
        return false;
    if (path[n] == '\0')
        return true;
    return path[n] == '/';
}

static bool path_hide_match_any(const char *raw)
{
    char path[KSU_PATH_HIDE_ENTRY_MAX];
    int i;

    if (!ksu_hidden_count)
        return false;
    if (!path_hide_canon(raw, path, sizeof(path)))
        return false;
    for (i = 0; i < ksu_hidden_count; i++)
        if (path_hide_prefix(path, ksu_hidden[i]))
            return true;
    return false;
}

static bool path_hide_entry_dup(const char *path, int limit)
{
    int i;

    for (i = 0; i < limit; i++)
        if (!strcmp(ksu_hidden[i], path))
            return true;
    return false;
}

static void ksu_hidden_release(void)
{
    int i;

    for (i = 0; i < KSU_PATH_HIDE_LIST_MAX; i++) {
        if (ksu_hidden_path_ok[i]) {
            path_put(&ksu_hidden_path[i]);
            ksu_hidden_path_ok[i] = false;
        }
    }
}

static void ksu_hidden_add(const char *path)
{
    int idx = ksu_hidden_count;

    if (idx >= KSU_PATH_HIDE_LIST_MAX)
        return;
    if (strlen(path) >= KSU_PATH_HIDE_ENTRY_MAX)
        return;
    strscpy(ksu_hidden[idx], path, KSU_PATH_HIDE_ENTRY_MAX);
    ksu_hidden_count++;
    if (kern_path(path, LOOKUP_FOLLOW, &ksu_hidden_path[idx]) == 0)
        ksu_hidden_path_ok[idx] = true;
}

static void path_hide_load_paths(void)
{
    struct file *f;
    char *buf;
    char path[KSU_PATH_HIDE_ENTRY_MAX];
    loff_t pos = 0;
    ssize_t n;
    char *p;
    int before;

    ksu_hidden_release();
    ksu_hidden_count = 0;

    buf = kmalloc(PATH_MAX, GFP_KERNEL);
    if (!buf) {
        ksu_hidden_add("/data/adb");
        ksu_hidden_ready = true;
        return;
    }

    f = filp_open(KSU_PATH_HIDE_FILE, O_RDONLY, 0);
    if (IS_ERR(f)) {
        kfree(buf);
        ksu_hidden_add("/data/adb");
        ksu_hidden_ready = true;
        pr_info("path_hide: no extra path list (%ld)\n", PTR_ERR(f));
        return;
    }
    n = kernel_read(f, buf, PATH_MAX - 1, &pos);
    filp_close(f, NULL);
    if (n <= 0) {
        kfree(buf);
        ksu_hidden_add("/data/adb");
        ksu_hidden_ready = true;
        return;
    }
    buf[n] = '\0';
    p = buf;
    while (*p) {
        char *line = p;
        char *eol;

        while (*p && *p != '\n')
            p++;
        eol = p;
        if (*p)
            p++;
        while (*line == ' ' || *line == '\t')
            line++;
        while (eol > line && (eol[-1] == ' ' || eol[-1] == '\t' || eol[-1] == '\r'))
            eol--;
        *eol = '\0';
        if (*line != '/' || *line == '#')
            continue;
        if (!path_hide_canon(line, path, sizeof(path)))
            continue;
        if (path_hide_entry_dup(path, ksu_hidden_count))
            continue;
        ksu_hidden_add(path);
    }
    kfree(buf);

    before = ksu_hidden_count;
    if (!path_hide_entry_dup("/data/adb", ksu_hidden_count))
        ksu_hidden_add("/data/adb");
    ksu_hidden_ready = true;
    pr_info("path_hide: %d path(s) hidden (%d from file)\n", ksu_hidden_count, before);
}

/* Equal to, or below, one of the cached hidden dentries. dentry comparison
 * (not string prefix) is what makes /proc/1/root/data/adb and symlinked
 * aliases collapse onto the same answer. */
static bool dentry_within_hidden(const struct dentry *dentry)
{
    int i;

    if (!dentry || !ksu_hidden_ready)
        return false;
    for (i = 0; i < ksu_hidden_count; i++) {
        const struct dentry *d = dentry;
        int depth;

        if (!ksu_hidden_path_ok[i])
            continue;
        for (depth = 0; depth < 64 && d; depth++) {
            if (d == ksu_hidden_path[i].dentry)
                return true;
            if (d == d->d_parent)
                break;
            d = d->d_parent;
        }
    }
    return false;
}

static bool task_exe_within_hidden(struct task_struct *task)
{
    struct mm_struct *mm = task->mm;
    struct file *exe;
    bool ret = false;

    if (!mm)
        return false;
    task_lock(task);
    exe = mm->exe_file;
    if (exe)
        ret = dentry_within_hidden(exe->f_path.dentry);
    task_unlock(task);
    return ret;
}

static bool dirfd_within_hidden(int fd)
{
    struct fd f;
    bool ret = false;

    f = fdget(fd);
    if (f.file)
        ret = dentry_within_hidden(f.file->f_path.dentry);
    fdput(f);
    return ret;
}

static bool kern_path_within_hidden(const char *name)
{
    struct path p;
    bool ret;

    if (kern_path(name, LOOKUP_FOLLOW, &p))
        return false;
    ret = dentry_within_hidden(p.dentry);
    path_put(&p);
    return ret;
}

/* ---- caller filtering --------------------------------------------------- */

/*
 * Who is allowed to see /data/adb?
 *
 * The old rule was `uid < 10000`, which let *every* root process through:
 * root is uid 0, so any checker that was granted root (MT Manager, a root
 * shell, a detector) could simply list the directory. Identity, not uid:
 *
 *   1. the kernel itself and our own daemons (pid 1/2, ksud, ksuinit)
 *   2. programs whose own image lives under /data/adb (our scripts, ksud)
 *   3. the manager app itself
 *   4. anything the manager spawned (root shells, patchers): walk the
 *      ancestor chain and accept a manager-owned ancestor
 */
static bool task_uid_is_manager(const struct task_struct *task)
{
    const struct cred *cred;
    bool ret;

    rcu_read_lock();
    cred = __task_cred(task);
    ret = cred && is_uid_manager(cred->uid.val);
    rcu_read_unlock();
    return ret;
}

static bool has_manager_ancestor(void)
{
    struct task_struct *p = current;
    bool found = false;
    int depth;

    rcu_read_lock();
    for (depth = 0; depth < 12; depth++) {
        struct task_struct *parent = rcu_dereference(p->real_parent);

        if (!parent || parent == p)
            break;
        if (task_uid_is_manager(parent)) {
            found = true;
            break;
        }
        p = parent;
    }
    rcu_read_unlock();
    return found;
}

static bool caller_keeps_view(void)
{
    if (current->pid == 1 || current->pid == 2)
        return true;
    if (!strcmp(current->comm, "ksud") || !strcmp(current->comm, "ksuinit") ||
        !strcmp(current->comm, "kernelsud"))
        return true;
    if (task_exe_within_hidden(current))
        return true;
    if (task_uid_is_manager(current))
        return true;
    if (has_manager_ancestor())
        return true;
    return false;
}

static unsigned long reg_parm(const struct pt_regs *regs, int parm)
{
    switch (parm) {
    case 1:
        return PT_REGS_SYSCALL_PARM1(regs);
    case 2:
        return PT_REGS_PARM2(regs);
    case 3:
        return PT_REGS_PARM3(regs);
    default:
        return 0;
    }
}

static bool user_path_is_hidden(const struct pt_regs *regs, int parm)
{
    char path[KSU_PATH_HIDE_MAX];
    const char __user *fn;
    long n;

    fn = (const char __user *)untagged_addr(reg_parm(regs, parm));
    if (!fn)
        return false;

    memset(path, 0, sizeof(path));
    n = strncpy_from_user_nofault(path, fn, sizeof(path) - 1);
    if (n < 0)
        return false;

    if (path_hide_match_any(path))
        return true;

    /* Cheap string match misses two real bypasses:
     *   /proc/1/root/data/adb            (different prefix, same inode)
     *   openat(dirfd_of_/data, "adb/ksud")  (relative path)
     * Resolve those instead of trusting the text. */
    if (path[0] == '/') {
        if (!strstr(path, "/root/"))
            return false;
        return kern_path_within_hidden(path);
    }
    return dirfd_within_hidden((int)PT_REGS_SYSCALL_PARM1(regs));
}

/* Debug: log the first PATH_HIDE_DEBUG_BUDGET matches so we can tell
 * "hook never reached" apart from "caller kept the view". */
#define PATH_HIDE_DEBUG_BUDGET 60
static atomic_t path_hide_debug_hits = ATOMIC_INIT(0);

bool ksu_path_hide_block(const struct pt_regs *regs, int parm)
{
    bool keep;
    bool forced = uid_is_forced(current_uid().val);

    if (!ksu_path_hide_enabled && !forced)
        return false;
    if (!user_path_is_hidden(regs, parm))
        return false;

    keep = caller_keeps_view();
    if (forced && !task_uid_is_manager(current))
        keep = false;
    /* Only app-range callers are interesting: boot-time root traffic ate the
     * whole budget in the previous build. */
    if ((!keep || current_uid().val >= KSU_PATH_HIDE_APP_UID) &&
        atomic_read(&path_hide_debug_hits) < PATH_HIDE_DEBUG_BUDGET) {
        atomic_inc(&path_hide_debug_hits);
        pr_info("path_hide: hit uid=%d keep=%d pid=%d parm=%d comm=%s\n",
                current_uid().val, keep, current->pid, parm, current->comm);
    }
    return !keep;
}

/* Bridge path: the table still points at the real syscall there. */
long ksu_path_hide_getdents64(int orig_nr, struct pt_regs *regs)
{
    return ksu_path_hide_getdents64_orig(ksu_syscall_table[orig_nr], regs);
}

/*
 * stat() is not the only oracle: a caller can list the parent directory and see
 * the hidden name. Filter entries whose full path (dir + name) matches one of
 * the hidden paths, and drop everything when the directory itself is hidden.
 */
struct ksu_dirent64 {
    u64 d_ino;
    s64 d_off;
    u16 d_reclen;
    u8 d_type;
    char d_name[];
};

/* Path of the directory behind fd, as seen by the kernel (no user input). */
static bool fd_dir_path(int fd, char *buf, int cap)
{
    struct fd f;
    char *tmp;
    char *p;
    bool ok = false;

    tmp = kmalloc(PATH_MAX, GFP_KERNEL);
    if (!tmp)
        return false;
    f = fdget(fd);
    if (f.file) {
        p = d_path(&f.file->f_path, tmp, PATH_MAX);
        if (!IS_ERR(p) && p[0] == '/') {
            if (strlen(p) < (size_t)cap) {
                strcpy(buf, p);
                ok = true;
            }
        }
    }
    fdput(f);
    kfree(tmp);
    return ok;
}

long ksu_path_hide_getdents64_orig(syscall_fn_t orig, struct pt_regs *regs)
{
    int fd = (int)PT_REGS_SYSCALL_PARM1(regs);
    char __user *ubuf = (char __user *)PT_REGS_PARM2(regs);
    unsigned int count = (unsigned int)PT_REGS_PARM3(regs);
    unsigned long off = 0, out = 0;
    char dir[KSU_PATH_HIDE_ENTRY_MAX];
    char full[KSU_PATH_HIDE_ENTRY_MAX * 2];
    char *kbuf;
    long ret;
    bool dir_hidden;

    ret = orig(regs);
    if (ret <= 0)
        return ret;
    if ((!ksu_path_hide_enabled && !uid_is_forced(current_uid().val)) ||
        caller_keeps_view())
        return ret;
    if (!ubuf || count < sizeof(struct ksu_dirent64) || count > 65536)
        return ret;
    if (!fd_dir_path(fd, dir, sizeof(dir)))
        return ret;

    dir_hidden = path_hide_match_any(dir);

    kbuf = kmalloc(count, GFP_KERNEL);
    if (!kbuf)
        return ret;
    if (copy_from_user(kbuf, ubuf, ret)) {
        kfree(kbuf);
        return ret;
    }

    while (off + sizeof(struct ksu_dirent64) <= (unsigned long)ret) {
        struct ksu_dirent64 *d = (struct ksu_dirent64 *)(kbuf + off);
        bool drop = false;

        if (d->d_reclen < sizeof(struct ksu_dirent64) || off + d->d_reclen > (unsigned long)ret)
            break;

        if (dir_hidden) {
            drop = true;
        } else if (strcmp(d->d_name, ".") != 0 && strcmp(d->d_name, "..") != 0) {
            int n = snprintf(full, sizeof(full), "%s/%s", strcmp(dir, "/") ? dir : "", d->d_name);

            if (n > 0 && (size_t)n < sizeof(full))
                drop = path_hide_match_any(full);
        }

        if (!drop) {
            if (out != off)
                memmove(kbuf + out, d, d->d_reclen);
            out += d->d_reclen;
        }
        off += d->d_reclen;
    }

    if (out != (unsigned long)ret) {
        /* Shorten the result. If the copy back fails the user buffer still
         * holds the unfiltered entries, so keep the original length rather
         * than a length the caller cannot trust. */
        if (copy_to_user(ubuf, kbuf, out) == 0)
            ret = (long)out;
    }

    kfree(kbuf);
    return ret;
}

void __init ksu_path_hide_init(void)
{
    if (ksu_register_feature_handler(&path_hide_handler))
        pr_err("Failed to register path_hide feature handler\n");

    path_hide_load_paths();
    path_hide_load_forced();
    path_hide_install_global();
    pr_info("path_hide: init, enabled=%d paths=%d\n", ksu_path_hide_enabled, ksu_hidden_count);
}

void __exit ksu_path_hide_exit(void)
{
    path_hide_remove_global();
    ksu_hidden_release();
    ksu_unregister_feature_handler(KSU_FEATURE_PATH_HIDE);
}
