# Building an Android 15 ROM image for VineOS

This document covers building the `vine-rom-15` AOSP Android 15 image for
VineOS, on top of the general guide in [`BUILDING.md`](BUILDING.md).

> **TL;DR** AOSP 15 requires the same ranchu target + GKI kernel dance as other
> releases. Host requirements are identical to the base doc (Ubuntu 22.04,
> 16GB+ RAM, 300GB+ disk). Build takes 2-6 hours.

## Prerequisite reminder

Follow [`BUILDING.md` → "Building AOSP ROM images"](BUILDING.md) for the
host setup. The steps below only differ in the version tag and the
ranchu-config tweaks for Android 15.

## 1. Fetch AOSP 15 source

```bash
mkdir ~/aosp-15 && cd ~/aosp-15
repo init -u https://android.googlesource.com/platform/manifest \
    -b android-15.0.0_r1 --depth=1
repo sync -c -j$(nproc) --no-tags --no-clone-bundle
```

If a newer Android 15 quarterly tag exists (e.g. `android-15.0.0_r10`), pin to
that. Avoid `main`/`master` — VineOS ROMs are always cut from a stable release
tag so the build is reproducible.

## 2. Configure for ranchu

VineOS uses the `ranchu` virtual device board. For AOSP 15:

```bash
cd ~/aosp-15
source build/envsetup.sh

# ranchu arm64 dual-ABI guest (arm64-v8a + armeabi-v7a)
lunch ranchu_arm64-userdebug
```

> ⚠️ **Note on dual-ABI**: Android 15 no longer ships 32-bit APEX for all
> targets. If `ranchu_arm64-userdebug` fails on 32-bit system components,
> drop the 32-bit system apps via the patch in step 3 and set
> `TARGET_SUPPORTS_32_BIT_APPS := false` in the board config for a pure 64-bit
> guest. 32-bit app support on arm64-only hosts is then provided entirely by
> QEMU binfmt translation (see the ABI section of `ARCHITECTURE.md`), which is
> exactly how VineOS is meant to handle it.

## 3. Apply VineOS ranchu patches

VineOS ships a small set of patches per Android version under
`rom-patches/android-15/` (TODO: populate this directory with the Android 15
delta from `android-7/`):

```bash
# From the VineOS clone:
cd ~/aosp-15
git apply ~/path/to/VineOS/rom-patches/android-15/*.patch

# Typical patches:
# - disable gms/samples/etc apps (minimal system image)
# - strip debug symbols for size
# - kernel cmdline tweaks for the VPhone-OS-style /data overlay mount
```

## 4. Build

```bash
cd ~/aosp-15
make -j$(nproc) 2>&1 | tee build.log
# Artifacts land in out/target/product/ranchu_arm64/:
#   out/target/product/ranchu_arm64/system.img
#   out/target/product/ranchu_arm64/vendor.img
#   out/target/product/ranchu_arm64/ramdisk.img
#   out/target/product/ranchu_arm64/kernel
```

## 5. Package as vine-rom-15.vrom

```bash
cd out/target/product/ranchu_arm64/
zip -0 vine-rom-15.vrom system.img vendor.img ramdisk.img kernel

python3 -c "
import json, hashlib, os
files = ['system.img', 'vendor.img', 'ramdisk.img', 'kernel']
sha256s = {f: hashlib.sha256(open(f, 'rb').read()).hexdigest() for f in files}
size = sum(os.path.getsize(f) for f in files)
print(json.dumps({
  'id': 'vine-rom-15',
  'displayName': 'Android 15',
  'androidVersion': '15',
  'apiLevel': 35,
  'sha256': sha256s,
  'sizeBytes': size,
  'supportedAbis': ['arm64-v8a', 'armeabi-v7a'],
  'has32BitSupport': True,
  'releaseDate': '2026-12-31',
  'vineosMinVersion': '0.1.0',
}, indent=2))
" > manifest.json

zip vine-rom-15.vrom manifest.json
```

Upload the resulting `vine-rom-15.vrom` to your store (see
`ROM_STORE_SETUP.md`), or import it locally via the app's ROMs import picker.

## 6. Wire it into the app

Two paths, both supported in `ROMRepository.kt`:

### A) Manifest server (recommended for release)

Add the entry to your store `manifest.json` and host the `.vrom`:

```json
{
  "roms": [
    ...,
    {
      "id": "vine-rom-15",
      "displayName": "Android 15",
      "androidVersion": "15",
      "apiLevel": 35,
      "description": "AOSP 15 ranchu build",
      "downloadUrl": "https://your-store/roms/vine-rom-15.vrom",
      "sha256": "<full-vrom-sha256>",
      "sizeBytes": <bytes>,
      "minHostApiLevel": 26,
      "supportedAbis": ["arm64-v8a", "armeabi-v7a"],
      "has32BitSupport": true,
      "releaseDate": "2026-12-31"
    }
  ]
}
```

### B) Bundled manifest (this fork adds this)

Drop `roms/bundled/rom_manifest_15.json` into
`app/src/main/assets/` — the app's `loadBundledRoms()` will pick it up,
merge it with the remote manifest, and the Android 15 entry will be present
even offline. The bundled entry does not force-download; the user still picks
the ROM from the store or imports a `.vrom` from their device.

## 7. Verify on device

Build the debug APK and install on a rooted/test device:

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

In the app: ROMs list should show **Android 15 (35)**. Download or import,
boot the instance, and confirm the guest Android reports
`Settings → About → Android version: 15` and `Build: AOSP`.

## Release checklist

- [ ] `vine-rom-15.vrom` exists in the store (or bundled assets)
- [ ] `manifest.json` entry points to the correct URL + sha256
- [ ] Bundled `rom_manifest_15.json` kept in sync (versionId, sha256)
- [ ] CI nightly build passes on a ranchu_15 emulator
- [ ] `Android 15` row appears in the app's ROM list on a clean install
