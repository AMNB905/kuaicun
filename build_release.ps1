# Kuaicun (Android) one-click build + zipalign + sign
# Layout: source = this folder (C:\...\Android\source\Kuaicun)
#         signed apk      -> ..\..\release
#         intermediate    -> ..\..\intermediate\aligned | \unsigned | \test-reports
# Usage: powershell -NoProfile -File <this script>
param(
    [string]$Repo = $PSScriptRoot
)
$ErrorActionPreference = 'Stop'
. C:\toolchain\env.ps1

$sdk    = 'C:\Android\Sdk'
$bt     = "$sdk\build-tools\35.0.0"
$keyDir = 'C:\toolchain\keys'
$pk8    = "$keyDir\New_Key_20260627_132202.pk8"
$pem    = "$keyDir\New_Key_20260627_132202.x509.pem"

# AndroidRoot = <source>\..\..  (avoids non-ASCII literals in this script)
$sourceDir   = Split-Path $Repo -Parent
$androidRoot = Split-Path $sourceDir -Parent
$releaseDir  = Join-Path $androidRoot 'release'
$alignedDir  = Join-Path $androidRoot 'intermediate\aligned'
$unsignedDir = Join-Path $androidRoot 'intermediate\unsigned'
foreach ($d in @($releaseDir, $alignedDir, $unsignedDir)) { New-Item -ItemType Directory -Force $d | Out-Null }

# AGP/unit tests reject non-ASCII project paths on Windows; expose the source dir
# through an ASCII junction C:\build\Kuaicun -> $Repo and build via that path.
$link = 'C:\build\Kuaicun'
if (-not (Test-Path $link)) {
    cmd /c mklink /J $link $Repo | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "mklink /J $link failed" }
}

$gradleFile = Join-Path $Repo 'app\build.gradle.kts'
$vc = (Select-String -Path $gradleFile -Pattern '^\s*versionCode\s*=\s*(\d+)').Matches.Groups[1].Value
$vn = (Select-String -Path $gradleFile -Pattern 'versionName\s*=\s*"([^"]+)"').Matches.Groups[1].Value
Write-Host "==> Building Kuaicun $vn ($vc)" -ForegroundColor Cyan

& gradle -p $link :app:assembleRelease --console=plain
if ($LASTEXITCODE -ne 0) { throw "gradle assembleRelease failed (exit $LASTEXITCODE)" }

$unsigned = Join-Path $Repo 'app\build\outputs\apk\release\app-release-unsigned.apk'
if (-not (Test-Path $unsigned)) { throw "missing $unsigned" }
Copy-Item $unsigned (Join-Path $unsignedDir "Kuaicun-$vn-unsigned.apk") -Force

$aligned = Join-Path $alignedDir "Kuaicun-$vn-aligned.apk"
$signed  = Join-Path $releaseDir "Kuaicun-$vn.apk"

& "$bt\zipalign.exe" -p -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

& "$bt\apksigner.bat" sign --key $pk8 --cert $pem --v1-signing-enabled true --v2-signing-enabled true --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$bt\apksigner.bat" verify --print-certs $signed | Select-String 'SHA-256|Verified|Signer'

$size = (Get-Item $signed).Length
$sha  = (Get-FileHash $signed -Algorithm SHA256).Hash.ToLower()
Write-Host "==> Signed APK: $signed" -ForegroundColor Green
Write-Host "==> Size: $size bytes"
Write-Host "==> SHA256: $sha"
Write-Host "==> Intermediate: $alignedDir , $unsignedDir"