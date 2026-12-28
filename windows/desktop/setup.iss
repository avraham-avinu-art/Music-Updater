[Setup]
AppId=MusicUpdater.Desktop
AppName=מעדכן מיוזיק
AppVersion=0.11
DefaultDirName={localappdata}\Programs\MusicUpdater
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir=build
OutputBaseFilename=MusicUpdater-Setup-x64
WizardStyle=modern
Compression=lzma2/fast
SolidCompression=yes
UninstallDisplayIcon={app}\MusicUpdater.exe
[Languages]
Name: "hebrew"; MessagesFile: "compiler:Languages\Hebrew.isl"
[Files]
Source: "build\package\MusicUpdater\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion
[Tasks]
Name: "desktopicon"; Description: "יצירת קיצור דרך בשולחן העבודה"; Flags: unchecked
[Icons]
Name: "{userprograms}\מעדכן מיוזיק"; Filename: "{app}\MusicUpdater.exe"
Name: "{userdesktop}\מעדכן מיוזיק"; Filename: "{app}\MusicUpdater.exe"; Tasks: desktopicon
[Run]
Filename: "{app}\MusicUpdater.exe"; Description: "פתיחת מעדכן מיוזיק"; Flags: nowait postinstall skipifsilent
