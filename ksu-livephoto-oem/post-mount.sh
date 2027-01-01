#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# KernelSU post-mount stage. It runs inside the blocking post-fs-data action
# after the metamodule has mounted system/, and before the module rc's
# load_exports action. Only inject the boot jar after every check succeeds.

MODDIR=${0%/*}
. "$MODDIR/livephoto-oem-common.sh" || exit 1

EXPORTS=/data/system/environ/classpath
FRAMEWORK_DIR=/system/framework
BOOT_JAR="$FRAMEWORK_DIR/livephoto-oem.jar"
ENGINE_JAR="$FRAMEWORK_DIR/livephoto-lite.jar"

[ -e "$MODDIR/disable" ] && exit 0
[ -e "$PENDING_MARKER" ] && fail_and_disable 'stale boot-pending marker at post-mount'

for name in livephoto-oem.jar livephoto-lite.jar; do
    src="$MODDIR/system/framework/$name"
    dst="$FRAMEWORK_DIR/$name"
    if [ ! -r "$src" ] || [ ! -s "$src" ]; then
        fail_and_disable "missing module source: $name"
    fi
    if [ ! -r "$dst" ] || [ ! -s "$dst" ]; then
        fail_and_disable "mounted file missing: $dst"
    fi
    if ! cmp -s "$src" "$dst"; then
        fail_and_disable "mounted file differs from module source: $dst"
    fi
done

if [ ! -r "$EXPORTS" ] || \
   ! grep -q '^export BOOTCLASSPATH ' "$EXPORTS" || \
   ! grep -q '^export DEX2OATBOOTCLASSPATH ' "$EXPORTS"; then
    fail_and_disable "$EXPORTS missing or has an unexpected format"
fi

BCP_LINE="$(grep '^export BOOTCLASSPATH ' "$EXPORTS" | head -n 1)"
DEX2_LINE="$(grep '^export DEX2OATBOOTCLASSPATH ' "$EXPORTS" | head -n 1)"
BCP_VALUE="${BCP_LINE#export BOOTCLASSPATH }"
DEX2_VALUE="${DEX2_LINE#export DEX2OATBOOTCLASSPATH }"
if [ -z "$BCP_VALUE" ] || [ -z "$DEX2_VALUE" ]; then
    fail_and_disable 'empty bootclasspath value'
fi
# ART requires DEX2OATBOOTCLASSPATH to remain a prefix of BOOTCLASSPATH. Only
# BOOTCLASSPATH is extended here; touching DEX2OATBOOTCLASSPATH makes zygote
# abort with "DEX2OATBOOTCLASSPATH must be a prefix of BOOTCLASSPATH".
case "$BCP_VALUE" in
    "$DEX2_VALUE":*) : ;;
    *) fail_and_disable 'DEX2OATBOOTCLASSPATH is not a prefix of BOOTCLASSPATH' ;;
esac

if grep -q "^export BOOTCLASSPATH .*:$BOOT_JAR$" "$EXPORTS"; then
    need_write=0
else
    need_write=1
fi

: > "$PENDING_MARKER" 2>/dev/null || fail_and_disable 'cannot write boot-pending marker'

if [ "$need_write" -eq 0 ]; then
    exit 0
fi

TMP="$MODDIR/.classpath.livephoto-oem.tmp"
BACKUP="$MODDIR/.classpath.livephoto-oem.bak"
if ! sed \
    -e "/^export BOOTCLASSPATH /s|\$|:$BOOT_JAR|" \
    "$EXPORTS" > "$TMP"; then
    rm -f "$TMP"
    fail_and_disable 'failed to build augmented classpath'
fi
if ! grep -q "^export BOOTCLASSPATH .*:$BOOT_JAR$" "$TMP"; then
    rm -f "$TMP"
    fail_and_disable 'augmented classpath validation failed'
fi
if ! cp -f "$EXPORTS" "$BACKUP"; then
    rm -f "$TMP" "$BACKUP"
    fail_and_disable 'failed to back up classpath file'
fi
if ! cat "$TMP" > "$EXPORTS"; then
    cat "$BACKUP" > "$EXPORTS" 2>/dev/null || true
    rm -f "$TMP" "$BACKUP"
    fail_and_disable 'failed to update classpath file'
fi
rm -f "$TMP" "$BACKUP"
exit 0
