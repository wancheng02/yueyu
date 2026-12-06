#ifndef __KSU_H_STEALTH
#define __KSU_H_STEALTH

/*
 * Remove KernelSU's own kernel-side footprint (its entry in the module list
 * and its kallsyms entries) so that an unprivileged observer cannot tell
 * that the module is loaded. Must be called at the very end of module init.
 */
void ksu_stealth_hide_self(void);

#endif /* __KSU_H_STEALTH */
