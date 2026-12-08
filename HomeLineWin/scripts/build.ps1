<#
.SYNOPSIS
    Builds, tests, and packages HomeLine for Windows (x64 and/or arm64).
.EXAMPLE
    .\scripts\build.ps1 -Version 1.0.0 -Arch both
#>
[CmdletBinding()]
param(
    [string]$Version = $(if ($env:VERSION) { $env:VERSION } else { "1.0.0" }),
    [ValidateSet("x64", "arm64", "both")]
    [string]$Arch = "x64",
    [switch]$SkipTests,
    [switch]$SkipInstaller
)

$ErrorActionPreference = "Stop"

$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Push-Location $RootDir
try {
$SlnPath = Join-Path $RootDir "HomeLine.sln"
$AppProj = Join-Path $RootDir "src\HomeLine.App\HomeLine.App.csproj"
$LoopbackProj = Join-Path $RootDir "tools\HomeLine.LoopbackTest\HomeLine.LoopbackTest.csproj"
$IssPath = Join-Path $RootDir "installer\HomeLine.iss"
$DistDir = Join-Path $RootDir "dist"

$RawVersion = $Version.Trim()
$TagVersion = if ($RawVersion.StartsWith("v", [System.StringComparison]::OrdinalIgnoreCase)) { $RawVersion } else { "v$RawVersion" }
$CleanVersion = $TagVersion.TrimStart('v', 'V')

Write-Host "=== HomeLine Windows Build ($TagVersion / arch=$Arch) ===" -ForegroundColor Green

$dotnetVersion = (& dotnet --version).Trim()
Write-Host "Using .NET SDK: $dotnetVersion"

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

function Invoke-LoggedStep {
    param([string]$Label, [scriptblock]$Action)
    Write-Host $Label
    $output = & $Action 2>&1
    $code = $LASTEXITCODE
    $errLines = @()
    foreach ($line in $output) {
        $txt = "$line"
        Write-Host $txt
        if ($code -ne 0 -and ($txt -match '\berror\b|CS\d{4}|MSB\d{4}|NU\d{4}|XDG\d{4}|MC\d{4}|SYSLIB\d{4}|FAILED|Exception')) {
            $errLines += $txt
        }
    }
    if ($code -ne 0) {
        if ($errLines.Count -eq 0) {
            $errLines = @($output | ForEach-Object { "$_" } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 10)
        }
        foreach ($e in ($errLines | Select-Object -First 10)) {
            Write-Host "::error::$e"
        }
        Write-Host "::error::$Label failed with exit code $code"
        throw "$Label failed with exit code $code."
    }
}

if (-not $SkipTests) {
    Invoke-LoggedStep "Restoring HomeLine.sln..." { & dotnet restore $SlnPath --verbosity minimal }
    Invoke-LoggedStep "Testing HomeLine.sln..." { & dotnet test $SlnPath --configuration Release --no-restore --verbosity minimal }
    Invoke-LoggedStep "Running HomeLine.LoopbackTest..." { & dotnet run --project $LoopbackProj --configuration Release --no-restore }
}

function Find-Iscc {
    $cmd = Get-Command "ISCC.exe" -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "${env:ProgramFiles}\Inno Setup 6\ISCC.exe",
        "${env:LOCALAPPDATA}\Programs\Inno Setup 6\ISCC.exe"
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return $c }
    }
    return $null
}

$IsccExe = $null
if (-not $SkipInstaller) {
    $IsccExe = Find-Iscc
    if (-not $IsccExe) {
        Write-Warning "Inno Setup 6 (ISCC.exe) not found; setup .exe packaging will be skipped. Install via: choco install innosetup"
    } else {
        Write-Host "Using Inno Setup compiler: $IsccExe"
    }
}

$TargetArchs = if ($Arch -eq "both") { @("x64", "arm64") } else { @($Arch) }

foreach ($a in $TargetArchs) {
    $rid = "win-$a"
    $publishDir = Join-Path $DistDir "publish\$rid"
    if (Test-Path $publishDir) { Remove-Item -Recurse -Force $publishDir }

    Write-Host "Publishing self-contained HomeLine.App for $rid (VERSION=$CleanVersion)..."
    Invoke-LoggedStep "dotnet publish $rid" {
        & dotnet publish $AppProj `
            --configuration Release `
            --runtime $rid `
            --self-contained true `
            -p:VERSION=$CleanVersion `
            -p:DebugType=None `
            -p:DebugSymbols=false `
            --output $publishDir
    }

    $exePath = Join-Path $publishDir "HomeLine.exe"
    if (-not (Test-Path $exePath)) { throw "Expected executable missing: $exePath" }

    $verInfo = (Get-Item $exePath).VersionInfo
    Write-Host "Published $rid HomeLine.exe FileVersion=$($verInfo.FileVersion) ProductVersion=$($verInfo.ProductVersion)"

    # Portable ZIP
    $zipName = "HomeLine-windows-$a-$TagVersion-portable.zip"
    $zipPath = Join-Path $DistDir $zipName
    if (Test-Path $zipPath) { Remove-Item -Force $zipPath }
    Compress-Archive -Path (Join-Path $publishDir "*") -DestinationPath $zipPath -CompressionLevel Optimal
    $zipHash = (Get-FileHash $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    "$zipHash  $zipName" | Out-File -FilePath "$zipPath.sha256" -Encoding ascii -NoNewline
    Write-Host "Created portable package: $zipPath"

    # Inno Setup Installer
    if ($IsccExe) {
        $setupBase = "HomeLine-windows-$a-$TagVersion-setup"
        & $IsccExe `
            "/DAppVersion=$CleanVersion" `
            "/DAppArch=$a" `
            "/DPublishDir=$publishDir" `
            "/DOutputDir=$DistDir" `
            "/DOutputBaseFilename=$setupBase" `
            $IssPath
        if ($LASTEXITCODE -ne 0) { throw "ISCC.exe failed for $rid." }

        $setupPath = Join-Path $DistDir "$setupBase.exe"
        $setupHash = (Get-FileHash $setupPath -Algorithm SHA256).Hash.ToLowerInvariant()
        "$setupHash  $setupBase.exe" | Out-File -FilePath "$setupPath.sha256" -Encoding ascii -NoNewline
        Write-Host "Created installer: $setupPath"
    }
}

Write-Host "=== Build complete! Artifacts in $DistDir ===" -ForegroundColor Green
}
finally {
    Pop-Location
}
