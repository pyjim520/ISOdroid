# ISOdroid

ISOdroid is an Android app that turns your device into a bootable USB drive. With root access, it can mount disk image files (like `.iso`) and present them to a computer as a USB storage device, just like a flash drive.

> [!IMPORTANT]
> **Status:** This application is currently in its **testing phase**. You might encounter bugs or unexpected behavior depending on your kernel configuration. If you find any issues, please feel free to [open an issue](https://github.com/rodrig20/ISOdroid/issues) with your device logs and kernel version.

## Features

- **Image Library**: Authorize one local folder, scan its ISO/IMG files, or import images from a document provider.
- **USB Gadget Control**: Select images before starting USB sharing. Stopping sharing keeps your selections for next time.
- **Modern Interface**: Built with Jetpack Compose and Material 3 for a clean, modern user experience.
- **Manage Images**: Easily add or remove disk images from your mount list.
- **Power Management**: Pause charging when the kernel provides a supported control node.
- **Multiple Devices (LUNs)**: Supports multiple simulated storage devices. The maximum number of LUNs is set by the `FSG_MAX_LUNS` kernel macro.

## Requirements

- **Device & Kernel**: Most modern AOSP kernels have ConfigFS mass storage support (`CONFIG_USB_CONFIGFS_MASS_STORAGE`) and a writable `/config/usb_gadget` or `/sys/kernel/config/usb_gadget`. It ships enabled (`=y`) in Android's Generic Kernel Image baseline.
- **Root Access Methods**: Works with the usual root solutions such as **Magisk**, **KernelSU**, or similar.

## How to Use

1.  **Root Access**: The app needs root to manage USB gadget functionality. Make sure your device is rooted.
2.  **Grant Permissions**: Allow root access when prompted on first launch.
3.  **Choose a Library**: Select a local folder in Settings, or follow the folder prompt the first time you tap add (+). Changing folders requires sharing to be stopped and all media to be ejected.
4.  **Add Images**: Copy `.iso`/`.img` files into the library and refresh, use add (+) to import a file, or create a new disk image. Imports copy into the library without overwriting an existing file. Creating an image uses the configured library folder.
5.  **Select and Share**: Select the images while sharing is off, connect to a PC, then enable USB sharing. The selected images are loaded together.
6.  **Stop Sharing**: Stop sharing from the app. The selections stay checked; starting sharing again loads them again. You can also eject individual media while sharing.

## Note

New disk images are formatted in-app with the format from Settings (exFAT by default; FAT32, NTFS, ext4, F2FS or raw available, depending on your kernel's tools). FAT32 needs images of at least ~36MB.

USB ADB can disconnect during sharing and return after sharing stops. Use the phone UI to stop sharing, or prepare a trusted wireless debugging connection before device tests.

After an app restart, mounted media whose kernel-reported paths cannot be matched to a confirmed association appear as unassociated media. The app keeps conservative file-operation restrictions until the media are ejected.

More than 8 LUNs need a host rescan: the kernel may support up to 16, but Linux's `usb-storage` only scans LUNs 0-7 per device. Reveal the rest with (replace `host0` with the phone's host):
```bash
for l in 8 9 10 11 12 13 14 15; do
    echo "0 0 $l" | sudo tee /sys/class/scsi_host/host0/scan > /dev/null
done
```

## Tests

Run JVM tests with `./gradlew :app:testDebugUnitTest` and the script regression suite with `bash app/src/test/scripts/script-tests.sh`. The script suite uses a temporary fake ConfigFS tree and tool substitutes; it does not access a phone or format real devices.

On Windows, run the script suite in Git Bash with `MSYS=winsymlinks:nativestrict` and enable Windows symbolic link support. Device acceptance remains a separate step.

## Warning

ISOdroid performs low-level operations that require root. Misuse can cause system instability. Use at your own risk. The developers are not responsible for any damage to your device.
