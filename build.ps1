#requires -Version 5.1
<#
.SYNOPSIS
  Runs the desk tests, then builds dist\autotether-phone-<version>.apk with the Android SDK's own tools (no Gradle,
  nothing downloaded): aapt2, javac, d8, zipalign, apksigner. Signed with AutoTether's own key in keystore\.

      .\build.ps1             desk tests, then the APK
      .\build.ps1 -NoTests    the APK only
#>
param(
    [string]$Version = '1.7.0',
    [int]$VersionCode = 10,
    [switch]$NoTests,
    [string]$Java,                     # a JDK folder (17 or later); default: "java" in car\local.json, then JAVA_HOME
    [string]$Sdk = (Join-Path $env:LOCALAPPDATA 'Android\Sdk'),
    [string]$KeyDir                    # the folder with autotether.p12 and password.txt
)
$ErrorActionPreference = 'Stop'
# The key files: -KeyDir; else what "secretsTool" gives (a program that writes them into a temporary folder, removed
# again at the end); else keystore\.
if (-not $KeyDir) {
    $KeyDir = Join-Path $PSScriptRoot 'keystore'
    $file = Join-Path $PSScriptRoot 'local.json'
    $secretsTool = if (Test-Path -LiteralPath $file) { (Get-Content -LiteralPath $file -Raw | ConvertFrom-Json).secretsTool }
    if ($secretsTool -and -not [IO.Path]::IsPathRooted($secretsTool)) { $secretsTool = Join-Path $PSScriptRoot $secretsTool }
    if ($secretsTool) {
        $keys = & py -3 $secretsTool folder autotether | Select-Object -Last 1
        if ($LASTEXITCODE -ne 0 -or -not $keys) { throw "$secretsTool gave no key files." }
        try { & $PSCommandPath @PSBoundParameters -KeyDir $keys; $ok = $? } finally { & py -3 $secretsTool done $keys }
        if (-not $ok) { exit 1 }
        return
    }
}
$root = $PSScriptRoot
$Platform = 'android-36'   # compile and target SDK 36 (Android 16); minimum 33 (Android 13)
if (-not $Java) {
    foreach ($f in 'car\local.json') {
        $p = Join-Path $root $f
        if (Test-Path $p) { $Java = (Get-Content -Raw $p | ConvertFrom-Json).java; if ($Java) { break } }
    }
    if (-not $Java) { $Java = $env:JAVA_HOME }
}
if (-not $Java -or -not (Test-Path (Join-Path $Java 'bin\javac.exe'))) { throw 'No JDK found: pass -Java <folder with bin\javac.exe>.' }
$bt = Get-ChildItem -LiteralPath (Join-Path $Sdk 'build-tools') -Directory |
    Where-Object { (Test-Path (Join-Path $_.FullName 'aapt2.exe')) -and (Test-Path (Join-Path $_.FullName 'd8.bat')) -and (Test-Path (Join-Path $_.FullName 'apksigner.bat')) } |
    Sort-Object { [version]($_.Name -replace '[^\d.].*$', '') } | Select-Object -Last 1
if (-not $bt) { throw "No build-tools with aapt2, d8 and apksigner in $Sdk" }
$jar = Join-Path $Sdk "platforms\$Platform\android.jar"
if (-not (Test-Path $jar)) { throw "$jar is missing" }
$ks = Join-Path $KeyDir 'autotether.p12'; $pwFile = Join-Path $KeyDir 'password.txt'
if (-not (Test-Path $ks) -or -not (Test-Path $pwFile)) { throw "The signing key is expected in $KeyDir (autotether.p12, password.txt)." }

function Invoke-Tool([string]$Exe, [string[]]$Arguments) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $out = & $Exe @Arguments 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    if ($LASTEXITCODE -ne 0) { throw "$([IO.Path]::GetFileName($Exe)) failed ($LASTEXITCODE):`n$($out -join "`n")" }
    return $out
}

# (not next to the sources: a folder that is synced, by Dropbox for one, has files in use while they should go)
$build = Join-Path ([IO.Path]::GetTempPath()) 'autotether-phone-build'; $dist = Join-Path $root 'dist'
Remove-Item -LiteralPath $build -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$build\classes", "$build\dex", "$build\gen", "$build\desk", $dist | Out-Null
$env:JAVA_HOME = $Java; $env:PATH = "$Java\bin;$env:PATH"
$src = Join-Path $root 'app\src\dev\autotether\phone'

if (-not $NoTests) {
    # the proxy core is plain Java: compiled and tested on the laptop's JVM
    $core = @('Codes.java', 'Pake.java', 'Auth.java', 'ProxyServer.java', 'Wired.java', 'Msg.java', 'Chan.java', 'Words.java', 'Plan.java', 'CarBook.java') | ForEach-Object { Join-Path $src $_ }
    # ... and the car app's half of the cable session, tested against the phone's
    $core += @('Msg.java', 'Chan.java', 'Words.java', 'Pake.java', 'CarSide.java', 'Contract.java', 'Json.java') | ForEach-Object { Join-Path $root "car\android\app\src\main\java\dev\autotether\car\$_" }
    Invoke-Tool (Join-Path $Java 'bin\javac.exe') (@('-encoding', 'UTF-8', '-d', "$build\desk") + $core + (Join-Path $root 'tests\desk\DeskTests.java'), (Join-Path $root 'tests\desk\CableTests.java')) | Out-Null
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & (Join-Path $Java 'bin\java.exe') -cp "$build\desk" dev.autotether.phone.DeskTests 2>&1 | ForEach-Object { "$_" }
    $code = $LASTEXITCODE; $ErrorActionPreference = $old
    $out | Where-Object { $_ -match '^FAIL' } | Write-Host
    Write-Host ($out | Select-Object -Last 1)
    if ($code -ne 0) { throw 'The desk tests did not pass.' }
}

Write-Host "AutoTether $Version ($VersionCode): build-tools $($bt.Name), $Platform, JDK $Java"
$aapt2 = Join-Path $bt.FullName 'aapt2.exe'
Invoke-Tool $aapt2 @('compile', '--dir', (Join-Path $root 'app\res'), '-o', "$build\res.zip") | Out-Null
Invoke-Tool $aapt2 @('link', '-o', "$build\base.apk", '-I', $jar, '--manifest', (Join-Path $root 'app\AndroidManifest.xml'),
    '--java', "$build\gen", '--min-sdk-version', '33', '--target-sdk-version', '36', '--version-code', "$VersionCode", '--version-name', $Version, "$build\res.zip") | Out-Null

$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'app\src'), "$build\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$stubs = Join-Path $bt.FullName 'core-lambda-stubs.jar'
Invoke-Tool (Join-Path $Java 'bin\javac.exe') (@('-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options', '-nowarn', '-bootclasspath', "$stubs;$jar", '-d', "$build\classes") + $sources) | Out-Null
# (as one jar: the class files by name are too many for a command line)
Invoke-Tool (Join-Path $Java 'bin\jar.exe') @('--create', '--file', "$build\classes.jar", '-C', "$build\classes", '.') | Out-Null
Invoke-Tool (Join-Path $bt.FullName 'd8.bat') @('--release', '--min-api', '33', '--lib', $jar, '--output', "$build\dex", "$build\classes.jar") | Out-Null

Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open("$build\base.apk", 'Update')
try { [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", 'classes.dex', 'Optimal') | Out-Null } finally { $zip.Dispose() }

$out = Join-Path $dist "autotether-phone-$Version.apk"
Invoke-Tool (Join-Path $bt.FullName 'zipalign.exe') @('-f', '-p', '4', "$build\base.apk", "$build\aligned.apk") | Out-Null
Invoke-Tool (Join-Path $bt.FullName 'apksigner.bat') @('sign', '--ks', $ks, '--ks-key-alias', 'autotether', '--ks-pass', "file:$pwFile",
    '--out', $out, "$build\aligned.apk") | Out-Null
Remove-Item -LiteralPath "$out.idsig" -Force -ErrorAction SilentlyContinue
$badging = (Invoke-Tool $aapt2 @('dump', 'badging', $out)) -join "`n"
if ($badging -notmatch "package: name='dev\.autotether\.phone' versionCode='$VersionCode' versionName='$([regex]::Escape($Version))'") { throw "The built APK does not say what was asked:`n$badging" }
$cert = (Invoke-Tool (Join-Path $bt.FullName 'apksigner.bat') @('verify', '--print-certs', $out)) -join "`n"
if ($cert -notmatch 'certificate SHA-256 digest: ([0-9a-f]{64})') { throw "apksigner does not verify $out" }
$signer = $Matches[1]
Remove-Item -LiteralPath $build -Recurse -Force
Write-Host ("built  {0}`n  {1:N0} bytes, sha256 {2}`n  signed by {3} (autotether.p12)" -f $out, (Get-Item $out).Length,
    (Get-FileHash -Algorithm SHA256 $out).Hash.ToLower(), $signer)
