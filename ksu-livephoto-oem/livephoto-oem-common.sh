#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Shared failure handling for the boot scripts. The calling script must set
# MODDIR before sourcing this file.

FAILED_DESCRIPTION='加载失败，已自动禁用'
PENDING_MARKER="$MODDIR/.livephoto-boot-pending"
FAILURE_LOG="$MODDIR/load-failure.log"

log_failure() {
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || true)" "$*" >> "$FAILURE_LOG" 2>/dev/null || true
}

write_failed_description() {
    [ -f "$MODDIR/module.prop" ] || return 0
    tmp="$MODDIR/.module.prop.livephoto-oem.tmp"
    found=0
    : > "$tmp" 2>/dev/null || return 1
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            description=*)
                printf 'description=%s\n' "$FAILED_DESCRIPTION"
                found=1
                ;;
            *)
                printf '%s\n' "$line"
                ;;
        esac
    done < "$MODDIR/module.prop" > "$tmp" 2>/dev/null || { rm -f "$tmp"; return 1; }
    if [ "$found" -eq 0 ]; then
        printf 'description=%s\n' "$FAILED_DESCRIPTION" >> "$tmp" 2>/dev/null || { rm -f "$tmp"; return 1; }
    fi
    cat "$tmp" > "$MODDIR/module.prop" 2>/dev/null && rm -f "$tmp"
}

disable_module() {
    printf 'livephoto-oem: auto-disable: %s\n' "$*" >&2
    log_failure "auto-disable: $*"
    if : > "$MODDIR/disable" 2>/dev/null; then
        write_failed_description || log_failure 'failed to update module.prop description'
        rm -f "$PENDING_MARKER" 2>/dev/null || true
    else
        # Keep the boot-pending marker if we could not disable the module; it
        # gives the next boot another chance to stop before injecting anything.
        log_failure 'failed to create disable file'
    fi
}

fail_and_disable() {
    disable_module "$@"
    exit 1
}
