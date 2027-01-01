# ISOdroid

> [English README](README.md)

把已 Root 的安卓手机变成 USB 光驱或 U 盘：在镜像库里勾选 `.iso` / `.img` 镜像，一键开启 USB 共享，电脑端即可像读取实体光盘或 U 盘一样使用或引导这些镜像。

本仓库是基于 [rodrig20/ISOdroid](https://github.com/rodrig20/ISOdroid) 独立维护的分支，采用 MIT 许可证开源。

## 功能特性

- **受管镜像库**：授权一个本地文件夹统一存放和扫描镜像；支持从其他位置导入（不覆盖同名文件）和在手机内新建并格式化磁盘镜像（默认 exFAT，另支持 FAT32、NTFS、ext4、F2FS 或 raw，取决于内核工具）。
- **勾选预装、一次枚举**：在关闭共享时选好要共享的镜像；开启时先把全部选中镜像装入对应 LUN 并回读校验标志，然后再让主机枚举设备——不会先弹出空光驱再逐个跳动盘符。
- **中英文界面**：随系统语言自动切换（简体中文 / English）。
- **灵活的 LUN 设置**：支持设为光盘（只读）或可写 U 盘模式，自定义 USB 厂商/产品/序列号字符串，可探测内核 LUN 上限并设置设备数量。
- **保持 ADB 在线的原生模式切换**：ROM 具备 `sys.usb.config=mass_storage,adb` 原生 init 规则时，交由系统 init 规则完成切换，`adbd` 保持运行、USB 调试不断开。无此规则的 ROM 使用有界手动回退方案，并保持 `f1`（ADB）/`f2`（mass_storage）的接口顺序。
- **无 ADB 基线与纯存储模式**：在支持的 USB Gadget HAL V2 机型上支持关闭 USB 调试从充电基线共享；在已适配的机型配置（当前为小米 14 / `houji` 指定固件）上支持「纯存储」模式，不开 USB 调试直接共享单个只读 ISO（`F000`），关闭后精确恢复充电或原文件传输模式。
- **受控恢复与会话修复**：提供显式「恢复 USB 模式」入口、外部 MTP 接管后的会话让出，以及经用户确认的安全弹出与会话记录重置，处理残留介质与断链时不覆盖外部 USB 状态。
- **充电控制**：内核支持对应控制节点时可暂停充电（边开共享边保护电池）。

## 使用前提

- **Root 权限**：Magisk、KernelSU、APatch 或兼容的 `su`（对于 `ro.boot.ramdump=enable` 的机型，推荐带有 `resetprop` 工具）。
- **内核支持**：开启 ConfigFS 大容量存储（`CONFIG_USB_CONFIGFS_MASS_STORAGE`），且 `/config/usb_gadget` 或 `/sys/kernel/config/usb_gadget` 可写。大多数安卓 GKI 内核默认已开启。
- **必须是真机**：MuMu、雷电等模拟器通常没有 USB 控制器（UDC），无法模拟 USB 大容量存储设备。

## 安装与包名说明

- 正式安装包发布在 [GitHub Releases](https://github.com/pyjim520/ISOdroid/releases)。
- **应用包名**：`io.github.pyjim520.isodroid`（调试构建带 `.debug` 后缀）。
- 包名与签名均独立于上游原版，**可与原版并排安装互不覆盖**，两者的库设置互不影响。
- **发布证书 SHA-256 指纹**：
  `1F:7B:3E:1D:F3:24:1A:AE:95:73:B5:1E:27:F7:B7:E5:95:D3:67:F3:29:1D:84:B8:71:98:80:16:8B:43:02:57`

## 使用方法

1. 安装并打开应用，授予 Root（`su`）权限。
2. 在设置中指定一个**镜像文件夹**（首次点主页 `+` 时也会提示选择）。
3. 把 `.iso` / `.img` 文件复制进该文件夹后刷新，或点 `+` 导入其他位置的镜像，或直接新建格式化镜像。
4. 在主页勾选要共享的镜像，用数据线连上电脑，打开 **USB 共享**。
5. 用完在应用里关闭 USB 共享（共享可写镜像时请先在电脑上安全弹出）。勾选状态会保留，下次开启自动装回相同镜像。

## 已知约束与注意事项

- **停止共享前的弹出检查**：建议先在电脑端安全弹出可写镜像再停止共享。若弹出时电脑仍锁定该介质，应用默认拒绝强制解绑以保护未写入缓存的数据；在内核支持强制弹出时，可在提示条中手动确认执行强制弹出。
- **`ro.boot.ramdump` 属性**：当系统属性 `ro.boot.ramdump=enable` 时，开启共享会通过 `resetprop` 在当前内存中临时改为 `disable`；重启手机后恢复系统原值，不会改写系统分区文件。
- **Linux 下超过 8 个 LUN 需要重扫**：Linux `usb-storage` 默认只扫描每个 SCSI 设备的 LUN 0–7。若内核支持更多 LUN（具体取决于内核支持，应用探测上限为 32 个），执行下面命令可看到 8 号及以后的盘（把 `host0` 换成你电脑的对应主机号，并按实际 LUN 数调整范围）：
  ```bash
  for l in 8 9 10 11 12 13 14 15; do
      echo "0 0 $l" | sudo tee /sys/class/scsi_host/host0/scan > /dev/null
  done
  ```
- **重启后的未关联介质保护**：如果 App 在介质仍处于挂载状态时退出并被重新打开，无法与已确认记录匹配上的 LUN 会按“未关联介质”显示，在完成弹出前对这些介质文件的删除等破坏性操作保持锁定。

已在小米 10 至尊纪念版（`cas`）实测：连续 10 轮开启与关闭共享均能在 Windows 正确识别所选 ISO 光驱，全过程 ADB 保持在线。

## 反馈问题（不需要电脑 / 不需要开 USB 调试）

脱离 ADB 也能在手机上直接拿到完整诊断信息：

1. 打开 **设置 → 诊断日志**。
2. 开启 **隐藏文件夹名称** 可避免导出文件夹名。导出的文件会自动隐藏 USB 序列号。
3. 点 **分享** 通过其他应用发送 zip，或点 **保存到下载目录** 保存到本机。压缩包包含 `summary.txt`（版本与环境摘要）、`app.log`（应用与脚本执行日志）和 `device_snapshot.txt`（USB 属性、链接布局与内核日志尾部）。
4. 前往 [pyjim520/ISOdroid 提交 Issue](https://github.com/pyjim520/ISOdroid/issues/new/choose)，粘贴通过 **复制摘要** 得到的文本并把 zip 拖进附件上传。

如果你手边有电脑且已开启 ADB，日志也会同时写入 logcat（标签 `ISOdroid`）：
```bash
adb logcat -v threadtime -s ISOdroid
```

## 从源码构建

需要 JDK 21 和 Android SDK 34。

```bash
./gradlew assembleDebug          # 构建调试包（包名带 .debug 后缀）
./gradlew testDebugUnitTest      # JVM 单元测试
bash app/src/test/scripts/script-tests.sh        # 基础脚本测试台
bash app/src/test/scripts/rom-matrix-tests.sh    # 多 ROM 模型模拟测试台
```

Windows 下使用 Git Bash 跑脚本测试时，请开启原生符号链接支持：
```powershell
$env:MSYS = "winsymlinks:nativestrict"
bash app/src/test/scripts/script-tests.sh
bash app/src/test/scripts/rom-matrix-tests.sh
```

### 版本号规则与一键签名构建

- **`versionCode`**：按 `1000 + git 提交总数` 自动计算，跨电脑和 CI 单调递增。
- **`versionName`**：默认生成 `<基准版本>-dev.<短哈希>`（有未提交改动时追加 `-dirty`）；也可通过 `-PversionName` 或环境变量 `VERSION_NAME` 显式指定。
- **Windows 本地一键签名打包**（从已被 gitignore 的 `keystore/signing.env` 读取凭据，并回读校验 APK 版本与签名证书指纹）：
  ```powershell
  # 日常开发验证包
  .\scripts\build-release.ps1 -Mode Dev

  # 预览测试包
  .\scripts\build-release.ps1 -Mode Beta -VersionName 1.3.0-beta.1

  # 正式版（要求工作区无未提交改动，且存在指向当前 HEAD 的 tag v1.3.0）
  .\scripts\build-release.ps1 -Mode Release -VersionName 1.3.0
  ```
  详见 [scripts/README.md](scripts/README.md)。

## 开源许可与归属

MIT License。原项目版权归 `rodrig20` 所有（2026），本分支修改版权归 `pyjim520` 所有（2026），完整条款见 [LICENSE](LICENSE)。

## 免责声明

本应用以 Root 权限执行底层 USB gadget 配置操作，实际效果受内核与厂商 ROM 定制影响。请自行评估并承担使用风险。
