// SPDX-License-Identifier: GPL-3.0-or-later
package com.ty.livephotocloudunlock

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal object CloudConfigWriter {
    private const val TAG = "LivePhotoCloud"
    private const val MMKV_CLASS = "com.tencent.mmkv.MMKV"
    private const val MMKV_REPAIRER = "Repairer"
    private const val SINGLE_PROCESS_MODE = 1
    private const val MULTI_PROCESS_MODE = 2
    private const val FAKE_EXPT_ID = 99999
    private const val EXPT_KEY_SUFFIX = "_WxExptAppKeyMmkv"
    private const val EXPT_ID_SUFFIX = "_WxExptAppIdMmkv"
    private const val SYSTEM_CONFIG_PREFS = "system_config_prefs"
    private const val KEY_UIN = "default_uin"
    private const val VALUE_ONE_BASE64 = "MQ=="

    // Boolean gates present in WeChat 8.0.82. Numeric settings
    // (durations, codec/remux configuration, error-reporting flags) are
    // intentionally not touched.
    private val EXPT_KEYS = arrayOf(
        "clicfg_live_photo_switch",
        "clicfg_live_photo_extra_manufacturer",
        "clicfg_chatting_c2c_live_send_v4",
        "clicfg_chatting_c2c_live_preview_v2",
        "clicfg_chatting_c2c_live_album_auto_enable",
        "clicfg_sns_publish_live_photo_v2",
        "clicfg_sns_check_sys_live_photo",
        "clicfg_sns_save_live_photo",
        "clicfg_sns_pre_download_live_photo",
        "clicfg_fav_live_photo_android",
        "clicfg_finder_support_live_photo_enable",
        "clicfg_finder_comment_live_photo_enable",
        "clicfg_finder_comment_live_photo_post_enable",
        "clicfg_finder_post_mj_image_edit_live_photo_switch",
        "clicfg_finder_live_photo_load_image_enable",
        "clicfg_finder_live_photo_pre_render_enable",
        "clicfg_textstatus_gallery_enable_live_photo_android"
    )

    // Repairer integer gates. The actual WeChat MMKV keys use the _Int
    // suffix; for example the Repairer MMKV on a live device contains
    // RepairerConfig_ScreenShotActionSkipScreenshot_Int.
    private val REPAIRER_INT_KEYS = arrayOf(
        "RepairerConfig_Chatting_C2C_Live_Send_V4_Int",
        "RepairerConfig_Chatting_C2C_Live_Preview_V2_Int",
        "RepairerConfig_Chatting_C2C_Live_Album_Auto_Enable_Int",
        "RepairerConfig_SnsPublishLivePhoto_Int",
        "RepairerConfig_SnsSaveLivePhoto_Int",
        "RepairerConfig_SnsCheckSysLivePhoto_Int",
        "RepairerConfig_SnsLivePhotoPreDownload_Int",
        "RepairerConfig_SnsPreDownloadLivePhoto_Int",
        "RepairerConfig_TextStatus_Gallery_LivePhoto_Enable_Int"
    )

    private val RETRY_DELAYS_MS = longArrayOf(1_500L, 4_000L, 8_000L, 12_000L)
    private const val TOAST_INTERVAL_MS = 2_300L
    private const val TOAST_LONG_INTERVAL_MS = 3_800L
    private val scheduled = AtomicBoolean(false)

    fun schedule(application: Application) {
        if (!scheduled.compareAndSet(false, true)) return
        scheduleAttempt(application, 0)
    }

    private fun scheduleAttempt(application: Application, attempt: Int) {
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                writeAll(application)
                Log.i(TAG, "live-photo switches written: ${EXPT_KEYS.size} expt, ${REPAIRER_INT_KEYS.size} repairer")
                toastSequence(
                    application,
                    "实况云控已全部写入成功\n本次修改在微信下次更新前始终保持有效",
                    "请取消本模块的微信作用域",
                    "然后重启微信"
                )
            } catch (t: Throwable) {
                if (attempt + 1 < RETRY_DELAYS_MS.size) {
                    Log.w(TAG, "live-photo config write attempt ${attempt + 1} failed; retrying", t)
                    scheduleAttempt(application, attempt + 1)
                } else {
                    Log.e(TAG, "live-photo config write failed after ${attempt + 1} attempts", t)
                    toastSequence(
                        application,
                        "实况云控写入失败",
                        "请重启微信重试",
                        "失败详情见 LSPosed 日志"
                    )
                }
            }
        }, RETRY_DELAYS_MS[attempt])
    }

    private fun writeAll(application: Application) {
        val uin = application.getSharedPreferences(SYSTEM_CONFIG_PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_UIN, 0)
        check(uin != 0) { "WeChat uin is not available yet" }

        val loader = application.classLoader
        val mmkvClass = Class.forName(MMKV_CLASS, false, loader)
        val rootDir = runCatching {
            mmkvClass.getMethod("getRootDir").invoke(null) as? String
        }.getOrNull()
        check(!rootDir.isNullOrEmpty()) { "MMKV is not initialized yet" }

        val keyStore = Mmkv.ofClass(mmkvClass, "${uin}$EXPT_KEY_SUFFIX", SINGLE_PROCESS_MODE)
        val idStore = Mmkv.ofClass(mmkvClass, "${uin}$EXPT_ID_SUFFIX", SINGLE_PROCESS_MODE)
        for (key in EXPT_KEYS) {
            setExperimentTrue(keyStore, idStore, key)
        }
        keyStore.sync()
        idStore.sync()

        val repairerStore = Mmkv.ofClass(mmkvClass, MMKV_REPAIRER, MULTI_PROCESS_MODE)
        for (key in REPAIRER_INT_KEYS) {
            repairerStore.putInt(key, 1)
        }
        repairerStore.sync()
    }

    private fun setExperimentTrue(keyStore: Mmkv, idStore: Mmkv, key: String) {
        val hadMapping = keyStore.containsKey(key)
        val mappedId = if (hadMapping) keyStore.getInt(key, 0) else 0
        val exptId = if (mappedId > 0) mappedId else FAKE_EXPT_ID
        if (!hadMapping || mappedId <= 0) {
            keyStore.putInt(key, exptId)
        }

        val itemKey = exptId.toString()
        val defaultItem = newExptItem(exptId)
        val raw = idStore.getString(itemKey, defaultItem.toString())
        val item = JSONObject(raw)
        fillMissingStandardFields(item, defaultItem)
        val args = item.optJSONArray("Args") ?: JSONArray().also { item.put("Args", it) }
        var found = false
        for (i in 0 until args.length()) {
            val arg = args.optJSONObject(i) ?: continue
            if (arg.optString("Key") == key) {
                arg.put("Val", VALUE_ONE_BASE64)
                found = true
                break
            }
        }
        if (!found) {
            args.put(JSONObject().put("Key", key).put("Val", VALUE_ONE_BASE64))
        }
        idStore.putString(itemKey, item.toString())
    }

    private fun newExptItem(exptId: Int): JSONObject = JSONObject().apply {
        put("ExptId", exptId)
        put("GroupId", 0)
        put("ExptSequence", 1)
        put("Priority", 1)
        put("NeedReport", 0)
        put("StartTime", 0L)
        put("EndTime", 0L)
        put("ExptType", 4)
        put("SvrType", 1)
        put("ExptCheckSum", "")
        put("Args", JSONArray())
    }

    private fun fillMissingStandardFields(item: JSONObject, defaults: JSONObject) {
        val names = defaults.keys()
        while (names.hasNext()) {
            val name = names.next()
            if (name == "Args" || item.has(name)) continue
            item.put(name, defaults.get(name))
        }
    }

    private fun toastSequence(application: Application, vararg messages: String) {
        val appContext = application.applicationContext
        val handler = Handler(Looper.getMainLooper())
        var delayMs = 0L
        for (message in messages) {
            val isMultiline = message.contains('\n')
            val duration = if (isMultiline) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            val nextDelay = if (isMultiline) TOAST_LONG_INTERVAL_MS else TOAST_INTERVAL_MS
            handler.postDelayed({
                runCatching {
                    Toast.makeText(appContext, message, duration).show()
                }.onFailure {
                    Log.w(TAG, "toast failed", it)
                }
            }, delayMs)
            delayMs += nextDelay
        }
    }

    private class Mmkv private constructor(private val handle: Any) {
        private val targetClass: Class<*> get() = handle.javaClass

        fun containsKey(key: String): Boolean =
            targetClass.getMethod("containsKey", String::class.java).invoke(handle, key) as Boolean

        fun getInt(key: String, defaultValue: Int): Int =
            targetClass.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(handle, key, defaultValue) as Int

        fun putInt(key: String, value: Int) {
            targetClass.getMethod("putInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(handle, key, value)
        }

        fun getString(key: String, defaultValue: String): String =
            (targetClass.getMethod("getString", String::class.java, String::class.java)
                .invoke(handle, key, defaultValue) as? String) ?: defaultValue

        fun putString(key: String, value: String) {
            targetClass.getMethod("putString", String::class.java, String::class.java)
                .invoke(handle, key, value)
        }

        fun sync() {
            runCatching { targetClass.getMethod("sync").invoke(handle) }
        }

        companion object {
            fun ofClass(mmkvClass: Class<*>, id: String, mode: Int): Mmkv {
                val handle = mmkvClass
                    .getMethod("mmkvWithID", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(null, id, mode)
                    ?: error("mmkvWithID($id) returned null")
                return Mmkv(handle)
            }
        }
    }
}
