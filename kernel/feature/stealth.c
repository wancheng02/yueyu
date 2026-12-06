#include <linux/kernel.h>
#include <linux/list.h>
#include <linux/module.h>
#include <linux/version.h>

#include "klog.h" // IWYU pragma: keep
#include "stealth.h"

#ifdef MODULE

/*
 * /proc/kallsyms is readable by unprivileged processes: only the addresses
 * are zeroed for them, not the symbol names. Module symbols are exposed
 * through struct mod_kallsyms, which exists since 5.7 and is exactly what
 * the kernel walks when printing module symbols.
 */
#if defined(CONFIG_KSU_HIDE_SELF) && defined(CONFIG_KALLSYMS)
#if LINUX_VERSION_CODE >= KERNEL_VERSION(5, 7, 0)
#define KSU_STEALTH_HAVE_MOD_KALLSYMS 1
#endif
#endif

void ksu_stealth_hide_self(void)
{
#ifdef CONFIG_KSU_HIDE_SELF
    /*
	 * Drop ourselves from the global module list. The caller has already
	 * removed our kobject, which only hides /sys/module/<name>;
	 * /proc/modules is generated from this list and would otherwise still
	 * hand our module name to every process on the device.
	 *
	 * We run from module_init, i.e. with module_mutex held and before the
	 * module is marked live, so no extra locking is needed here.
	 * Consequence: find_module() can no longer see us, so rmmod will not
	 * find the module - KernelSU is never unloaded in practice.
	 */
    if (!list_empty(&THIS_MODULE->list))
        list_del_init(&THIS_MODULE->list);
#endif

#ifdef KSU_STEALTH_HAVE_MOD_KALLSYMS
    {
        struct mod_kallsyms *mk = THIS_MODULE->kallsyms;

        /*
		 * kallsyms walks [0, num_symtab), so dropping the count keeps
		 * both our symbol names and the trailing "[<module>]" tag out
		 * of /proc/kallsyms. Leave the buffers alone: the kernel owns
		 * them and frees them on unload.
		 */
        if (mk)
            mk->num_symtab = 0;
    }
#endif
}

#else /* !MODULE */

void ksu_stealth_hide_self(void)
{
    /* Built-in builds have no module entry to hide. */
}

#endif /* MODULE */
