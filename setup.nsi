Unicode true
!include "MUI2.nsh"
!include "x64.nsh"
Name "Lean"
OutFile "${SETUP}"
InstallDir "$LOCALAPPDATA\Programs\Lean"
InstallDirRegKey HKCU "Software\Lean" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma
VIProductVersion "${PRODUCT_VERSION}.0"
VIFileVersion "${PRODUCT_VERSION}.0"
VIAddVersionKey /LANG=2052 "ProductName" "Lean"
VIAddVersionKey /LANG=2052 "FileDescription" "Lean Windows x64 安装程序"
VIAddVersionKey /LANG=2052 "FileVersion" "${PRODUCT_VERSION}"
VIAddVersionKey /LANG=2052 "ProductVersion" "${PRODUCT_VERSION}"
VIAddVersionKey /LANG=2052 "LegalCopyright" "Lean contributors, MIT License"
!define MUI_ICON "${ICON}"
!define MUI_UNICON "${ICON}"
!define MUI_ABORTWARNING
!define MUI_WELCOMEPAGE_TITLE "安装 Lean ${PRODUCT_VERSION}"
!define MUI_WELCOMEPAGE_TEXT "Lean 是饮食、运动与体重记录应用。安装后用派发的账号密码登录即可使用；没有网络时也可以离线记录，联网后自动同步。$\r$\n$\r$\n升级安装不会删除本机已有的记录数据。安装前请先退出正在运行的 Lean。"
!define MUI_FINISHPAGE_RUN "$INSTDIR\Lean.exe"
!define MUI_FINISHPAGE_RUN_TEXT "立即启动 Lean"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"
!define UNKEY "Software\Microsoft\Windows\Uninstall\Lean"

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_OK|MB_ICONSTOP "Lean 需要 64 位 Windows。" /SD IDOK
    Abort
  ${EndIf}
  SetShellVarContext current
  FindWindow $0 "" "Lean"
  IntCmp $0 0 done
  MessageBox MB_OK|MB_ICONEXCLAMATION "Lean 正在运行，请先退出 Lean 再安装。" /SD IDOK
  Abort
  done:
FunctionEnd

Section "Lean"
  SetOutPath "$INSTDIR"
  SetOverwrite on
  File /r "${STAGE}\*.*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateDirectory "$SMPROGRAMS\Lean"
  CreateShortcut "$SMPROGRAMS\Lean\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico"
  CreateShortcut "$DESKTOP\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico"
  WriteRegStr HKCU "Software\Lean" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Lean"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${PRODUCT_VERSION}"
  WriteRegStr HKCU "${UNKEY}" "Publisher" "Lean contributors"
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\resources\app\assets\app.ico"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNKEY}" "InstallLocation" "$INSTDIR"
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  !include "${DELETE_PAYLOAD}"
  Delete "$DESKTOP\Lean.lnk"
  Delete "$SMPROGRAMS\Lean\Lean.lnk"
  RMDir "$SMPROGRAMS\Lean"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKCU "${UNKEY}"
  DeleteRegKey HKCU "Software\Lean"
SectionEnd
