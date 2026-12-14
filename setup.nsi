Unicode true
!include "MUI2.nsh"

Name "Lean 热量与体重"
OutFile "dist\Lean-${VERSION}-setup.exe"
InstallDir "$LOCALAPPDATA\Programs\Lean"
InstallDirRegKey HKCU "Software\Lean" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma

!define MUI_ICON "assets\app.ico"
!define MUI_UNICON "assets\app.ico"
Icon "assets\app.ico"
UninstallIcon "assets\app.ico"
!define MUI_ABORTWARNING
!define MUI_WELCOMEFINISHPAGE_BITMAP "assets\wizard.bmp"
!define MUI_UNWELCOMEFINISHPAGE_BITMAP "assets\wizard.bmp"

!define MUI_WELCOMEPAGE_TITLE "安装 Lean 热量与体重"
!define MUI_WELCOMEPAGE_TEXT "Lean 用来记录每天吃了什么、动了多少、体重怎么变，记录保存在本机。可选 GPT 助手只在你确认后向 OpenAI 发送提问。$\r$\n$\r$\n安装会把程序放到你的用户目录，并在桌面和开始菜单建好快捷方式，不需要管理员权限。$\r$\n$\r$\n点「下一步」继续。"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\Lean.exe"
!define MUI_FINISHPAGE_RUN_TEXT "现在运行 Lean"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

Function .onInit
  FindWindow $0 "" "Lean"
  StrCmp $0 0 done
  MessageBox MB_OK "Lean 正在运行，请先退出，再点「确定」继续安装。"
  done:
FunctionEnd

; 安装结束时把桌面快捷方式指向「程序实际被装到的位置」。
; 静默安装（/S /D=自定义目录）时，如果不做这一步，桌面 .lnk 会指向
; $INSTDIR 以外的临时测试目录，导致卸载后桌面快捷方式失效。
Function .onInstSuccess
  Delete "$DESKTOP\Lean.lnk"
  CreateDirectory "$SMPROGRAMS\Lean"
  CreateShortcut "$DESKTOP\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico" 0
  CreateShortcut "$SMPROGRAMS\Lean\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico" 0
FunctionEnd

Section "Lean（必需）" SecMain
  SetOutPath "$INSTDIR"
  File /r "${STAGE}\*.*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"

  CreateShortcut "$DESKTOP\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico" 0
  CreateDirectory "$SMPROGRAMS\Lean"
  CreateShortcut "$SMPROGRAMS\Lean\Lean.lnk" "$INSTDIR\Lean.exe" "" "$INSTDIR\resources\app\assets\app.ico" 0
  CreateShortcut "$SMPROGRAMS\Lean\卸载 Lean.lnk" "$INSTDIR\Uninstall.exe" "" "$INSTDIR\Uninstall.exe" 0

  WriteRegStr HKCU "Software\Lean" "InstallDir" "$INSTDIR"
  !define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\Lean"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Lean 热量与体重"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "Publisher" "Lean"
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\resources\app\assets\app.ico"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNKEY}" "InstallLocation" "$INSTDIR"
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  Delete "$DESKTOP\Lean.lnk"
  RMDir /r "$SMPROGRAMS\Lean"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Lean"
  DeleteRegKey HKCU "Software\Lean"

  IfSilent noData
  MessageBox MB_YESNO|MB_ICONQUESTION "要连记录数据一起删除吗？$\r$\n（选「是」会删掉所有饮食、运动和体重记录；选「否」只卸载程序，以后重装数据还在。）" IDNO noData
  RMDir /r "$APPDATA\Lean"
  noData:

  RMDir /r "$INSTDIR"
SectionEnd
