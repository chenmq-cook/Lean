# Lean · Android 公开版

Lean 1.5.17-mobile.1 可在 Android 8.0 及以上版本使用。应用离线保存饮食、运动、体重和动态记录，不申请联网、相机或整盘存储权限。请使用近期版本的 Android 系统 WebView。

公开版与 Windows 版共用仓库中的 [2,526 项内置食物](../data/foods.json)、[34 项运动](../data/exercises.json) 和牛油果图标。摄入量和消耗量为估算值。程序源码和项目文档使用 [MIT 许可证](../LICENSE)。该许可不扩展至第三方内容，数据来源和使用说明见 [NOTICE.md](../NOTICE.md)。APK 将这两份文件一并打包，可在应用中查看。

## 安装与迁移

选择 `Lean-1.5.17-Android.apk` 安装。包名为 `cn.lean.journal`，版本代码为 `1051701`。如已安装同签名版本，不必卸载；卸载或清除应用数据会删除本地记录和应用内快照。升级会更新内置食物库，不会将个人自建食物写进内置库。升级前请将备份另存到应用外。

- **换手机或在电脑和手机之间迁移**：在「设置 → 数据备份」点「导出带图 JSON」。可直接选择保存位置，不必先设置文件夹。将文件私下传到目标设备。手机上点「合并备份 → 打开备份文件」，核对记录数量和附图后确认。
- **用 Excel 查看**：点「导出表格（CSV）」。表格包含饮食、运动和体重，不含照片，不能代替完整备份。
- **生日和年龄**：生日可不填。填写后按设备当地日期计算周岁，清除后可手动填年龄。生日会写入 JSON 备份，请妥善保管。

手机合并时补入缺少的记录，保留同一天上午和下午分别新增的记录。同一条记录发生冲突时保留手机上的版本；同一天的体重以手机已有的有效数值为准。导入旧备份可能找回已删除的记录。空备份不能覆盖已有记录。合并前会保存当前快照；若本地文件和备用副本均损坏，应用会改用恢复流程，并保留损坏文件。

完整备份使用 `Lean-backup-1` 格式，单张照片上限 12 MiB，备份文件上限 40 MiB。两端不自动同步。使用手机生成的备份在其他版本恢复前，请先确认对方版本的导入规则。

## 从源码构建

以下命令在 Linux x86-64、JDK 21、Python 3.12、Android SDK Platform 35 和 Build Tools 35.0.0 上验证。请从完整仓库构建，不能只复制 `android/`。不需要 Node、Electron、Gradle 或开发者的私钥。

在仓库根目录执行：

```sh
export ANDROID_HOME=/path/to/Android/Sdk
bash android/build.sh
```

默认生成 `dist/Lean-1.5.17-Android-unsigned.apk`，可用于测试，安装前需签名。SDK 使用非标准布局时，可用 `BUILD_TOOLS` 和 `PLATFORM_JAR` 分别指定构建工具目录和 `android.jar` 的绝对路径。脚本按白名单打包资源，并校验两份公开数据文件的 SHA-256；变更数据前请审核来源、再分发条件和预期摘要。

### 使用自己的签名

请在仓库外保管密钥库及其密码文件。示例使用一个密码同时保护密钥和密钥库，密码文件首行为该密码。不要把密码写进命令行、脚本或 Git 仓库。

```sh
export SIGNING_STORE=/secure/path/release.p12
export SIGNING_PASSWORD_FILE=/secure/path/store-password
export SIGNING_ALIAS=your-alias
bash android/build.sh --sign
```

脚本验证签名后输出 `dist/Lean-1.5.17-Android.apk`。自行签名的构建不能覆盖使用其他证书的应用。请在独立测试设备或模拟器中验证，不要为解决签名冲突卸载保存着记录的应用。

## 验证

仅测试需要 Maven Central 的 `com.vaadin.external.google:android-json:0.0.20131108.vaadin1`、Python Playwright 和 Chromium。测试使用临时目录下的虚构数据，不会读取手机记录。

```sh
export TEST_JSON_JAR=/path/to/android-json-0.0.20131108.vaadin1.jar
export CHROME_BIN=/path/to/chromium
bash android/tests/run.sh
python3 android/tests/smoke.py
# 也可以验证已签名 APK。测试脚本接收相对于 android/ 的路径或绝对路径。
python3 android/tests/smoke.py "$PWD/dist/Lean-1.5.17-Android.apk"
```

存储测试覆盖数据校验、快照、附图归属、备份大小和合并冲突。界面测试直接读取 APK 里的页面和脚本，调用 JVM 中的实际存储类，并模拟系统对话框与输入法造成的视口变化。真机安装、系统文件授权和输入法行为仍需在 Android 设备上检查。

### 份数菜单

食物记录右上角默认只显示一个小份数按钮，点开才显示加一份、减一份和自定义份数。这个改动不改变记录或备份格式。
