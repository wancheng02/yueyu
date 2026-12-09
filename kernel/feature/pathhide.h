#ifndef __KSU_H_PATH_HIDE
#define __KSU_H_PATH_HIDE

#include <linux/ptrace.h>
#include <linux/types.h>

/*
 * path_hide: report /data/adb (and everything below it) as ENOENT to
 * unprivileged callers, so a device with a root manager looks like a stock
 * boot that never had one.
 *
 * parm is the syscall argument index that carries the path:
 *   1 = path in arg0 (statfs), 2 = path in arg1 (openat/statx/fstatat/...)
 */
bool ksu_path_hide_block(const struct pt_regs *regs, int parm);

long ksu_path_hide_getdents64(int orig_nr, struct pt_regs *regs);
long ksu_path_hide_getdents64_orig(syscall_fn_t orig, struct pt_regs *regs);

void __init ksu_path_hide_init(void);
void __exit ksu_path_hide_exit(void);

#endif // __KSU_H_PATH_HIDE
