// SPDX-License-Identifier: Apache-2.0

package com.miui.misight;

/**
 * Minimal stand-in for Xiaomi's MiEvent class. Only error-reporting paths in
 * the Redmi live photo engine reference it; those paths are not part of normal
 * live photo detection or export.
 */
public class MiEvent {
    public MiEvent(int eventId) {
    }

    public MiEvent addStr(String key, String value) {
        return this;
    }

    public MiEvent addInt(String key, int value) {
        return this;
    }

    public MiEvent addBool(String key, boolean value) {
        return this;
    }
}
