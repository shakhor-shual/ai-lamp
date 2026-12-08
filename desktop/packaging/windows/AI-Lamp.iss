#define AppName "AI-Lamp"
#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
#ifndef StageDir
  #define StageDir "stage"
#endif

[Setup]
AppId=AI-Lamp.Desktop
AppName={#AppName}
AppVersion={#AppVersion}
DefaultDirName={localappdata}\Programs\AI-Lamp
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=output
OutputBaseFilename=AI-Lamp-Setup-x64
Compression=lzma2/fast
SolidCompression=yes
SetupIconFile=ai-lamp.ico
UninstallDisplayIcon={app}\AI-Lamp.ico
CloseApplications=yes
RestartApplications=no

[Files]
Source: "{#StageDir}\*"; DestDir: "{app}"; Excludes: "*.obj,*.lib,*.prl,*.pdb,__pycache__,objects-Debug,objects-Release"; Flags: ignoreversion recursesubdirs createallsubdirs

[InstallDelete]
; Remove the bundled Chromium files left by earlier Windows installers.
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\*WebEngine*"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\doc\*webengine*"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\glue\*webengine*"
Type: filesandordirs; Name: "{app}\python\Lib\site-packages\PySide6\include\QtWebEngine*"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\typesystems\*webengine*"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\plugins\webview\qtwebview_webengine.dll"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\plugins\designer\*webengine*"
Type: filesandordirs; Name: "{app}\python\Lib\site-packages\PySide6\qml\QtWebEngine"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\metatypes\*webengine*"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\translations\qtwebengine_*.qm"
Type: filesandordirs; Name: "{app}\python\Lib\site-packages\PySide6\translations\qtwebengine_locales"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\resources\qtwebengine_*.pak"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\resources\icudtl.dat"
Type: files; Name: "{app}\python\Lib\site-packages\PySide6\resources\v8_context_snapshot*.bin"

[Icons]
Name: "{autoprograms}\AI-Lamp"; Filename: "{app}\python\pythonw.exe"; Parameters: "-m ailamp_desktop"; WorkingDir: "{app}\desktop"; IconFilename: "{app}\AI-Lamp.ico"

[Run]
Filename: "{app}\python\pythonw.exe"; Parameters: "-m ailamp_desktop"; WorkingDir: "{app}\desktop"; Description: "Launch AI-Lamp"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{app}\python\pythonw.exe"; Parameters: "-m ailamp_desktop gateway stop"; WorkingDir: "{app}\desktop"; Flags: runhidden waituntilterminated; RunOnceId: StopGateway
