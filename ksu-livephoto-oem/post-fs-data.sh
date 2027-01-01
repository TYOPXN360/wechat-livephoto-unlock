#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# KernelSU post-fs-data preflight. Runs before any module is mounted. Do not
# modify the classpath here; activation happens in post-mount.sh after the
# metamodule has made the jars visible. A marker left by an aborted boot is
# handled first so that a bootloop cannot survive a second boot.

MODDIR=${0%/*}
. "$MODDIR/livephoto-oem-common.sh" || exit 1

EXPORTS=/data/system/environ/classpath

if [ -e "$PENDING_MARKER" ]; then
    fail_and_disable 'previous boot did not reach boot completed'
fi

# KernelSU should not execute a disabled module's scripts, but a stale initrc
# entry can outlive the disable flag for one boot. Never act in that case.
[ -e "$MODDIR/disable" ] && exit 0

if [ "${KSU_LATE_LOAD:-0}" = "1" ]; then
    fail_and_disable 'KernelSU late-load mode cannot use initrc injection'
fi

for path in \
    "$MODDIR/post-mount.sh" \
    "$MODDIR/boot-completed.sh" \
    "$MODDIR/initrc/livephoto-oem.rc" \
    "$MODDIR/system/framework/livephoto-oem.jar" \
    "$MODDIR/system/framework/livephoto-lite.jar"; do
    if [ ! -r "$path" ] || [ ! -s "$path" ]; then
        fail_and_disable "missing module file: ${path#$MODDIR/}"
    fi
done

if [ ! -r "$EXPORTS" ] || \
   ! grep -q '^export BOOTCLASSPATH ' "$EXPORTS" || \
   ! grep -q '^export DEX2OATBOOTCLASSPATH ' "$EXPORTS"; then
    fail_and_disable "$EXPORTS missing or has an unexpected format"
fi

exit 0
