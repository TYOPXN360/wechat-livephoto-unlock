#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Install-time helper for WeChat LivePhoto OEM.
# This file is sourced by the KernelSU module installer.
# It detects the manufacturer whitelist used by WeChat 8.0.82 and installs
# the companion libxposed module for manufacturers outside the whitelist.

if ! command -v ui_print >/dev/null 2>&1; then
    ui_print() { printf "%s\n" "$*"; }
fi

lp_install_companion() {
    local lp_apk_id="com.ty.livephotocloudunlock"
    local lp_module_id lp_apk lp_final_apk
    local lp_manufacturer lp_sdk lp_manufacturer_lc
    local lp_need_api lp_supported lp_pm lp_out lp_rc lp_ok lp_tail

    lp_module_id="$(sed -n "s/^id=//p" "${MODPATH:-}/module.prop" 2>/dev/null | head -n 1)"
    [ -n "$lp_module_id" ] || lp_module_id="WeChatLivePhotoUnlock"
    lp_apk="${MODPATH:-}/tools/livephoto-cloud.apk"
    lp_final_apk="/data/adb/modules/$lp_module_id/tools/livephoto-cloud.apk"

    if [ -d /data/adb/modules/com.ty.wechatlivephotounlock ]; then
        ui_print "! 检测到旧模块 ID 目录 com.ty.wechatlivephotounlock；请先卸载旧模块，避免两个 KernelSU 模块同时注入 classpath。"
    fi

    lp_manufacturer="$(getprop ro.product.manufacturer 2>/dev/null)"
    lp_sdk="$(getprop ro.build.version.sdk 2>/dev/null)"
    lp_manufacturer_lc="$(printf "%s" "$lp_manufacturer" | tr "[:upper:]" "[:lower:]" | tr -d "[:space:]")"

    # WeChat 8.0.82 Loq/b.<clinit> compares Build.MANUFACTURER (ignore case)
    # and Build.VERSION.SDK_INT.
    lp_need_api=""
    case "$lp_manufacturer_lc" in
        xiaomi|vivo|honor) lp_need_api="34" ;;
        oppo|realme|oneplus|meizu|nubia) lp_need_api="35" ;;
        samsung) lp_need_api="36" ;;
        motorola) lp_need_api="37" ;;
    esac

    lp_supported="false"
    case "$lp_sdk" in
        ""|*[!0-9]*) ;;
        *)
            if [ -n "$lp_need_api" ] && [ "$lp_sdk" -ge "$lp_need_api" ]; then
                lp_supported="true"
            fi
            ;;
    esac

    ui_print "- LivePhoto OEM: manufacturer=${lp_manufacturer:-unknown}, SDK=${lp_sdk:-unknown}"

    if [ "$lp_supported" = "true" ]; then
        ui_print "- 微信 8.0.82 厂商白名单匹配（manufacturer=${lp_manufacturer_lc}，API ${lp_need_api}+）；不安装配套 LSPosed 模块。"
        return 0
    fi

    if [ -n "$lp_need_api" ]; then
        ui_print "- manufacturer=${lp_manufacturer_lc} 在白名单内，但 API ${lp_sdk:-unknown} 低于门槛 ${lp_need_api}；需要配套 LSPosed 模块写入额外实验项。"
    else
        ui_print "- manufacturer=${lp_manufacturer_lc:-unknown} 不在微信 8.0.82 厂商白名单内；需要配套 LSPosed 模块写入额外实验项。"
    fi

    lp_ok="false"
    if [ -z "${MODPATH:-}" ] || [ ! -f "$lp_apk" ]; then
        ui_print "! 未找到随模块打包的 LivePhotoCloud APK：$lp_apk"
    elif [ "${BOOTMODE:-true}" != "true" ]; then
        ui_print "! 当前不是正常开机环境，跳过自动安装。"
    else
        chmod 0644 "$lp_apk" 2>/dev/null
        lp_pm="$(command -v pm 2>/dev/null || true)"
        if [ -z "$lp_pm" ] && [ -x /system/bin/pm ]; then
            lp_pm="/system/bin/pm"
        fi
        if [ -z "$lp_pm" ]; then
            ui_print "! 找不到 pm 命令，跳过自动安装。"
        else
            ui_print "- 安装配套模块 LivePhotoCloud（$lp_apk_id）..."
            lp_out="$("$lp_pm" install -r "$lp_apk" </dev/null 2>&1)"
            lp_rc=$?
            if [ "$lp_rc" -eq 0 ]; then
                case "$lp_out" in
                    *Success*) lp_ok="true" ;;
                esac
            fi
            if [ "$lp_ok" != "true" ]; then
                lp_tail="$(printf "%s\n" "$lp_out" | tail -n 2)"
                ui_print "! 自动安装失败：$lp_tail"
            fi
        fi
    fi

    if [ "$lp_ok" = "true" ]; then
        ui_print "- LivePhotoCloud 已安装。请执行以下一次性步骤："
    else
        ui_print "- 请手动安装 LivePhotoCloud 后，再执行以下一次性步骤。"
        ui_print "  APK 路径：$lp_final_apk"
        ui_print "  若已安装过不同签名的 com.ty.livephotocloudunlock，请先卸载旧版。"
    fi
    ui_print "  1. 打开 LSPosed/Vector 管理器，启用 LivePhotoCloud。"
    ui_print "  2. 作用域只勾选微信（com.tencent.mm）。"
    ui_print "  3. 启动微信，等待出现 Toast：实况云控已全部写入成功。"
    ui_print "  4. 回到管理器取消 LivePhotoCloud 的微信作用域。"
    ui_print "  5. 强行停止并重新打开微信；云控设置会保留到下次微信升级前。"
    ui_print "  本 KSU 模块的 boot classpath 修改需要重启设备后生效。"
    return 0
}

lp_install_companion
