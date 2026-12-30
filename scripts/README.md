# scripts/ — 本地构建工具

本目录存放 Windows 下的一键签名构建脚本。任何平台（Linux / macOS / Windows）都可以直接用 Gradle 包装器构建，无需本目录脚本：

```bash
./gradlew assembleDebug
./gradlew assembleRelease    # 未配置签名环境变量时输出未签名 APK
```

## 目录结构

```
scripts/
├── build-release.ps1                一键签名构建 release APK 并回读核验版本与证书
└── tests/build-release.test.ps1     构建脚本 JDK 选择与版本兜底逻辑的测试
```

## 一键签名构建（Windows）

前置准备：`local.properties` 中配置 `sdk.dir`，并在 `keystore/signing.env` 中配置签名凭据（目录 `keystore/` 与 `dist/` 均已加入 `.gitignore`）。

`keystore/signing.env` 格式：

```properties
KEYSTORE_FILE=keystore/isodroid.jks
KEYSTORE_PASSWORD=<你的密钥库口令>
KEY_ALIAS=isodroid
KEY_PASSWORD=<你的密钥口令>
```

生成自签名密钥示例（JDK 17+ 自带 `keytool`）：

```bash
keytool -genkeypair -v \
  -keystore keystore/isodroid.jks \
  -alias isodroid -keyalg RSA -keysize 2048 -validity 10950 \
  -dname "CN=ISOdroid, OU=Dev, O=Personal, C=CN"
```

### 三种构建模式

```powershell
# Dev（默认）：自动命名 1.3.0-dev.<短哈希>，工作区有未提交改动时追加 -dirty
.\scripts\build-release.ps1 -Mode Dev

# Beta：指定预览版号（形如 1.3.0-beta.1 或 1.3.0-rc.1）
.\scripts\build-release.ps1 -Mode Beta -VersionName 1.3.0-beta.1

# Release：正式版，要求工作区干净且本地存在指向当前 HEAD 的 tag v1.3.0
.\scripts\build-release.ps1 -Mode Release -VersionName 1.3.0
```

可选参数：
- `-VersionCode <整数>`：覆盖默认的 `1000 + 提交总数`。
- `-BaseVersion <版本>`：Dev 模式的基准版本号，默认 `1.3.0`。
- `-SkipClean`：跳过 `clean` 做增量构建（更快）。

脚本会自动完成：
1. 查找可用 JDK（本机常见安装路径、`JAVA_HOME`、PATH 上的 `javac`）
2. 读取 Android SDK 路径及最新 `build-tools` 中的 `aapt` 与 `apksigner`
3. 调用 `gradlew assembleRelease` 并归档到 `dist/ISOdroid-<版本>.apk`
4. 用 `aapt dump badging` 回读 APK 内部实际版本号
5. 用 `apksigner verify --print-certs` 校验签名并打印证书 SHA-256 指纹
6. 输出 APK 文件 SHA-256，并写入 `dist/last-build.json`

> 首次升级你的本地签名密钥后，请把脚本打印的证书 SHA-256 指纹同步到 `README.md` 与 `README.zh-CN.md` 中，方便用户核对下载包来源。

## 行尾规范（跨平台重要）

App 内的 root shell 脚本位于 `app/src/main/assets/scripts/`。若被保存为 CRLF 行尾，在 Android 上执行时解释器路径会变成 `/system/bin/sh\r`，导致 `exit 126`。

仓库根 `.gitattributes` 已强制 `*.sh text eol=lf`。自查命令（PowerShell）：

```powershell
foreach ($s in Get-ChildItem app\src\main\assets\scripts\*.sh) {
  $b = [System.IO.File]::ReadAllBytes($s.FullName)
  $cr = ($b | Where-Object { $_ -eq 0x0D }).Count
  if ($cr -gt 0) { Write-Warning "$($s.Name) contains CR bytes ($cr)" }
}
```
