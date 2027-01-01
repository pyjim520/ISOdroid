# ISOdroid

> [简体中文说明](README.zh-CN.md)

Turn your rooted Android phone into a USB optical drive or flash drive for ISO / IMG images. Select images from an organized library, enable USB sharing, and the PC boots or reads them like physical media.

This repository is an independently maintained fork of [rodrig20/ISOdroid](https://github.com/rodrig20/ISOdroid), released under the MIT License.

## Features

- **Managed Image Library**: Authorize one local folder, scan its `.iso` / `.img` files, import files safely without overwriting existing ones, or create new disk images formatted with the filesystem supported by your kernel (exFAT default, plus FAT32, NTFS, ext4, F2FS or raw).
- **Preloaded Batch Sharing**: Pick the images you want while sharing is off, then enable USB sharing once. All selected images are loaded into LUNs and verified **before** the gadget enumerates on the PC, so drive letters stay stable and there are no empty drive prompts.
- **Dual-language UI**: Simplified Chinese (`zh-CN`) and English follow the system locale.
- **Per-image LUN options**: CD-ROM mode or read-only/read-write disk mode, custom USB manufacturer / product / serial strings, and LUN limit configuration with kernel probing.
- **Native mode switching with ADB preserved**: On ROMs that provide an `sys.usb.config=mass_storage,adb` init rule, switching is delegated to Android's init rules so ADB (`adbd`) stays running. ROMs without that rule use a bounded manual fallback that keeps the `f1` (ADB) / `f2` (mass storage) interface order.
- **No-ADB baselines & pure storage**: On supported USB Gadget HAL V2 ROMs you can share from a charging baseline without USB debugging; on verified profiles (currently Xiaomi 14 / `houji`) a pure-storage mode exposes a single read-only ISO (`F000`) while keeping USB debugging off, and restores charging or the previous file-transfer mode on close.
- **Controlled recovery & session repair**: Explicit Restore USB mode, external-MTP session handoff, and a user-confirmed session record reset safely clean residual media and link residue without overriding external USB changes.
- **Power management**: Pause charging when your kernel exposes a supported control node.

## Requirements

- **Root access**: Magisk, KernelSU, APatch or compatible `su` (`resetprop` recommended for devices with `ro.boot.ramdump=enable`).
- **Kernel**: ConfigFS mass storage enabled (`CONFIG_USB_CONFIGFS_MASS_STORAGE`) and a writable `/config/usb_gadget` or `/sys/kernel/config/usb_gadget`. Most Android GKI kernels ship with this enabled.
- **Real hardware**: Emulators such as MuMu or LDPlayer usually lack a USB controller (`UDC`) and cannot emulate USB gadget mass storage.

## Installation & Package Identity

- Release APKs are published on [GitHub Releases](https://github.com/pyjim520/ISOdroid/releases).
- **Package ID**: `io.github.pyjim520.isodroid` (debug builds use `.debug` suffix, e.g. `io.github.pyjim520.isodroid.debug`).
- Because the application ID and signing certificate differ from the upstream app, this build installs **side by side** with the upstream version. Each has its own library settings.
- **Release signing certificate SHA-256 fingerprint**:
  `1F:7B:3E:1D:F3:24:1A:AE:95:73:B5:1E:27:F7:B7:E5:95:D3:67:F3:29:1D:84:B8:71:98:80:16:8B:43:02:57`

## How to Use

1. Install the APK, open it, and grant root access (`su`).
2. Choose an **Image folder** in Settings (or via the prompt when tapping `+`). The folder holds your `.iso` and `.img` images.
3. Add images: copy files into that folder and refresh, tap `+` to import from another folder, or create a new formatted disk image.
4. Select the images you want on the home screen, connect the phone to your PC via USB, and turn on **USB sharing**.
5. When finished, stop USB sharing from the app (eject on the PC first if you are using writable disk images). Your selection is kept for next time.

## Notes & Known Constraints

- **Stopping sharing**: Eject writable images cleanly on the PC before stopping sharing. If the host still locks a LUN during eject, ISOdroid refuses forced unbinding by default to protect cached writes; on kernels with forced eject support, you can explicitly confirm a force eject from the prompt.
- **`ro.boot.ramdump` property**: On ROMs with `ro.boot.ramdump=enable`, enabling sharing sets this runtime property to `disable` via `resetprop` in memory only. A reboot restores the system default.
- **More than 8 LUNs on Linux**: Linux's `usb-storage` driver scans LUNs 0–7 by default per SCSI device. If your kernel supports more LUNs (the app probes up to 32 depending on kernel support), rescan the SCSI host to see LUNs 8+ (replace `host0` with your host and adjust the range to your LUN count):
  ```bash
  for l in 8 9 10 11 12 13 14 15; do
      echo "0 0 $l" | sudo tee /sys/class/scsi_host/host0/scan > /dev/null
  done
  ```
- **Unassociated media after restart**: If the app restarts while media are still mounted, any LUN whose backing file cannot be matched to a verified association is treated as unassociated, and destructive file operations on it stay locked until it is ejected.

Tested on Xiaomi Mi 10 Ultra (`cas`): 10 consecutive on/off cycles recognized the selected ISO optical drive on Windows each time, with ADB online throughout.

## Reporting Bugs (No ADB Required)

You can collect logs directly on the phone, even when USB debugging is off:

1. Open **Settings → Diagnostic log**.
2. Keep **Hide folder names** enabled to exclude folder names. USB serial numbers are redacted automatically in exported files.
3. Tap **Share** to send the zip via another app, or **Save to Downloads** to store it locally. The zip contains `summary.txt`, recent `app.log`, and `device_snapshot.txt` (USB properties, configfs links, LUN states, and kernel log lines).
4. Open a new issue on [pyjim520/ISOdroid/issues](https://github.com/pyjim520/ISOdroid/issues/new/choose), paste the summary (via **Copy summary**), and attach the zip.

If you do have ADB available, logs also go to logcat under tag `ISOdroid`:
```bash
adb logcat -v threadtime -s ISOdroid
```

## Building from Source

Requires JDK 21 and Android SDK 34.

```bash
./gradlew assembleDebug          # builds app-debug.apk (applicationId suffix .debug)
./gradlew testDebugUnitTest      # JVM unit tests
bash app/src/test/scripts/script-tests.sh
bash app/src/test/scripts/rom-matrix-tests.sh
```

On Windows with Git Bash, enable native symlinks for shell test suites:
```powershell
$env:MSYS = "winsymlinks:nativestrict"
bash app/src/test/scripts/script-tests.sh
bash app/src/test/scripts/rom-matrix-tests.sh
```

### Versioning

- `versionCode` is derived deterministically as `1000 + git commit count`, ensuring monotonic upgrades across machines and CI.
- `versionName` defaults to `<baseVersion>-dev.<shortSha>` (with `-dirty` appended when the working tree has uncommitted changes), or an explicit `-PversionName` / `VERSION_NAME` override.
- For signed release builds on Windows (reads credentials from untracked `keystore/signing.env` and verifies the APK certificate fingerprint):
  ```powershell
  .\scripts\build-release.ps1 -Mode Beta -VersionName 1.3.0-beta.1
  .\scripts\build-release.ps1 -Mode Release -VersionName 1.3.0   # requires clean worktree and tag v1.3.0
  ```

## License & Attribution

MIT License. Copyright (c) 2026 rodrig20, with modifications Copyright (c) 2026 pyjim520. See [LICENSE](LICENSE).

## Disclaimer

ISOdroid performs low-level USB gadget operations with root privileges. Compatibility varies by kernel and vendor ROM. Use at your own risk.
