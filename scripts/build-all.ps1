param(
    [string]$Jdk17 = $env:JAVA_HOME_17,
    [string]$Jdk21 = $env:JAVA_HOME_21,
    [string]$GradleExe = $env:GRADLE_EXE,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot

function Find-Jdk([int]$Major, [string]$Preferred) {
    if ($Preferred -and (Test-Path (Join-Path $Preferred "bin\javac.exe"))) { return $Preferred }
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        $ver = (& (Join-Path $env:JAVA_HOME "bin\java.exe") -version 2>&1 | Out-String)
        if ($ver -match ('"' + $Major + '\.')) { return $env:JAVA_HOME }
    }
    throw "Could not locate JDK $Major. Set `$env:JAVA_HOME_$Major or pass -Jdk$Major <path>."
}

if (-not $GradleExe) {
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) { $GradleExe = $cmd.Source }
}
if (-not $GradleExe -or -not (Test-Path $GradleExe)) {
    throw "Could not locate gradle executable. Add Gradle 8.13+ to PATH or pass -GradleExe <path>."
}
if ($GradleUserHome) { $env:GRADLE_USER_HOME = $GradleUserHome }

$ResolvedJdk17 = Find-Jdk 17 $Jdk17
$ResolvedJdk21 = Find-Jdk 21 $Jdk21

$Targets = @(
    @{ Name = "1.19.2-forge";    Jdk = $ResolvedJdk17; UseWrapper = $false },
    @{ Name = "1.20.1-forge";    Jdk = $ResolvedJdk17; UseWrapper = $false },
    @{ Name = "1.20.1-neoforge"; Jdk = $ResolvedJdk17; UseWrapper = $false },
    @{ Name = "1.20.1-fabric";   Jdk = $ResolvedJdk17; UseWrapper = $false },
    @{ Name = "1.21.1-neoforge"; Jdk = $ResolvedJdk21; UseWrapper = $false },
    @{ Name = "1.21.1-fabric";   Jdk = $ResolvedJdk21; UseWrapper = $false },
    @{ Name = "1.21.1-forge";    Jdk = $ResolvedJdk21; UseWrapper = $false },
    @{ Name = "1.21.11-fabric";  Jdk = $ResolvedJdk21; UseWrapper = $true }
)

foreach ($t in $Targets) {
    $dir = Join-Path $Root ("targets\" + $t.Name)
    Write-Host "=== Building $($t.Name) (JDK: $($t.Jdk)) ===" -ForegroundColor Cyan
    $env:JAVA_HOME = $t.Jdk
    Push-Location $dir
    $exe = if ($t.UseWrapper) { Join-Path $dir "gradlew.bat" } else { $GradleExe }
    & $exe build --no-daemon --max-workers=2 "-Dorg.gradle.jvmargs=-Xmx2G"
    $code = $LASTEXITCODE
    Pop-Location
    if ($code -ne 0) {
        throw "Build failed for $($t.Name) with exit code $code"
    }
}

Write-Host "All 8 RenderPulse targets built successfully!" -ForegroundColor Green
