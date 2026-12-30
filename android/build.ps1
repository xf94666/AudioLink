# AudioLink Android build (SDK toolchain only, no third-party deps)
# Usage: pwsh -File build.ps1

$ErrorActionPreference = "Stop"

$root = $PSScriptRoot
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$buildTools = Join-Path $sdk "build-tools\35.0.0"
$androidJar = Join-Path $sdk "platforms\android-35\android.jar"

if (-not (Test-Path $androidJar)) { throw "android.jar not found: $androidJar" }
if (-not $env:JAVA_HOME) { throw "JAVA_HOME is not set (need JDK 17)" }

$aapt2 = Join-Path $buildTools "aapt2.exe"
$d8 = Join-Path $buildTools "d8.bat"
$zipalign = Join-Path $buildTools "zipalign.exe"
$apksigner = Join-Path $buildTools "apksigner.bat"
$keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"

$out = Join-Path $root "build"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Path (Join-Path $out "classes") | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out "dex") | Out-Null

Write-Host "[1/6] javac"
$sources = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d (Join-Path $out "classes") $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[2/6] d8"
$classes = Get-ChildItem (Join-Path $out "classes") -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --release --lib $androidJar --min-api 26 --output (Join-Path $out "dex") $classes
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[3/6] aapt2 link"
$resZip = Join-Path $out "res.zip"
& $aapt2 compile --dir (Join-Path $root "res") -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& $aapt2 link -o (Join-Path $out "base.apk") -I $androidJar --manifest (Join-Path $root "AndroidManifest.xml") -R $resZip --min-sdk-version 26 --target-sdk-version 34
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[4/6] add classes.dex"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apk = Join-Path $out "base.apk"
$zip = [System.IO.Compression.ZipFile]::Open($apk, "Update")
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$es = $entry.Open()
$fs = [System.IO.File]::OpenRead((Join-Path $out "dex\classes.dex"))
$fs.CopyTo($es)
$fs.Dispose()
$es.Dispose()
$zip.Dispose()

Write-Host "[5/6] zipalign"
& $zipalign -f 4 $apk (Join-Path $out "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] sign"
$ks = Join-Path $root "debug.keystore"
if (-not (Test-Path $ks)) {
    & $keytool -genkeypair -keystore $ks -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" | Out-Null
}
$final = Join-Path $root "audiolink.apk"
& $apksigner sign --ks $ks --ks-pass pass:android --key-pass pass:android --out $final (Join-Path $out "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$kb = [math]::Round((Get-Item $final).Length / 1KB, 1)
Write-Host ""
Write-Host "OK: $final ($kb KB)"
