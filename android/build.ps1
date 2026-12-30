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

$ndkBase = Join-Path $sdk "ndk"
$ndk = if (Test-Path $ndkBase) { Get-ChildItem $ndkBase -Directory | Sort-Object Name -Descending | Select-Object -First 1 } else { $null }
if (-not $ndk) { throw "Android NDK not found under $ndkBase" }
$ndkClang = Join-Path $ndk.FullName "toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android26-clang.cmd"
if (-not (Test-Path $ndkClang)) { throw "NDK clang not found: $ndkClang" }
$nativeSrc = Join-Path $root "..\native\aaudio_player.c"
if (-not (Test-Path $nativeSrc)) { throw "Native source not found: $nativeSrc" }
$nativeOutDir = Join-Path $out "lib\arm64-v8a"
New-Item -ItemType Directory -Path $nativeOutDir | Out-Null
Write-Host "[1/7] native (AAudio)"
& $ndkClang -O2 -fPIC -shared -Wall $nativeSrc -o (Join-Path $nativeOutDir "libaudiolink_audio.so") -laaudio -llog
if ($LASTEXITCODE -ne 0) { throw "native compile failed" }

Write-Host "[2/7] javac"
$sources = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d (Join-Path $out "classes") $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/7] d8"
$classes = Get-ChildItem (Join-Path $out "classes") -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --release --lib $androidJar --min-api 26 --output (Join-Path $out "dex") $classes
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/7] aapt2 link"
$resZip = Join-Path $out "res.zip"
& $aapt2 compile --dir (Join-Path $root "res") -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& $aapt2 link -o (Join-Path $out "base.apk") -I $androidJar --manifest (Join-Path $root "AndroidManifest.xml") -R $resZip --min-sdk-version 26 --target-sdk-version 34
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[5/7] add classes.dex + native lib"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apk = Join-Path $out "base.apk"
$zip = [System.IO.Compression.ZipFile]::Open($apk, "Update")
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$es = $entry.Open()
$fs = [System.IO.File]::OpenRead((Join-Path $out "dex\classes.dex"))
$fs.CopyTo($es)
$fs.Dispose()
$es.Dispose()
$libEntry = $zip.CreateEntry("lib/arm64-v8a/libaudiolink_audio.so", [System.IO.Compression.CompressionLevel]::Optimal)
$les = $libEntry.Open()
$lfs = [System.IO.File]::OpenRead((Join-Path $nativeOutDir "libaudiolink_audio.so"))
$lfs.CopyTo($les)
$lfs.Dispose()
$les.Dispose()
$zip.Dispose()

Write-Host "[6/7] zipalign"
& $zipalign -f 4 $apk (Join-Path $out "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[7/7] sign"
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
