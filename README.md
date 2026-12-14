<p align="center"><img src="assets/lean-avocado.png" width="84" alt="Lean 牛油果图标"></p>
<h1 align="center">Lean · 饮食与运动手记</h1>
<p align="center">在 Windows 和 Android 上记录饮食、运动、体重和动态。无需注册，支持离线使用。</p>
<p align="center"><a href="#从源码运行">从源码运行</a> · <a href="#数据与备份">数据与备份</a> · <a href="#测试与打包">测试与打包</a> · <a href="android/README.md">Android 构建</a> · <a href="LICENSE">MIT</a></p>

![今日记录页面，展示剩余预算、营养进度和分餐记录](docs/today.png)

## 日常使用

- **记一餐**　搜索食物，输入克数或份数，也可以手填营养数据、添加照片，将常吃的食物收藏起来。
- **看预算**　查看已摄入、剩余热量和三大营养素。运动消耗按设置的比例计入当天预算，展开计算明细可核对。
- **记体重**　选择日期补记体重，查看近期变化、目标距离和历史记录。
- **回顾一段时间**　通过月历回到某一天，查看摄入与运动记录，用趋势图对照每日预算和体重变化。
- **写动态**　用照片和短文保留当天的感受。

<details>
<summary>查看统计页截图</summary>

![热量日历、本期小结与体重趋势](docs/stats.png)

</details>

截图均使用虚构记录。本版随附 2,526 项内置食物和 34 项运动参考。食物来源与估算标注见各条目，不含个人记录或应用内自建食物。可在「设置 → 食物与运动」中补充自己的食物。估算值仅供记录参考，详见[数据与第三方组件说明](NOTICE.md)。

## 下载

Windows x64 安装包和 Android 8.0+ 的 APK 均从 [GitHub Releases](https://github.com/chenmq-cook/Lean/releases) 获取。Windows 安装程序未做 Windows 代码签名，下载后可按同页的 `SHA256SUMS.txt` 核对文件。

## 从源码运行

### Windows

在 Windows 上安装 Node.js 和 pnpm。本项目使用 Node.js 26、pnpm 11 和 Electron 45 验证。在仓库根目录打开 PowerShell，依次运行以下命令。

```powershell
pnpm install --frozen-lockfile --ignore-scripts
pnpm exec install-electron
pnpm start
```

首次准备 Electron 运行时需要联网。如果窗口启动后立即退出，请参考 [Windows 启动排查](docs/windows.md)。开发模式默认使用独立的 Lean-Dev 目录，打开后不会自动加载安装版的个人记录。

### Android

Android 版支持 Android 8.0 及以上。构建步骤、SDK 要求与签名说明见 [Android 构建文档](android/README.md)。两个平台均内置相同的食物与运动参考数据。

## 历史热量目标

新热量目标从设备当天生效，已经有目标记录的过去日期不会改用新目标。仍可补录、编辑和删除往日的食物、运动、体重与备注；摄入和结余会随记录更新。没有可核对目标的旧日期会注明未知，不拿今天的目标补填。

## Windows GPT 助手

左侧点「GPT 助手」，可按日期选择饮食、运动、体重趋势或目标摘要。四项默认不勾选；先预览实际发送的文字，再确认联网。不会自动上传图片、备注或个人档案，也不会替你修改记录。其它功能仍可离线使用。

支持已验证的 Codex CLI 0.173.0 和 0.172.0-alpha.2。已用 npm 安装 0.173.0 的 Windows 用户可以复用现有 CLI，不必降级；如果未自动找到，用「选择 codex.exe」选择原生可执行文件。首次使用按提示在 Lean 的独立配置目录登录。详见 [GPT 助手说明](Lean-GPT-使用说明.md)。

## 数据与备份

| 使用方式 | 默认数据目录 |
| --- | --- |
| 安装版 | `%APPDATA%\Lean` |
| 源码开发模式 | `%APPDATA%\Lean-Dev` |

点击侧栏下方的「数据文件位置」可确认实际路径。记录保存在 `data.json`，附图保存在同级 `images` 文件夹。应用支持本地快照、带图 JSON 备份和 CSV 表格。两端的「设置 → 数据备份」都优先展示带图 JSON；在 Windows 上可直接选择保存位置，无需先设置云盘目录。CSV 不含附图，不能用于恢复。

从 Windows 迁移到 Android 时，把带图 JSON 传到手机，在「设置 → 数据备份」点「合并备份」并选文件。Android 会保留已有记录、添加备份里的新记录；同一条记录冲突时以手机为准。Windows 保留原有的恢复流程，恢复前请另存当前数据。

升级前先保存并退出 Lean，将整个数据目录复制到其他位置，再运行新版安装程序。更新后核对记录和附图。使用云盘同步时，请妥善设置备份目录的访问权限。

## 测试与打包

```powershell
pnpm test
pnpm run test:e2e
pnpm run build:win
```

存储测试和界面测试使用临时数据。Windows 打包需要 NSIS 3，若安装在非默认位置，可将环境变量 `MAKENSIS` 设为 makensis.exe 的完整路径。生成的安装包和解压目录都位于 `dist/`，构建命令不会自动安装或上传。

## 代码导览

| 路径 | 用途 |
| --- | --- |
| `main.js`、`preload.js` | 桌面窗口、数据读写、备份和界面通信 |
| `renderer/` | 页面、样式、营养计算、图表和交互 |
| `data/` | 两端共用的食物与运动目录 |
| `android/` | Android 外壳、移动界面、构建脚本及测试 |
| `dev/`、`setup.nsi` | 测试、Windows 构建脚本和安装向导 |

## 参与贡献

欢迎提交问题和改进建议。复现问题时请使用示例数据，分享截图前检查日期、体重、头像和本机路径。提交食物条目时请注明份量、计量单位、数值来源及再分发条件。

Lean 程序采用 [MIT 许可证](LICENSE)；随附的第三方参考数据及运行时见 [NOTICE](NOTICE.md)。
