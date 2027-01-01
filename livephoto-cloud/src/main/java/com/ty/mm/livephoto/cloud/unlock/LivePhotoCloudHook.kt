// SPDX-License-Identifier: GPL-3.0-or-later
package com.ty.mm.livephoto.cloud.unlock

import android.app.Application
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * libxposed API 102 entry point.
 *
 * As soon as the WeChat application is created, write the live-photo local
 * experiment switches and show a toast saying that the module scope can be
 * removed. The written MMKV values survive after this module is disabled.
 */
class LivePhotoCloudHook : XposedModule() {
    private val hookInstalled = AtomicBoolean(false)
    @Volatile
    private var loadedProcessName: String? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        loadedProcessName = param.processName
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != WECHAT_PACKAGE) return
        if (!isMainProcess(param.classLoader)) return
        if (!hookInstalled.compareAndSet(false, true)) return

        try {
            val instrumentation = Class.forName("android.app.Instrumentation", false, param.classLoader)
            val method = instrumentation.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
            hook(method)
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    val result = chain.proceed()
                    val app = chain.getArg(0) as? Application
                    if (app != null) {
                        try {
                            CloudConfigWriter.schedule(app)
                        } catch (t: Throwable) {
                            Log.e(TAG, "schedule cloud config write failed", t)
                        }
                    }
                    result
                }
        } catch (t: Throwable) {
            Log.e(TAG, "Instrumentation hook setup failed", t)
        }
    }

    private fun isMainProcess(classLoader: ClassLoader): Boolean {
        loadedProcessName?.let { return it == WECHAT_PACKAGE }
        return runCatching {
            val activityThread = Class.forName("android.app.ActivityThread", false, classLoader)
            activityThread.getDeclaredMethod("currentProcessName").invoke(null) as? String
        }.getOrNull() == WECHAT_PACKAGE
    }

    companion object {
        private const val TAG = "LivePhotoCloud"
        private const val WECHAT_PACKAGE = "com.tencent.mm"
    }
}
