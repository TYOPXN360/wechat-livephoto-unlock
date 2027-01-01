// SPDX-License-Identifier: Apache-2.0

package com.miui.misight;

/**
 * Minimal stand-in for Xiaomi's MiSight class. The live photo engine calls
 * sendEvent() only on error paths, so this stub intentionally does nothing.
 */
public final class MiSight {
    private MiSight() {
    }

    public static void sendEvent(MiEvent event) {
    }
}
