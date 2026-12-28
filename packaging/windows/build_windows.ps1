param(
  [string]$Version = "1.1.0",
  [string]$Arch = "x86_64",
  [switch]$RequireInstaller
)
$ErrorActionPreference = "Stop"

$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$OutDir = Join-Path $RootDir "dist"
$RustTarget = if ($Arch -eq "arm64") { "aarch64-pc-windows-msvc" } else { "x86_64-pc-windows-msvc" }
$RustBin = Join-Path $RootDir "rust_core\target\$RustTarget\release\tg-rust-core.exe"
if (-not (Test-Path $RustBin)) {
  $RustBin = Join-Path $RootDir "rust_core\target\release\tg-rust-core.exe"
}
if (-not (Test-Path $RustBin)) {
  throw "Missing tg-rust-core.exe at $RustBin"
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$IconArg = @()
$IconPath = Join-Path $RootDir "assets\tg-power-suite.ico"
if (Test-Path $IconPath) {
  $IconArg = @("--icon", $IconPath)
}

pyinstaller --noconfirm --onedir --windowed `
  --name "tpot.g" `
  --distpath (Join-Path $OutDir "pyi-dist") `
  --workpath (Join-Path $OutDir "pyi-build") `
  @IconArg `
  --paths (Join-Path $RootDir "backend") `
  --add-data "$(Join-Path $RootDir 'frontend\dist');frontend\dist" `
  --add-data "$(Join-Path $RootDir 'assets');assets" `
  --add-data "$(Join-Path $RootDir 'alembic.ini');." `
  --add-data "$(Join-Path $RootDir 'backend\alembic');backend\alembic" `
  --add-data "$(Join-Path $RootDir 'VERSION');." `
  --add-binary "$RustBin;." `
  --collect-data "babelfish" `
  --collect-data "guessit" `
  --collect-data "rebulk" `
  --hidden-import "engineio.async_drivers.asgi" `
  --hidden-import "pystray" `
  --hidden-import "pystray._win32" `
  --hidden-import "uvicorn" `
  --hidden-import "telethon" `
  --hidden-import "cryptg" `
  --hidden-import "aiosqlite" `
  --hidden-import "sqlalchemy" `
  --hidden-import "alembic" `
  --hidden-import "app.main" `
  (Join-Path $RootDir "backend\run.py")

$BundleDir = Join-Path $OutDir "pyi-dist\tpot.g"
if (-not (Test-Path (Join-Path $BundleDir "tpot.g.exe"))) {
  throw "Missing tpot.g.exe in $BundleDir"
}

# Optional code signing before archiving/installer creation so shipped artifacts contain signed binaries
if (-not [string]::IsNullOrWhiteSpace($env:WINDOWS_CERT_PFX) -and -not [string]::IsNullOrWhiteSpace($env:WINDOWS_CERT_PASSWORD)) {
  if (-not (Test-Path $env:WINDOWS_CERT_PFX)) {
    throw "WINDOWS_CERT_PFX file not found: $($env:WINDOWS_CERT_PFX)"
  }
  $SigntoolPath = (Get-Command "signtool.exe" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -First 1)
  if (-not $SigntoolPath) {
    $SigntoolPath = Get-ChildItem -Path "${env:ProgramFiles(x86)}\Windows Kits\10\bin" -Filter "signtool.exe" -Recurse -ErrorAction SilentlyContinue |
      Where-Object { $_.FullName -match '\\x64\\signtool\.exe$' } |
      Sort-Object FullName -Descending |
      Select-Object -ExpandProperty FullName -First 1
  }
  if (-not $SigntoolPath) {
    throw "signtool.exe not found on runner."
  }
  $SignTargets = @((Join-Path $BundleDir "tpot.g.exe"))
  $BundledRust = Get-ChildItem -Path $BundleDir -Filter "tg-rust-core.exe" -Recurse -ErrorAction SilentlyContinue |
    Select-Object -ExpandProperty FullName
  if ($BundledRust) {
    $SignTargets += $BundledRust
  }
  foreach ($Target in $SignTargets) {
    if (Test-Path $Target) {
      Write-Host "Signing $Target"
      & $SigntoolPath sign /f $env:WINDOWS_CERT_PFX /p $env:WINDOWS_CERT_PASSWORD /tr http://timestamp.digicert.com /td sha256 /fd sha256 $Target
      if ($LASTEXITCODE -ne 0) {
        throw "signtool failed for $Target with exit code $LASTEXITCODE"
      }
    }
  }
}

$ManifestArch = if ($Arch -eq "arm64" -or $Arch -eq "aarch64") { "arm64" } else { "amd64" }
function Write-InstallManifest {
  param(
    [string]$TargetDir,
    [string]$Method
  )
  $ManifestPath = Join-Path $TargetDir "install.json"
  $Manifest = [ordered]@{
    method = $Method
    platform = "windows"
    arch = $ManifestArch
    version = $Version
    managed_by_updater = $true
  }
  $Manifest | ConvertTo-Json -Depth 2 | Set-Content -Encoding UTF8 $ManifestPath
}

# Portable ZIP (flattened contents so auto-updates do not nest tpot.g\tpot.g\)
Write-InstallManifest -TargetDir $BundleDir -Method "windows_portable"
$PortableZip = Join-Path $OutDir "TPot.G-$Version-windows-$Arch-portable.zip"
if (Test-Path $PortableZip) { Remove-Item $PortableZip -Force }
if (Get-Command "7z" -ErrorAction SilentlyContinue) {
  & 7z a -tzip -mx=5 $PortableZip "$BundleDir\*" | Out-Null
  if ($LASTEXITCODE -ne 0) {
    throw "7z exited with code $LASTEXITCODE"
  }
} else {
  Compress-Archive -Path "$BundleDir\*" -DestinationPath $PortableZip
}

# Inno Setup Installer
Write-InstallManifest -TargetDir $BundleDir -Method "windows_installer"
$IsccPath = $null
$IsccCmd = Get-Command "ISCC.exe" -ErrorAction SilentlyContinue
if ($IsccCmd -and $IsccCmd.Source) {
  $IsccPath = $IsccCmd.Source
}
if (-not $IsccPath -and (Test-Path "C:\Program Files (x86)\Inno Setup 6\ISCC.exe")) {
  $IsccPath = "C:\Program Files (x86)\Inno Setup 6\ISCC.exe"
}
if (-not $IsccPath -and (Test-Path "C:\Program Files\Inno Setup 6\ISCC.exe")) {
  $IsccPath = "C:\Program Files\Inno Setup 6\ISCC.exe"
}
if ($IsccPath) {
  $IssPath = Join-Path $OutDir "tpot.g.iss"
  $ArchMode = if ($Arch -eq "arm64") { "arm64" } else { "x64compatible" }
  $SetupIconLine = if (Test-Path $IconPath) { "SetupIconFile=$IconPath" } else { "" }
  @"
[Setup]
AppId={{A91FF729-20F8-5D7B-88A7-A300D2B1CCB6}}
AppName=TPot.G
AppVersion=$Version
AppPublisher=TPot.G Contributors
DefaultDirName={autopf}\tpot.g
DefaultGroupName=TPot.G
OutputDir=$OutDir
OutputBaseFilename=TPot.G-$Version-windows-$Arch-setup
Compression=lzma2
SolidCompression=yes
CloseApplications=force
RestartApplications=no
ArchitecturesInstallIn64BitMode=$ArchMode
$SetupIconLine

[Files]
Source: "$BundleDir\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\TPot.G"; Filename: "{app}\tpot.g.exe"
Name: "{autodesktop}\TPot.G"; Filename: "{app}\tpot.g.exe"

[Run]
Filename: "{app}\tpot.g.exe"; Description: "Launch TPot.G"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{sys}\taskkill.exe"; Parameters: "/F /T /IM tpot.g.exe"; Flags: runhidden; StatusMsg: "Stopping TPot.G..."; RunOnceId: "StopTPotG"
Filename: "{sys}\taskkill.exe"; Parameters: "/F /IM tg-rust-core.exe"; Flags: runhidden; StatusMsg: "Stopping TPot.G background service..."; RunOnceId: "StopRustCore"

[Code]
procedure StopRunningTPotG();
var
  ResultCode: Integer;
begin
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /T /IM tpot.g.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /T /IM tg-rust-core.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(600);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopRunningTPotG();
  Result := '';
end;

function InitializeUninstall(): Boolean;
begin
  StopRunningTPotG();
  Result := True;
end;
"@ | Set-Content -Encoding UTF8 $IssPath
  & $IsccPath $IssPath
  if ($LASTEXITCODE -ne 0) {
    throw "Inno Setup (ISCC.exe) exited with code $LASTEXITCODE"
  }
} elseif ($RequireInstaller) {
  throw "Inno Setup (ISCC.exe) is required to build the Windows installer."
}
