# AzurPilot DSBE · DroidSpaces Backend

独立 Android 增强版，applicationId `com.azurpilot.dsbe`。Kotlin namespace 保留原值以兼容 JNI。`main` 对齐官方 `wess09/main`，`dev` 维护增强改动。

- 管理 → 运行时后端：自动检测、强制 Droidspaces、强制 PRoot。容器名 `azurpilot-dsbe`。
- 可以与原应用并存安装，但请先在旧版停止运行环境。两者仍共用默认 WebUI、设备桥和推理端口。新应用不继承旧包的私有数据或 Root 授权。
- APK 只检查此 fork 的 GitHub 最新正式 Release 中的 `dsbe.json`。首次发布前没有安装包更新。Debian Runtime、OCR 和 AP 热更新沿用原渠道。
- `tools/build/android/dsbe.properties` 的 base 是对应上游基线标识，不代表自动跟踪官方最新版本。每次发布都要递增 revision（Android versionCode），包括更换 base 时。版本名为 `<base>+ds.<revision>`。

## 构建与发布

推送 dev 触发 DSBE Android 测试与 ARM64 Debug 构建（仅文档或心跳变动除外）。调试证书是公开的，不要用于正式发布。Debug 与 Release 同包名不同签名，长期使用请从第一版开始安装正式签名包。

在 Windows PowerShell 运行以下命令一次，需要 JDK 及已登录的 gh。密钥保存在仓库外。交互输入强密码，并将密码和证书文件分别做离线备份。不要把密码、密钥或 Base64 文本提交到仓库。

```powershell
$repo = 'mineextremely/AzurPilot-for-Android'
$dir = Join-Path $HOME '.android-dsbe'
New-Item -ItemType Directory -Force $dir | Out-Null
$key = Join-Path $dir 'dsbe-release.p12'
if (Test-Path $key) { throw "Key already exists" }
keytool -genkeypair -storetype PKCS12 -keystore $key -alias dsbe -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=AzurPilot DSBE"
if ($LASTEXITCODE) { throw "keytool failed" }
keytool -list -v -keystore $key -alias dsbe
```

在 GitHub Settings → Environments 创建 `dsbe-release`，限制仅 dev 可部署，建议配置人工批准。以下步骤只在选择使用 GitHub 托管签名时执行。第二条命令交互输入同一个密钥库密码。

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes($key)) | gh secret set DSBE_KEYSTORE_BASE64 --env dsbe-release -R $repo
gh secret set DSBE_KEYSTORE_PASSWORD --env dsbe-release -R $repo
gh workflow run dsbe.yml --ref dev -f publish=true -R $repo
```

正式发布任务在独立 runner 上签名，验证后生成 `dsbe-<revision>`、`DSBE-arm64-v8a.apk` 与 `dsbe.json`。不要复用已发布的 revision。发布后确认 GitHub Latest 指向该版本，并核对签名证书指纹。

## 本机 WSL 构建

```bash
source ~/azurpilot-build/bin/env.sh
cd /mnt/d/Tools/AzurPilot-for-Android
python3 tools/android/fetch_mnn_runtime.py
(cd src/ui && flutter pub get)
cd tools/build/android
./gradlew :app:assembleDebug -Pazurpilot.abi=arm64-v8a -Pazurpilot.releaseAbi=arm64-v8a
```

原项目许可与第三方声明保留在仓库根目录。
