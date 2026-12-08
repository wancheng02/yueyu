package yueyu.kernelsu

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.UserManager
import android.system.Os
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import yueyu.kernelsu.data.repository.SettingsRepositoryImpl
import yueyu.kernelsu.stealth.AutoHide
import yueyu.kernelsu.stealth.GhostTrigger
import yueyu.kernelsu.stealth.StealthStore
import yueyu.kernelsu.ui.viewmodel.SuperUserViewModel
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale

lateinit var ksuApp: KernelSUApplication

class KernelSUApplication : Application(), ViewModelStoreOwner {

    companion object {
        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            runCatching {
                val applicationInfoClass = ApplicationInfo::class.java
                val method = applicationInfoClass.getDeclaredMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(appInfo, enable)
            }
        }
    }

    lateinit var okhttpClient: OkHttpClient
    private val appViewModelStore by lazy { ViewModelStore() }

    private fun isUserUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun onCreate() {
        super.onCreate()
        ksuApp = this

        if (!isUserUnlocked()) {
            return
        }

        // 隐藏模式：先尝试把磁贴放好（需要 root，失败就下次启动重试），
        // 再按「磁贴是否真的在控制中心」决定图标去留。顺序不能反——
        // 先判图标会因为还没磁贴而把图标放出来。
        Thread {
            // 应用触发隐身独立于另外两种隐藏方式：幽灵模式开着也要跑，
            // 因为它管的是「管理器这个包在不在」，和图标/磁贴/按键无关。
            runCatching { AutoHide.ensureRunning(this) }
                .onFailure { android.util.Log.w("KernelSUApplication", "AutoHide.ensureRunning", it) }
            // 幽灵模式优先级最高：图标和磁贴都不许回来，只保证按键监听在跑。
            if (StealthStore.isGhost(this)) {
                runCatching { GhostTrigger.ensureRunning(this) }
                    .onFailure { android.util.Log.w("KernelSUApplication", "ensureRunning", it) }
                return@Thread
            }
            runCatching { StealthStore.autoEnableOnce(this) }
                .onFailure { android.util.Log.w("KernelSUApplication", "autoEnableOnce", it) }
            runCatching { StealthStore.enforceIconState(this) }
                .onFailure { android.util.Log.w("KernelSUApplication", "enforceIconState", it) }
            // 覆盖安装/升级后 SystemUI 手里还是旧进程的 binder，磁贴会变成点不动的
            // 死砖（logcat: "process is bad"）。每次启动都请求一次监听状态强制重绑。
            runCatching { StealthStore.rebindTile(this) }
                .onFailure { android.util.Log.w("KernelSUApplication", "rebindTile", it) }
        }.start()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val enable = SettingsRepositoryImpl().enablePredictiveBack
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }

        val superUserViewModel = ViewModelProvider(this)[SuperUserViewModel::class.java]
        superUserViewModel.loadAppList()

        val webroot = File(dataDir, "webroot")
        if (!webroot.exists()) {
            webroot.mkdir()
        }

        // Provide working env for rust's temp_dir()
        Os.setenv("TMPDIR", cacheDir.absolutePath, true)

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "yueyu/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()
    }

    override val viewModelStore: ViewModelStore
        get() = appViewModelStore
}
