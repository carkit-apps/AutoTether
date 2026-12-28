#requires -Version 5.1
<#
.SYNOPSIS
  Screenshots of the car app on an emulator with a car's screen (default 2560 x 1600 at 160 dpi, as the Geely EX5's),
  light and dark, into docs\screenshots (car-*.png). Its own emulator port and adb server (5680 and 5161); an emulator
  already running on that port is used as it is (so a look can be had again quickly), otherwise one is made and, unless
  -Keep, deleted at the end.

      .\tests\screens.ps1                          the docs screenshots
      .\tests\screens.ps1 -Keep                    and leave the emulator running
      .\tests\screens.ps1 -Out D:\Temp\x -Width 1920 -Height 1080 -Density 160

  States: off (the first run); on and set up (wireless and wired ticked, automatic); the choices for the cable
  (scrolled to step 3, the car's hotspot chosen); pairing (step 1 open,
  six digits typed); the "Forget the pairing?" dialog. Nothing runs as root.
#>
param(
    [string]$Apk,
    [string]$SdkRoot = 'D:\Android\sdk-extra',
    [string]$Image = 'system-images\android-30\google_apis\x86_64',
    [int]$Width = 2560, [int]$Height = 1600, [int]$Density = 160,
    [int]$EmuPort = 5680,
    [int]$AdbPort = 5161,
    [string]$Out,
    [switch]$Keep
)
$ErrorActionPreference = 'Stop'
$here = Split-Path $PSScriptRoot -Parent
$gradle = Get-Content -Raw (Join-Path $here 'android\app\build.gradle')
$Pkg = [regex]::Match($gradle, "appPackage\s*=\s*'([^']+)'").Groups[1].Value
$version = [regex]::Match($gradle, "appVersionName\s*=\s*'([^']+)'").Groups[1].Value
if (-not $Apk) { $Apk = Join-Path $here "dist\autotether-car-$version.apk" }
if (-not $Out) { $Out = Join-Path (Split-Path $here -Parent) 'docs\screenshots' }
New-Item -ItemType Directory -Force $Out | Out-Null
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
$serial = "emulator-$EmuPort"
$env:ANDROID_ADB_SERVER_PORT = "$AdbPort"; $env:ADB_MDNS_AUTO_CONNECT = '0'
function Adb { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & $adb -s $serial @args 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
function Set-App([string]$Extras) {      # (through stdin: quotes such as "" reach the device as typed)
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { "am broadcast -n $Pkg/dev.autotether.car.DebugReceiver -a autotether.debug.SET $Extras" | & $adb -s $serial shell 2>&1 | Out-Null } finally { $ErrorActionPreference = $old }
    Start-Sleep 1 }
function Dump { for ($i = 0; $i -lt 4; $i++) { $d = Adb shell 'rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml'; if ($d -match '</hierarchy>') { return $d }; Start-Sleep 1 }; return $d }
function Tap([string]$Text, [switch]$Exact) {
    $m = [regex]::Match((Dump), 'text="' + [regex]::Escape($Text) + $(if ($Exact) { '"' } else { '[^"]*"' }) + '[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
    if (-not $m.Success) { throw "nothing on the screen says '$Text'" }
    Adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null
    Start-Sleep 2
}
function Shot([string]$Name) {
    Start-Sleep 2
    $file = Join-Path $Out "$Name.png"
    $p = Start-Process $adb -ArgumentList '-s', $serial, 'exec-out', 'screencap', '-p' -RedirectStandardOutput $file -NoNewWindow -PassThru -Wait
    Write-Host "  $file"
}
function Night([bool]$On) { Adb shell "cmd uimode night $(if ($On) { 'yes' } else { 'no' })" | Out-Null; Start-Sleep 3 }
function Front { Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3; for ($i = 0; $i -lt 3; $i++) { Adb shell "input swipe $([int]($Width*0.3)) $([int]($Height*0.08)) $([int]($Width*0.3)) $([int]($Height*0.8)) 150" | Out-Null } }      # from the header, no button: where the page cannot scroll, a swipe is a tap

$started = $null; $run = $null
$old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
if ((Adb get-state).Trim() -ne 'device') {
    $base = if (Test-Path 'D:\') { 'D:\Temp\autotether-car-screens' } else { Join-Path $env:TEMP 'autotether-car-screens' }
    $run = Join-Path $base ([guid]::NewGuid().ToString('N').Substring(0, 8))
    $avdHome = Join-Path $run 'avd'; $avd = 'autotether_car_screens'
    New-Item -ItemType Directory -Force "$avdHome\$avd.avd", "$run\tmp" | Out-Null
    $api = [regex]::Match($Image, 'android-(\d+)').Groups[1].Value
    @('avd.ini.encoding=UTF-8', "path=$avdHome\$avd.avd", "target=android-$api") | Set-Content -Encoding ascii "$avdHome\$avd.ini"
    @('avd.ini.encoding=UTF-8', 'abi.type=x86_64', 'hw.cpu.arch=x86_64', 'hw.cpu.ncore=2', 'hw.ramSize=2560', 'disk.dataPartition.size=2G',
      "hw.lcd.width=$Width", "hw.lcd.height=$Height", "hw.lcd.density=$Density", 'hw.keyboard=yes', "image.sysdir.1=$Image\", 'tag.id=google_apis', "target=android-$api") |
        Set-Content -Encoding ascii "$avdHome\$avd.avd\config.ini"
    $env:ANDROID_SDK_ROOT = $SdkRoot; $env:ANDROID_AVD_HOME = $avdHome; $env:ANDROID_TMP = "$run\tmp"
    $keepTemp = $env:TEMP, $env:TMP; $env:TEMP = "$run\tmp"; $env:TMP = "$run\tmp"
    $started = Start-Process (Join-Path $SdkRoot 'emulator\emulator.exe') -PassThru -WindowStyle Hidden `
        -ArgumentList "-avd $avd -no-window -no-audio -no-boot-anim -no-snapshot -port $EmuPort -gpu swiftshader_indirect"
    $env:TEMP, $env:TMP = $keepTemp
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ((Adb shell getprop sys.boot_completed).Trim() -ne '1') { if ($sw.Elapsed.TotalMinutes -gt 8) { throw 'the emulator did not come up' }; Start-Sleep 3 }
}
try {
    Write-Host "screen $(Adb shell wm size) / $(Adb shell wm density)"
    if ((Adb install -r $Apk) -notmatch 'Success') { throw "install failed: $Apk" }
    Adb shell "pm clear $Pkg" | Out-Null
    Adb shell 'settings put system screen_off_timeout 1800000' | Out-Null
    foreach ($night in $false, $true) {
        $tone = if ($night) { 'dark' } else { 'light' }
        Night $night
        Set-App '--ez on false --es code ""'
        Front
        Shot "car-first-run-$tone"
        Adb shell "appops set $Pkg ACTIVATE_VPN allow" | Out-Null
        Set-App '--ez on true --es kind vpn --ez wireless true --ez wired true --es cable auto --es code 0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0'
        Front
        Shot "car-$tone"
        Set-App '--es cable car'
        Front
        for ($i = 0; $i -lt 5; $i++) { Adb shell "input swipe $([int]($Width*0.467)) $([int]($Height*0.85)) $([int]($Width*0.467)) $([int]($Height*0.2)) 400" | Out-Null }
        Shot "car-cable-$tone"
        Set-App '--es cable auto'
        Set-App '--es code ""'
        Front
        try { Tap '6 digits' -Exact; Adb shell 'input text 482913' | Out-Null; Start-Sleep 1 } catch { Write-Host "  (typing the digits: $_)" }
        Shot "car-pairing-$tone"
        Set-App '--es code 0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0'
        Front
        try { Tap 'Paired with the phone'; Tap 'Forget the pairing'; Shot "car-forget-$tone"; Tap 'Cancel' } catch { Write-Host "  (the dialog: $_)" }
    }
    Night $false
    Adb shell 'input keyevent HOME' | Out-Null
} finally {
    if ($started -and -not $Keep) {
        Adb emu kill | Out-Null; Start-Sleep 3
        if (-not $started.HasExited) { Stop-Process -Id $started.Id -Force -ErrorAction SilentlyContinue }
        if ($run) { Remove-Item -Recurse -Force $run -ErrorAction SilentlyContinue }
    }
}
