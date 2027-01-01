# Third-party and OEM notices

This module is a thin KernelSU integration layer that places an OEM live-photo
implementation on the boot classpath. It is licensed under Apache-2.0; see
[LICENSE][].

## Xiaomi / Redmi OEM engine

- File: `vendor/livephoto-lite.jar`
- Origin: Xiaomi HyperOS 4.0.100.4 (`songyuan`) stock ROM, extracted from
  `/system_ext/framework/livephoto-lite.jar`.
- SHA-256: `0f397d2b6b515413ea0922101cdec000dbacc712088ec423bb0be4474e163115`
- Contents: `classes.dex` with `com.motion.core.LivePhotoCoreImp` and the
  `com.xiaomi.camera.livephotosdk.*` classes; `META-INF/MANIFEST.MF`.
- Status: proprietary Xiaomi component redistributed **unmodified** as a build
  input so that the module can invoke the OEM behavior. It is **not** covered
  by the Apache-2.0 license of this module. There is no separate license file
  in the jar; all rights remain with Xiaomi. The module adds only two stub
  classes (`com.miui.misight.MiEvent`, `com.miui.misight.MiSight`) as
  `classes2.dex` at build time.

## Android API definitions

The wrapper is compiled against `android.jar` from the Android SDK. The
resulting jar contains only this module's own dex classes and does not
redistribute Android framework class files.

## Companion LivePhotoCloud libxposed module

- File in the installed module: `tools/livephoto-cloud.apk`
- Source: `../livephoto-cloud/` in this repository
- License: GPL-3.0-or-later; see the repository root `LICENSE` and the copy
  at `tools/LivePhotoCloud-LICENSE.txt`.
- Purpose: `customize.sh` installs this optional app only on devices outside
  the WeChat 8.0.82 manufacturer/API whitelist so that it can write the extra
  local experiment switch. It is a separate work from the Apache-2.0
  KernelSU module and from the proprietary Xiaomi engine, and it can be
  uninstalled independently.
