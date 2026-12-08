; HomeLine Windows Inno Setup 6 Script
; Built by HomeLineWin/scripts/build.ps1 and .github/workflows/release-windows.yml

#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif
#ifndef AppArch
  #define AppArch "x64"
#endif
#ifndef PublishDir
  #define PublishDir "..\dist\publish\win-x64"
#endif
#ifndef OutputDir
  #define OutputDir "..\dist"
#endif
#ifndef OutputBaseFilename
  #define OutputBaseFilename "HomeLine-windows-x64-v" + AppVersion + "-setup"
#endif

[Setup]
AppId={{9B1E4C4A-8D2E-4A31-A72E-5E1E4A9D4011}
AppName=HomeLine
AppVersion={#AppVersion}
AppVerName=HomeLine {#AppVersion}
AppPublisher=NexVolf
AppPublisherURL=https://github.com/NexVolf/HomeLine
AppSupportURL=https://github.com/NexVolf/HomeLine/issues
AppUpdatesURL=https://github.com/NexVolf/HomeLine/releases
DefaultDirName={autopf}\HomeLine
DefaultGroupName=HomeLine
AllowNoIcons=yes
LicenseFile=..\..\LICENSE
OutputDir={#OutputDir}
OutputBaseFilename={#OutputBaseFilename}
SetupIconFile=..\src\HomeLine.App\Assets\HomeLine.ico
UninstallDisplayIcon={app}\HomeLine.exe
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
AppMutex=Local\HomeLine_SingleInstance_Mutex
CloseApplications=yes
RestartApplications=yes
#if AppArch == "arm64"
ArchitecturesAllowed=arm64
ArchitecturesInstallIn64BitMode=arm64
#else
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
#endif
MinVersion=10.0.19041

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked
Name: "startup"; Description: "Start HomeLine automatically when I sign in to Windows"; GroupDescription: "Startup:"
Name: "firewall"; Description: "Allow HomeLine through Windows Defender Firewall (requires Administrator install)"; GroupDescription: "Network:"; Check: IsAdminInstallMode

[Files]
Source: "{#PublishDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\HomeLine"; Filename: "{app}\HomeLine.exe"; IconFilename: "{app}\HomeLine.exe"
Name: "{group}\Uninstall HomeLine"; Filename: "{uninstallexe}"
Name: "{autodesktop}\HomeLine"; Filename: "{app}\HomeLine.exe"; IconFilename: "{app}\HomeLine.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "HomeLine"; ValueData: """{app}\HomeLine.exe"" --minimized"; Flags: uninsdeletevalue; Tasks: startup

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""HomeLine Inbound (Program)"" dir=in action=allow program=""{app}\HomeLine.exe"" enable=yes profile=any"; Flags: runhidden waituntilterminated; Tasks: firewall; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""HomeLine Outbound (Program)"" dir=out action=allow program=""{app}\HomeLine.exe"" enable=yes profile=any"; Flags: runhidden waituntilterminated; Tasks: firewall; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""HomeLine Signaling TCP 45455"" dir=in action=allow protocol=TCP localport=45455 enable=yes profile=any"; Flags: runhidden waituntilterminated; Tasks: firewall; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""HomeLine Discovery UDP 45454"" dir=in action=allow protocol=UDP localport=45454 enable=yes profile=any"; Flags: runhidden waituntilterminated; Tasks: firewall; Check: IsAdminInstallMode
Filename: "{app}\HomeLine.exe"; Description: "{cm:LaunchProgram,HomeLine}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""HomeLine Inbound (Program)"""; Flags: runhidden waituntilterminated; Check: IsAdminInstallMode; RunOnceId: "DelFwIn"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""HomeLine Outbound (Program)"""; Flags: runhidden waituntilterminated; Check: IsAdminInstallMode; RunOnceId: "DelFwOut"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""HomeLine Signaling TCP 45455"""; Flags: runhidden waituntilterminated; Check: IsAdminInstallMode; RunOnceId: "DelFwTcp"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""HomeLine Discovery UDP 45454"""; Flags: runhidden waituntilterminated; Check: IsAdminInstallMode; RunOnceId: "DelFwUdp"

[Code]
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  RoamingDir: string;
  LocalDir: string;
begin
  if CurUninstallStep = usPostUninstall then
  begin
    if not UninstallSilent then
    begin
      if MsgBox('Do you also want to delete your HomeLine settings, contacts, call history, and logs?', mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
      begin
        RoamingDir := ExpandConstant('{userappdata}\HomeLine');
        LocalDir := ExpandConstant('{localappdata}\HomeLine');
        if DirExists(RoamingDir) then
          DelTree(RoamingDir, True, True, True);
        if DirExists(LocalDir) then
          DelTree(LocalDir, True, True, True);
      end;
    end;
  end;
end;
