## Windows 启动排查

如果在桌面工作区运行时窗口立即退出，或界面测试提示 `devtools target never appeared`，可在同一个 PowerShell 窗口中测试独立的 Electron 运行目录。下面的命令只复制已安装的运行时，不复制个人记录。

```powershell
$runtime = Split-Path (node -p "require('electron')")
$target = Join-Path $env:TEMP ("Lean-Electron-" + [guid]::NewGuid().ToString('N'))
Copy-Item -LiteralPath $runtime -Destination $target -Recurse
$env:ELECTRON_OVERRIDE_DIST_PATH = $target
pnpm start
```

关闭应用后，可在同一窗口执行 `pnpm run test:e2e`。关闭该 PowerShell 窗口即取消此次路径设置。
