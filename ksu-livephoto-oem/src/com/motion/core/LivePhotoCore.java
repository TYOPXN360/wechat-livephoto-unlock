// SPDX-License-Identifier: Apache-2.0

package com.motion.core;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Process;
import android.util.Log;

import dalvik.system.PathClassLoader;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;

/**
 * System boot-classpath entry for WeChat's live photo feature.
 *
 * <p>This class intentionally has the same name and public API as the stub that
 * WeChat ships in its APK. Because it lives on the boot classpath, the VM
 * resolves the name through the BootClassLoader first and WeChat's stub is
 * never used. This mirrors how an OEM ROM (for example Xiaomi's
 * miui-framework.jar + livephoto-lite.jar) provides the implementation.
 *
 * <p>No Xposed/LSPosed or WeChat hook is involved. The class only loads the
 * OEM engine after checking that its caller is really the WeChat process, then
 * forwards calls to it.
 */
public class LivePhotoCore {
    private static final String TAG = "LivePhotoCore";
    private static final String WECHAT_PACKAGE = "com.tencent.mm";
    private static final String ENGINE_JAR = "/system/framework/livephoto-lite.jar";
    private static final String ENGINE_CLASS = "com.motion.core.LivePhotoCoreImp";

    private static volatile boolean sWeChatProcess;
    private static volatile boolean sInitOk;
    private static volatile Class<?> sEngineClass;
    private static volatile Object sEngine;
    private static volatile Method sInitCore;
    private static volatile Method sGetCoreMetaData;
    private static volatile Method sIsLivePhoto;
    private static volatile Method sGetVideoMetaData;
    private static volatile Method sExportLivePhoto;

    public LivePhotoCore() {
    }

    /**
     * Called by WeChat before any other method. Returns 0 on success, -1 when
     * this process is not WeChat or the engine could not be initialized.
     */
    public int initCore(Context context) {
        if (!isWeChatProcess(context)) {
            sWeChatProcess = false;
            sInitOk = false;
            return -1;
        }
        synchronized (LivePhotoCore.class) {
            sWeChatProcess = true;
            try {
                ensureEngine();
                Object result = sInitCore.invoke(sEngine, context);
                if (result instanceof Integer) {
                    int value = ((Integer) result).intValue();
                    sInitOk = value == 0;
                    return value;
                }
            } catch (Throwable t) {
                Log.w(TAG, "initCore failed", unwrap(t));
            }
            sInitOk = false;
            return -1;
        }
    }

    public boolean isSupport() {
        // The stock Xiaomi engine gates this on Xiaomi-only build properties.
        // The boot jar already provides the OEM engine, so report support for
        // the WeChat process after a successful initCore() instead.
        return sWeChatProcess && sEngine != null && sInitOk;
    }

    public String getCoreMetaData() {
        Object result = invoke(sGetCoreMetaData);
        return result instanceof String ? (String) result : "";
    }

    @SuppressWarnings("rawtypes")
    public HashMap isLivePhoto(List list) {
        Object result = invoke(sIsLivePhoto, list);
        return result instanceof HashMap ? (HashMap) result : new HashMap();
    }

    public String getVideoMetaData(long id, String path) {
        Object result = invoke(sGetVideoMetaData, id, path);
        return result instanceof String ? (String) result : "";
    }

    public int exportLivePhoto(String path) {
        Object result = invoke(sExportLivePhoto, path);
        return result instanceof Integer ? ((Integer) result).intValue() : -1;
    }

    private static boolean isWeChatProcess(Context context) {
        if (context == null) {
            return false;
        }
        try {
            if (!WECHAT_PACKAGE.equals(context.getPackageName())) {
                return false;
            }
            ApplicationInfo info = context.getApplicationInfo();
            return info != null && info.uid == Process.myUid();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void ensureEngine() throws Exception {
        if (sEngine != null) {
            return;
        }
        ClassLoader parent = ClassLoader.getSystemClassLoader();
        if (parent == null) {
            parent = LivePhotoCore.class.getClassLoader();
        }
        PathClassLoader loader = new PathClassLoader(ENGINE_JAR, parent);
        Class<?> engineClass = Class.forName(ENGINE_CLASS, true, loader);
        Object engine = engineClass.getDeclaredConstructor().newInstance();

        sInitCore = engineClass.getMethod("initCore", Context.class);
        sGetCoreMetaData = engineClass.getMethod("getCoreMetaData");
        sIsLivePhoto = engineClass.getMethod("isLivePhoto", List.class);
        sGetVideoMetaData = engineClass.getMethod("getVideoMetaData", long.class, String.class);
        sExportLivePhoto = engineClass.getMethod("exportLivePhoto", String.class);
        sEngineClass = engineClass;
        sEngine = engine;
    }

    private static Object invoke(Method method, Object... args) {
        if (!sWeChatProcess || !sInitOk || method == null || sEngine == null) {
            return null;
        }
        try {
            return method.invoke(sEngine, args);
        } catch (Throwable t) {
            Log.w(TAG, "engine call failed: " + method.getName(), unwrap(t));
            return null;
        }
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof InvocationTargetException) {
            Throwable cause = ((InvocationTargetException) t).getTargetException();
            if (cause != null) {
                return cause;
            }
        }
        return t;
    }
}
