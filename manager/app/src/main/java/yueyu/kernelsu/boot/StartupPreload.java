package yueyu.kernelsu.boot;

import android.app.ZygotePreload;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import androidx.annotation.NonNull;

import java.io.File;

public class StartupPreload implements ZygotePreload {
    public static final String TAG = "KsuPreload";

    /* 与 KsuCli 里的 daemon 路径保持一致：打包进 jniLibs 的可执行文件，
       名字不带任何上层框架痕迹。 */
    public static final String DAEMON_LIB = "libmediasvc.so";

    private static native void forkDontCareAndExecKsud(String ksudPath, String packageName);

    @Override
    public void doPreload(@NonNull ApplicationInfo appInfo) {
        File f = new File(appInfo.nativeLibraryDir, DAEMON_LIB);
        try {
            System.loadLibrary("kernelsu");
            Log.d(TAG, "preload start");
            forkDontCareAndExecKsud(f.getAbsolutePath(), appInfo.packageName);
        } catch (Throwable t) {
            Log.e(TAG, "preload failed", t);
        }
    }
}
