# Changelog

本文件记录面向用户的重要版本变更。版本号遵循语义化版本（`MAJOR.MINOR.PATCH`），Git Tag 使用 `v<版本>` 前缀。

## [1.3.0] - 2026-12-30

首个基于独立包名 `io.github.pyjim520.isodroid` 开源维护的版本（上游分叉基线为 `v1.1.1`）。

### 功能与体验
- **简体中文界面与字符串资源国际化**：界面、错误提示与设置项完整支持中英文，随系统语言切换。
- **镜像库管理重构**：将“选择要共享的镜像”与“USB 设备是否开启”解耦；支持 SAF 文件夹授权与扫描、无覆盖导入（`.part` 临时文件 + 原子发布）、同名冲突拦截、已隐藏镜像恢复、自然文件名排序。
- **批量预装一次枚举**：开启共享时在绑定/属性切换前完成全部 LUN 介质与 `ro` / `cdrom` 标志写入并回读核验，消除空光驱提示和盘符跳动；超 LUN 选择或未预期的残留介质在写入前即被拒绝。
- **状态核验与关联保护**：以严格只读的多行快照脚本读取 UDC 与 LUN 状态，持久化 LUN 与条目的关联（支持主用户存储路径别名等价匹配、只读与光驱标志及 boot_id 核对）；未关联介质可直接在列表一键弹出。
- **离线诊断日志**：日志同时写入 logcat 与 App 私有目录的双文件滚动存储；设置页“诊断日志”支持分享或保存脱敏 zip（含只读 USB 现场快照）及复制摘要。
- **安装包与调试包独立包名**：`io.github.pyjim520.isodroid` 与上游原版互不冲突；调试构建使用 `.debug` 后缀并排安装。

### USB 稳定性修复
- **保持 `adbd` 在线**：全程避免 `sys.usb.config=none`（部分 ROM 在该值下会停止 `adbd` 导致有线和无线 ADB 同时断开）。
- **原生属性切换优先**：支持 `sys.usb.config=mass_storage,adb` init 规则的 ROM 交由 init 建链与绑定 UDC；无该规则的 ROM 走固定 `f1=ADB`、`f2=mass_storage` 链接顺序的有界手动回退。
- **规避驱动 INF 错绑**：共享时使用 PID `0x9015` 避免主机原厂驱动按日常 MTP PID/接口号硬绑；固定链接顺序保证 `bInterfaceNumber` 正确；保持 `os_desc/use` 状态以维持 ADB 的 WinUSB 扩展 ID 识别。
- **兼容厂商 USB HAL 抢占与 ramdump 自动挂载**：`ro.boot.ramdump=enable` 机型开启时临时关闭内存属性防止 init 自动回挂 ramdump 分区；关闭共享恢复开启前的 `sys.usb.config` 与描述符快照。
- **内核标志 ABI 正确性**：改 `ro`/`cdrom` 前先清空 LUN 介质并校验回读结果；`forced_eject` 按非零字节写入触发；未绑定状态的 LUN 允许正常清理。

### 工程与质量
- 建立确定性版本规则（`versionCode = 1000 + 提交总数`）与 `Dev`/`Beta`/`Release` 三档签名构建脚本（带 tag 一致性检查与证书 SHA-256 回读）。
- 新增 GitHub Actions CI 与 Release 工作流，以及 GitHub Issue 结构化表单。
- DataStore 在 `disk_items.json` 损坏时自动备份原件后再抛出异常，保留原始文件不被空列表覆盖。
- 精简未使用的依赖与死代码，消除冷启动重复状态核验，优化设置项单快照读取与脚本公共库缓存。

### 测试验证
- 实测设备 Xiaomi Mi 10 Ultra（`cas`）：从 `ro.boot.ramdump=enable` 初始状态连续开启/关闭 10 轮，Windows 均正确识别所选 ISO 光驱（盘内文件可读），关闭后干净恢复 `mtp,adb` 且 LUN 清空，全过程 ADB 保持在线。

## [1.1.1] - 2026-10-02（上游基线）
- 上游 `rodrig20/ISOdroid` 分叉基点（tag `v1.1.1`）。
