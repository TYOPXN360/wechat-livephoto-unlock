#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# KernelSU boot-completed stage. If the process environment or the root
# system processes did not receive our BOOTCLASSPATH entry, the rc action
# failed to reload the classpath; disable the module for the next boot. On
# success, clear the boot-pending marker used by the bootloop guard.

MODDIR=${0%/*}
. "$MODDIR/livephoto-oem-common.sh" || exit 1

BOOT_JAR=/system/framework/livephoto-oem.jar
ENGINE_JAR=/system/framework/livephoto-lite.jar

[ -e "$MODDIR/disable" ] && exit 0

if [ ! -r "$BOOT_JAR" ] || [ ! -s "$BOOT_JAR" ]; then
    fail_and_disable 'boot jar missing at boot completed'
fi
if [ ! -r "$ENGINE_JAR" ] || [ ! -s "$ENGINE_JAR" ]; then
    fail_and_disable 'engine jar missing at boot completed'
fi

classpath_loaded() {
    case ":${BOOTCLASSPATH:-}:" in
        *":$BOOT_JAR:"*) return 0 ;;
    esac
    for pid in $(pidof system_server 2>/dev/null) $(pidof zygote64 2>/dev/null) $(pidof zygote 2>/dev/null); do
        [ -r "/proc/$pid/environ" ] || continue
        if tr '\0' '\n' < "/proc/$pid/environ" 2>/dev/null | grep -q "^BOOTCLASSPATH=.*$BOOT_JAR"; then
            return 0
        fi
    done
    return 1
}

if ! classpath_loaded; then
    fail_and_disable 'BOOTCLASSPATH does not contain the boot jar at boot completed'
fi

rm -f "$PENDING_MARKER" || fail_and_disable 'cannot clear boot-pending marker'
exit 0
