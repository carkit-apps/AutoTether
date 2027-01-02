#requires -Version 5.1
<#
.SYNOPSIS
  Tries AutoTether on a throwaway Android 16 emulator, with its own emulator port and its own adb server
  (defaults 5640 and 5137, clear of the ports other work uses). Created here, deleted at the end (-Keep keeps it, and the next run uses it; part base wants a new one).

      .\tests\emulator.ps1 -Part base      (pairing, wireless Android Auto, the proxy; about 10 minutes)
      .\tests\emulator.ps1 -Part cars      (one phone, two cars)
      .\tests\emulator.ps1 -Part cable     (Android Auto on the cable: the agreement with the car, every way)
      .\tests\emulator.ps1 -Part switch    (the optional hotspot switch)
      .\tests\emulator.ps1 -Part life      (off, update, restart, uninstall)
      .\tests\emulator.ps1                 (all on one emulator)

  How the car is played:
   - the car's Bluetooth: a companion-device association made with `cmd companiondevice associate`, and
     `simulate-device-event <id> 2/3` for connected / disconnected;
   - the car's Wi-Fi: the emulator's own Wi-Fi (AndroidWifi), made to fail Android's internet check (the
     check's addresses point nowhere), so mobile data stays the default network, as in the car;
   - the car itself: the laptop. The emulator sees the laptop as 10.0.2.2, which is also the Wi-Fi's gateway,
     so the proxy takes it for the car. A forwarded port (laptop 29180) and a DNAT rule inside the emulator
     bring the laptop's connections to the phone's Wi-Fi address; the car's announce port is the laptop's
     UDP 29081.
   - the Bluetooth channel: a TCP connection to tests\CarStandIn.java on this laptop (the car app's own Chan and CarSide,
     its Wi-Fi pretended), told what to do line by line. During the cable parts the emulator's Wi-Fi is off, but for
     the ways that need it: opening a hotspot on an emulator takes its Wi-Fi, and with it that TCP connection.
   - wired Android Auto: USB accessory mode is Android's USB_STATE broadcast, sent as root; for the phone's ordinary
     hotspot the Hotspot tile is put into Quick Settings (`cmd statusbar set-tiles`) and the accessibility service is
     allowed with `settings put secure enabled_accessibility_services`, as the user would in Settings.
#>
param(
    [string]$Apk,
    [string]$SdkRoot = 'D:\Android\sdk-extra',
    [string]$Api = '36.1',          # Android 16 QPR2: the first with public API for naming a local-only hotspot
    [int]$EmuPort = 5640,
    [int]$AdbPort = 5137,
    [int]$ChannelPort = 29190,       # the stand-in for Bluetooth, on this laptop
    [int]$FwdPort = 29180,           # the laptop's port that leads to the phone's proxy (base: only the default)
    [string]$OldApk,                # part cars: an earlier version, to try the update from it
    [ValidateSet('all', 'base', 'cars', 'cable', 'switch', 'life')][string]$Part = 'all',
    [string]$Shots,                 # a folder: the first run (light, dark) and the pairing dialog saved there as phone-*.png
    [long]$Cores = 0,                # processor cores for the emulator (an affinity mask, such as 0x0C00); 0: all
    [switch]$Keep
)
$env:ANDROID_EMULATOR_FEATURES = '-WiFiPacketStream'      # each emulator its own Wi-Fi: the shared one drops out (NOTES.md)
$ErrorActionPreference = 'Stop'
$Image = "system-images\android-$Api\google_apis\x86_64"
$Pkg = 'dev.autotether.phone'
$here = Split-Path $PSScriptRoot -Parent
if (-not $Apk) { $Apk = (Get-ChildItem -LiteralPath (Join-Path $here 'dist') -Filter 'autotether-phone-*.apk' | Sort-Object LastWriteTime | Select-Object -Last 1).FullName }
$mainSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
if (-not (Test-Path (Join-Path $SdkRoot $Image))) { throw "No $Image in $SdkRoot" }
$emulator = Join-Path $SdkRoot 'emulator\emulator.exe'
$adb = Join-Path $mainSdk 'platform-tools\adb.exe'

$base = if (Test-Path 'D:\') { 'D:\Temp\autotether-emu' } else { Join-Path $env:TEMP 'autotether-emu' }
$run = Join-Path $base ([guid]::NewGuid().ToString('N').Substring(0, 8))
$avdHome = Join-Path $run 'avd'; $avd = 'autotether_api36'
New-Item -ItemType Directory -Force "$avdHome\$avd.avd", "$run\tmp" | Out-Null
@('avd.ini.encoding=UTF-8', "path=$avdHome\$avd.avd", "target=android-$Api") | Set-Content -Encoding ascii "$avdHome\$avd.ini"
@('avd.ini.encoding=UTF-8', 'abi.type=x86_64', 'hw.cpu.arch=x86_64', 'hw.cpu.ncore=2', 'hw.ramSize=2560', 'disk.dataPartition.size=4G',
  'hw.lcd.width=1080', 'hw.lcd.height=2400', 'hw.lcd.density=420', "image.sysdir.1=$Image\", 'tag.id=google_apis', "target=android-$Api") |
    Set-Content -Encoding ascii "$avdHome\$avd.avd\config.ini"

$serial = "emulator-$EmuPort"
$env:ANDROID_ADB_SERVER_PORT = "$AdbPort"; $env:ADB_MDNS_AUTO_CONNECT = '0'
$ownServer = -not (Get-NetTCPConnection -LocalPort $AdbPort -State Listen -ErrorAction SilentlyContinue)      # one already there is used, and left running
$env:ANDROID_SDK_ROOT = $SdkRoot; $env:ANDROID_AVD_HOME = $avdHome; $env:ANDROID_TMP = "$run\tmp"

$failed = 0
function Check([string]$Name, [bool]$Ok, [string]$Detail = '') {
    if (-not $Ok) { $script:failed++ }
    Write-Host ("{0}  {1}{2}" -f $(if ($Ok) { 'PASS' } else { 'FAIL' }), $Name, $(if ($Detail -and -not $Ok) { "`n      $($Detail -replace "`n", "`n      ")" } else { '' }))
}
function Adb { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & $adb -s $serial @args 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
function Sh([string]$Command) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = $Command | & $adb -s $serial shell 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
function Wait-Boot { $sw = [Diagnostics.Stopwatch]::StartNew()
    while ((Adb shell getprop sys.boot_completed).Trim() -ne '1') { if ($sw.Elapsed.TotalMinutes -gt 8) { throw 'the emulator did not come up' }; Start-Sleep 3 } }
function Invoke-CurlExe([string[]]$A) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $A = @($A | ForEach-Object { $_ -replace '127\.0\.0\.1:29180', "127.0.0.1:$FwdPort" })
    try { $o = & curl.exe -s -m 40 @A 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }; return ($o -join "`n") }
function Dump { Adb shell 'uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml' }
function Tap([string]$Text, [switch]$Exact) {      # scrolls the screen (down, then back up) until the text is in view
    $pattern = 'text="' + [regex]::Escape($Text) + $(if ($Exact) { '"' } else { '[^"]*"' }) + '[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $m = [regex]::Match((Dump), $pattern)
    for ($i = 0; -not $m.Success -and $i -lt 16; $i++) {     # as far as Screen goes: with "Advanced" open the page is long
        if ($i -lt 8) { Adb shell 'input swipe 540 1700 540 900 300' | Out-Null } else { Adb shell 'input swipe 540 700 540 1900 300' | Out-Null }
        Start-Sleep 1
        $m = [regex]::Match((Dump), $pattern)
    }
    if (-not $m.Success) { throw "nothing on the screen says '$Text'" }
    Adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null
    Start-Sleep 1
}
function Screen {      # every text on the screen, scrolled through top to bottom (views that are gone are not there)
    for ($i = 0; $i -lt 4; $i++) { Adb shell 'input swipe 540 700 540 2000 200' | Out-Null }
    Start-Sleep 1
    $all = ''
    for ($i = 0; $i -lt 7; $i++) { $all += (Dump); Adb shell 'input swipe 540 1900 540 800 300' | Out-Null; Start-Sleep 1 }
    for ($i = 0; $i -lt 4; $i++) { Adb shell 'input swipe 540 700 540 2000 200' | Out-Null }
    return (([regex]::Matches($all, 'text=(?:"([^"]+)"|''([^'']+)'')') | ForEach-Object { [Net.WebUtility]::HtmlDecode($_.Groups[1].Value + $_.Groups[2].Value) } | Select-Object -Unique) -join "`n")
}
function Shows([string]$All, [string[]]$Texts) { foreach ($t in $Texts) { if ($All -notmatch ('(?m)^' + [regex]::Escape($t))) { return $false } }; return $true }
function Hides([string]$All, [string[]]$Texts) { foreach ($t in $Texts) { if ($All -match ('(?m)^' + [regex]::Escape($t))) { return $false } }; return $true }
function Hmac([string]$Key, [string]$Msg) { $h = New-Object Security.Cryptography.HMACSHA256 (, [Text.Encoding]::ASCII.GetBytes($Key))
    (($h.ComputeHash([Text.Encoding]::UTF8.GetBytes($Msg)) | ForEach-Object { $_.ToString('x2') }) -join '') }
function Services { return @([regex]::Matches((Adb shell "dumpsys activity services $Pkg"), "ServiceRecord\{\S+ u0 $([regex]::Escape($Pkg))/\.(\w+)") | ForEach-Object { $_.Groups[1].Value }) }
function Footprint {
    $uid = [regex]::Match((Adb shell "cmd package list packages -U $Pkg"), 'uid:(\d+)').Groups[1].Value
    return [pscustomobject]@{
        processes = [int](Sh "ps -A | grep -c $Pkg").Trim()
        services  = (Services).Count
        callbacks = [int](Sh "dumpsys connectivity | grep -c 'uid/$uid'").Trim()
        alarms    = [int](Sh "dumpsys alarm | grep -c $Pkg").Trim()
        jobs      = [int](Sh "dumpsys jobscheduler | grep -c 'JOB #.*$Pkg'").Trim()
        receivers = [int](Sh "dumpsys activity broadcasts | sed -n '/Registered Receivers/,/Receiver Resolver Table/p' | grep -c $Pkg").Trim()
        wakelocks = [int](Sh "dumpsys power | sed -n '/^Wake Locks: size/,/^Suspend Blockers/p' | grep -c -i autotether").Trim()
    }
}
function Zero($f) { return ($f.processes + $f.services + $f.callbacks + $f.alarms + $f.jobs + $f.receivers + $f.wakelocks) -eq 0 }
$CaptiveOff = 'settings put global captive_portal_http_url http://192.0.2.1/generate_204; settings put global captive_portal_https_url https://192.0.2.1/generate_204; settings put global captive_portal_fallback_url http://192.0.2.1/gen_204; settings put global captive_portal_other_fallback_urls http://192.0.2.1/x'
$CaptiveOn = 'settings delete global captive_portal_http_url; settings delete global captive_portal_https_url; settings delete global captive_portal_fallback_url; settings delete global captive_portal_other_fallback_urls'
function Car-Wifi {   # mobile data validated, then the Wi-Fi made to fail the internet check
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ((Sh "dumpsys connectivity | grep -E '^  NetworkAgentInfo' | grep MOBILE | grep -c '&VALIDATED'").Trim() -ne '1') {
        if ($sw.Elapsed.TotalMinutes -gt 8) { throw 'mobile data never validated' }; Start-Sleep 3 }
    Sh "$CaptiveOff; cmd wifi set-wifi-enabled disabled; sleep 3; cmd wifi set-wifi-enabled enabled; sleep 4; cmd wifi status | grep -q 'connected to' || cmd wifi connect-network AndroidWifi open; sleep 21" | Out-Null      # (a kept emulator can have forgotten it, or keep off it as it has no internet)
}
function Nets { return Sh "dumpsys connectivity | grep -E '^  NetworkAgentInfo'" }
function NetId([string]$Kind) { return [regex]::Match((Nets), "network\{(\d+)\}[^\n]*ni\{$Kind").Groups[1].Value }
function Bt([int]$Event) { Adb shell "cmd companiondevice simulate-device-event $script:assoc $Event" | Out-Null }
function WifiIp { return [regex]::Match((Sh 'ip -4 addr show wlan0'), 'inet (\d+\.\d+\.\d+\.\d+)/').Groups[1].Value }      # (10.0.2.16 most runs, not all)
function Set-Sharing([bool]$On) {    # the master switch, at the top of the screen: scrolled to, tapped, read back from the prefs
    $want = 'name="enabled" value="' + $(if ($On) { 'true' } else { 'false' }) + '"'
    for ($try = 0; $try -lt 3; $try++) {
        if ((Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -match $want) { return $true }
        for ($i = 0; $i -lt 4; $i++) { Adb shell 'input swipe 540 700 540 1900 200' | Out-Null }
        Start-Sleep 2
        Tap 'Share internet with the car'; Start-Sleep 2
    }
    return ((Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -match $want)
}
function Shot([string]$Name) { if (-not $Shots) { return }
    New-Item -ItemType Directory -Force $Shots | Out-Null
    Adb shell 'screencap -p /sdcard/shot.png' | Out-Null; Adb pull /sdcard/shot.png (Join-Path $Shots "$Name.png") | Out-Null; Adb shell 'rm /sdcard/shot.png' | Out-Null }
function Proxy-Up { $w = WifiIp; Adb shell "iptables -t nat -C PREROUTING -p tcp -d 10.0.2.15 --dport 29080 -j DNAT --to-destination ${w}:29080 2>/dev/null || iptables -t nat -I PREROUTING -p tcp -d 10.0.2.15 --dport 29080 -j DNAT --to-destination ${w}:29080" | Out-Null
    Adb emu redir add "tcp:${FwdPort}:29080" | Out-Null }

Write-Host "AutoTether emulator check, $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
# the car's side of the pairing (tests\PairCar.java, with the app's own Pake), compiled once
$java = (Get-Content -Raw (Join-Path $here 'car\local.json') | ConvertFrom-Json).java
New-Item -ItemType Directory -Force "$run\classes" | Out-Null
$src = @('Pake', 'Codes', 'Auth', 'Msg', 'Chan', 'Words' | ForEach-Object { Join-Path $here "app\src\dev\autotether\phone\$_.java" }) +
    @('Pake', 'Msg', 'Chan', 'Words', 'CarSide', 'Contract', 'Json' | ForEach-Object { Join-Path $here "car\android\app\src\main\java\dev\autotether\car\$_.java" }) +
    @('PairCar', 'CarStandIn' | ForEach-Object { Join-Path $here "tests\$_.java" })
$old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
& (Join-Path $java 'bin\javac.exe') -encoding UTF-8 -d "$run\classes" $src 2>&1 | ForEach-Object { "$_" } | Out-Host
$ErrorActionPreference = $old
if ($LASTEXITCODE) { throw 'javac failed (PairCar, CarStandIn)' }
function Pair-Car([string]$Digits) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & (Join-Path $java 'bin\java.exe') -cp "$run\classes" dev.autotether.phone.PairCar "127.0.0.1:$FwdPort" $Digits 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
# the car on the cable: tests\CarStandIn.java, told what to do on its standard input
$script:car = $null
function Car-Start([string]$Key) {
    Car-Stop
    $script:carLog = "$run\car-$([guid]::NewGuid().ToString('N').Substring(0, 6)).log"
    $i = New-Object Diagnostics.ProcessStartInfo (Join-Path $java 'bin\java.exe'), "-cp `"$run\classes`" dev.autotether.phone.CarStandIn $ChannelPort $Key `"$script:carLog`""
    $i.UseShellExecute = $false; $i.RedirectStandardInput = $true; $i.CreateNoWindow = $true
    $script:car = [Diagnostics.Process]::Start($i); Start-Sleep 1 }
function Car-Stop { if ($script:car -and -not $script:car.HasExited) { $script:car.StandardInput.Close(); if (-not $script:car.WaitForExit(3000)) { $script:car.Kill() } }; $script:car = $null }
function Car-Do([string]$Line) { $script:car.StandardInput.WriteLine($Line); $script:car.StandardInput.Flush() }
function Car-Log { $f = New-Object IO.FileStream $script:carLog, 'Open', 'Read', 'ReadWrite'; $t = New-Object IO.StreamReader $f; try { $t.ReadToEnd() } finally { $t.Close() } }
function Ask([string]$What) { return [regex]::Match((Adb shell "am broadcast -n $Pkg/.DebugReceiver -a autotether.debug.$What"), 'data="(.*)"').Groups[1].Value }
function Wait-State([string]$Pattern, [int]$Secs = 25) {      # the phone's own word on the session (DebugReceiver)
    $sw = [Diagnostics.Stopwatch]::StartNew(); $script:state = ''
    while ($sw.Elapsed.TotalSeconds -lt $Secs) { $script:state = Ask 'STATUS'; if ($script:state -match $Pattern) { $script:took = [int]$sw.Elapsed.TotalSeconds; return $true }; Start-Sleep -Milliseconds 500 }
    return $false }
function Why { return "$script:state`n--- the car:`n$(Car-Log)`n--- the phone:`n$(Sh 'logcat -d -s AutoTether')" }
$prefs = "/data/data/$Pkg/shared_prefs/autotether.xml"
function Set-Prefs([string]$Sed) {      # with the app stopped: it would write its own values back
    Sh "am force-stop $Pkg; sed -i $Sed $prefs; chown `$(stat -c %u:%g /data/data/$Pkg) $prefs; chmod 660 $prefs; restorecon $prefs" | Out-Null }
$Plug = 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true'
$Unplug = 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false'
$TestKey = 'ab' * 32
function Read-Assoc {
    # one line each: "3 | package | address" up to Android 16, "Association{mId=3, ... mPackageName='package', ..." from 17
    $script:assoc = [regex]::Match((Adb shell 'cmd companiondevice list 0'), "(?m)(?:^\s*|\b)(\d+) \| $([regex]::Escape($Pkg))|mId=(\d+),[^\r\n]*mPackageName='$([regex]::Escape($Pkg))'").Groups | Select-Object -Skip 1 | Where-Object Success | ForEach-Object Value
    if (-not $script:assoc) { throw 'no association with the car: has the output of "cmd companiondevice list" changed?' } }
function New-Assoc {
    Adb shell "cmd companiondevice disassociate 0 $Pkg 02:00:00:00:00:44" | Out-Null; Start-Sleep 2
    Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:44" | Out-Null
    Read-Assoc
    # the app asks Android to be told about the car when it is next opened
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null
    for ($i = 0; $i -lt 30 -and (Sh 'logcat -d -s AutoTether') -notmatch "using association $script:assoc"; $i++) { Start-Sleep 1 }
    Start-Sleep 2; Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1 }
function Wifi-Off { Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 4 }
function Forget-Wifi { foreach ($id in [regex]::Matches((Adb shell 'cmd wifi list-networks'), '(?m)^\s*(\d+)\s+AndroidWifi') | ForEach-Object { $_.Groups[1].Value }) { Adb shell "cmd wifi forget-network $id" | Out-Null } }
Write-Host "apk  $Apk  sha256 $((Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash.ToLower())"
$old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
$emu = $null
if ((Adb get-state).Trim() -eq 'device') { Write-Host "(the emulator already running on port $EmuPort, kept from before)"; Adb uninstall $Pkg | Out-Null; $Keep = $true } else {
$keepTemp = $env:TEMP, $env:TMP; $env:TEMP = "$run\tmp"; $env:TMP = "$run\tmp"
$emu = Start-Process $emulator -PassThru -WindowStyle Hidden -ArgumentList "-avd $avd -no-window -no-audio -no-boot-anim -no-snapshot -port $EmuPort -gpu swiftshader_indirect"
$env:TEMP, $env:TMP = $keepTemp
if ($Cores) { $emu.ProcessorAffinity = [IntPtr]$Cores      # and its qemu, which it starts a moment later
    for ($i = 0; $i -lt 40; $i++) { Start-Sleep 1
        $q = @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($emu.Id)" | Where-Object Name -like 'qemu*')
        if ($q) { $q | ForEach-Object { (Get-Process -Id $_.ProcessId).ProcessorAffinity = [IntPtr]$Cores }; break } } }
}
try {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
    Wait-Boot; Adb root | Out-Null; Start-Sleep 3; Adb wait-for-device | Out-Null; Wait-Boot
    Write-Host "device  Android $((Adb shell getprop ro.build.version.release).Trim())"
    Adb shell 'settings put global hide_error_dialogs 1; am force-stop com.android.settings; am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS' | Out-Null      # (a slow test machine: no "isn't responding" over the app)
    Car-Wifi
    $wifi = NetId 'WIFI'; $mobile = NetId 'MOBILE'
    Check "setup: the Wi-Fi has no validated internet and mobile data is the default (wifi $wifi, mobile $mobile)" `
        ($wifi -ne '' -and (Nets) -notmatch "network\{$wifi\}[^\n]*&VALIDATED" -and (Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile")

    # ---- install, the car (association), the pairing opened on the screen (6 digits; the car types them later)
    Check 'install' ((Adb install -r $Apk) -match 'Success')
    Adb shell "pm grant $Pkg android.permission.POST_NOTIFICATIONS" | Out-Null
    Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:44" | Out-Null
    Read-Assoc
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
  if ($Part -in 'all', 'base') {
    # ---- the screen at first run: the setup steps, and only what applies
    $all = Screen
    Check 'first run: the status card says to finish the setup, step 1 is the next one, the master switch is there' `
        (Shows $all @('Finish setup', '1 of 3 steps done', 'Share internet with the car', 'Pair with your car', 'Pair with AutoTether on the car: 6 digits', 'Pair with the car app')) $all
    Check 'first run: step 3 has wireless and wired, both ticked, and under wired whose hotspot is used: four choices, automatic first' `
        (Shows $all @('How does your car run Android Auto?', 'Wireless and wired', 'Tick one or both:', 'Wireless Android Auto', 'Wired Android Auto', 'Recommended', 'Automatic', 'A hotspot just for the car', "My phone's hotspot", "The car's hotspot", 'Try it now')) $all
    Check 'no "head unit" and no "AutoTether Car" anywhere on the phone''s screen' ($all -notmatch '(?i)head unit|AutoTether Car') $all
    Check 'first run: hidden until relevant: the hotspot switch and settings, the advanced details' `
        (Hides $all @('Allow the hotspot switch', 'Hotspot settings', 'Debug log (', 'Session')) $all
    if ($Shots) {
        Shot 'phone-first-run-light'
        Adb shell 'cmd uimode night yes' | Out-Null; Start-Sleep 3; Shot 'phone-first-run-dark'
        Adb shell 'cmd uimode night no' | Out-Null; Start-Sleep 3
    }
    Tap 'Pair with the car app'
    Start-Sleep 1; Shot 'phone-pairing-light'
    $d = Dump
    $digits = [regex]::Match($d, 'text="(\d{3} \d{3})"').Groups[1].Value -replace ' ', ''
    Check "pairing: the dialog shows 6 digits ($digits), the time and tries left, and why they are safe" `
        ($digits -match '^\d{6}$' -and $d -match '[45]:\d\d left' -and $d -match '3 tries left' -and $d -match 'Used once, for 5 minutes and 3 tries') $d
    # ---- pairing on a shared Wi-Fi (home Wi-Fi): the car is not connected, the screen is open: the phone answers
    #      pairing (only pairing) on its Wi-Fi address, reached from the laptop as the car would on the same Wi-Fi
    Proxy-Up
    $h = ''; for ($i = 0; $i -lt 10 -and $h -notmatch '"pairing":true'; $i++) { Start-Sleep 1; $h = Invoke-CurlExe @('-m', '5', 'http://127.0.0.1:29180/autotether/hello') }
    Check 'pairing open, car not connected: the phone answers the car''s search on its Wi-Fi (the home Wi-Fi case)' ($h -match '"pairing":true' -and $h -match '"proto":2') $h
    Check 'there only pairing: no proxy (403), no login (404), no SOCKS' ((Invoke-CurlExe @('-m', '5', '-x', 'http://127.0.0.1:29180', 'http://example.com/', '-o', 'NUL', '-w', '%{http_code}')) -eq '403' `
        -and (Invoke-CurlExe @('-m', '5', 'http://127.0.0.1:29180/autotether/login?cn=00&sn=00&mac=00', '-o', 'NUL', '-w', '%{http_code}')) -eq '404' `
        -and (Invoke-CurlExe @('-m', '5', '-x', 'socks5h://127.0.0.1:29180', 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -match '^000')
    $d = Dump
    Check 'the dialog says where the car finds the phone' ($d -match 'Ready: the car can find the phone at \d+\.\d+\.\d+\.\d+') $d
    Tap 'Close'
    $all = Screen
    Check 'pairing open: step 1 names the digits; it is not done until the car has typed them' `
        ((Shows $all @("Pairing open: type $($digits.Substring(0, 3)) $($digits.Substring(3)) on the car", '1 of 3 steps done. Next: pair with your car'))) $all
    Tap 'Advanced'
    $all = Screen
    Check 'Advanced opens on a tap: the debug log switch, the session, the log' (Shows $all @('Debug log (', 'Session', 'Log')) $all
    Tap 'Advanced'
    Check 'wireless ticked: the car''s Wi-Fi (learn, optional) shows' (Shows $all @('Learn the car')) $all
    Check 'the screen took the association and asked Android to watch for the car' ((Sh "logcat -d -s AutoTether") -match "watching for the car's Bluetooth")

    # ---- idle: nothing at all
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 6
    $f = Footprint
    Check "idle (screen closed, car away): no process, service, network callback, alarm, job, receiver or wake lock" (Zero $f) ($f | Out-String)
    Check 'screen closed: the phone no longer answers pairing on its Wi-Fi' ((Invoke-CurlExe @('-m', '5', 'http://127.0.0.1:29180/autotether/hello', '-o', 'NUL', '-w', '%{http_code}')) -match '^000')

    # ---- the car connects: Bluetooth, then its Wi-Fi is already up (no name learnt: 'no internet after 8 s')
    Adb logcat -c | Out-Null
    Bt 2; Start-Sleep 3
    Check 'car Bluetooth connected: Android starts the app and binds CarPresenceService' ((Services) -contains 'CarPresenceService')
    # (8 s without internet makes it the car's Wi-Fi; on a busy test machine it can take longer: up to 60 s)
    for ($i = 0; $i -lt 30; $i++) { Start-Sleep 2; $sv = Adb shell "dumpsys activity services $Pkg"; if ($sv -match 'ProxyService' -and $sv -match 'isForeground=true' -and (WifiIp) -ne '') { break } }
    Start-Sleep 2
    $sv = Adb shell "dumpsys activity services $Pkg"
    Check 'the proxy runs as a foreground service of type connectedDevice (0x10)' ($sv -match 'ProxyService' -and $sv -match 'isForeground=true' -and $sv -match 'types=0x00000010')
    $listen = Sh "cat /proc/net/tcp /proc/net/tcp6 | awk '`$4 == `"0A`" { print `$2 }' | grep -i ':7198'"
    $wip = WifiIp; $hex = (($wip -split '\.')[3..0] | ForEach-Object { '{0:X2}' -f [int]$_ }) -join ''
    Check "it listens on the phone's Wi-Fi address only (${wip}:29080)" ($wip -ne '' -and $listen.Trim() -match "${hex}:7198`$" -and ($listen.Trim() -split "`n").Count -eq 1) $listen
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    Check "the car is the Wi-Fi's gateway (10.0.2.2); out through mobile data (network $mobile)" ($dump -match 'car address: 10\.0\.2\.2' -and $dump -match "mobile data \(network $mobile\)") $dump

    # ---- the car uses it (from the laptop, seen as 10.0.2.2)
    Proxy-Up
    # ---- pairing, as AutoTether on the car does it: a wrong try first (one of the three), then the digits
    $h = Invoke-CurlExe @('http://127.0.0.1:29180/autotether/hello')
    Check 'hello before pairing: not paired, pairing open' ($h -match '"paired":false' -and $h -match '"pairing":true' -and $h -match '"proto":2') $h
    $wrong = if ($digits -eq '000000') { '111111' } else { '000000' }
    $r = Pair-Car $wrong
    Check 'pairing with other digits: the car sees the phone''s confirmation fail, no key' ($r -match '^wrong the phone''s confirmation') $r
    # (a new run replaces the unconfirmed one at once: no wait)
    $r = Pair-Car $digits
    $code = [regex]::Match($r, '(?m)^key ([0-9a-f]{64})$').Groups[1].Value
    Check "pairing with the digits: both sides agree on a 64-hex key ($($code.Substring(0, [Math]::Min(8, $code.Length)))...)" ($code -ne '') $r
    Check 'the phone stored the same key' ((Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -match "name=`"key`">$code<")
    $plain = $code
    $h = Invoke-CurlExe @('http://127.0.0.1:29180/autotether/hello')
    Check 'hello after pairing: paired, the pairing closed' ($h -match '"paired":true' -and $h -match '"pairing":false') $h
    Check 'the digits are used up: a new run with them is refused' ((Pair-Car $digits) -match '^wrong refused at the share')
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $all = Screen
    Check 'step 1 done (car and pairing): it folds away' `
        ((Shows $all @('Pair with your car')) -and (Hides $all @('Pairing open', 'Pick the car from', 'Pair with AutoTether on the car: 6 digits'))) $all
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1
    Check 'socks5, no credentials: refused' ((Invoke-CurlExe @('-x', 'socks5h://127.0.0.1:29180', 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -match '^000')
    Check 'socks5, wrong password: refused' ((Invoke-CurlExe @('-x', 'socks5h://autotether:WRONG@127.0.0.1:29180', 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -match '^000')
    Check 'socks5, the code: https://example.com 200' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'http proxy, no credentials: 407' ((Invoke-CurlExe @('-x', 'http://127.0.0.1:29180', 'http://example.com/', '-o', 'NUL', '-w', '%{http_code}')) -eq '407')
    Check 'http proxy CONNECT, the code: 200' ((Invoke-CurlExe @('-x', "http://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'http proxy plain http, the code: 200' ((Invoke-CurlExe @('-x', "http://autotether:$code@127.0.0.1:29180", 'http://example.com/', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')

    $dl = Start-Job { param($c) curl.exe -s -m 60 --limit-rate 300k -x "socks5h://autotether:$c@127.0.0.1:29180" 'https://speed.cloudflare.com/__down?bytes=6000000' -o NUL -w '%{http_code}' } -ArgumentList $code
    Start-Sleep 6
    $ss = Sh "ss -tnpe | grep 'tether.phone'"     # (ss shows the process name cut to its last 15 characters: utotether.phone)
    $out = [regex]::Match($ss, '10\.0\.2\.(\d+)\]:\d+\s+\S+:443\s.*?fwmark:0x([0-9a-f]+)')
    $netid = if ($out.Success) { [Convert]::ToInt32($out.Groups[2].Value, 16) -band 0xffff } else { -1 }
    Check "outgoing: from the mobile interface (10.0.2.15), socket explicitly bound to network $mobile (fwmark netId $netid)" `
        ($out.Success -and $out.Groups[1].Value -eq '15' -and $netid -eq [int]$mobile -and ([Convert]::ToInt32($out.Groups[2].Value, 16) -band 0x10000)) $ss
    Check 'a 6 MB download through it completes' ((Receive-Job $dl -Wait) -eq '200')

    # ---- discovery and login (the car app's way)
    $cn = '0123456789abcdef0123456789abcdef'
    $j = (Invoke-CurlExe @("http://127.0.0.1:29180/autotether/hello?cn=$cn")) | ConvertFrom-Json
    Check 'hello: the phone proves it knows the code' ($j.app -eq 'autotether' -and $j.internet -and $j.proof -eq (Hmac $plain "autotether/2 phone $cn $($j.sn)"))
    Check 'login with a wrong answer: 403' ((Invoke-CurlExe @("http://127.0.0.1:29180/autotether/login?cn=$cn&sn=$($j.sn)&mac=$(Hmac 'X' 'y')", '-o', 'NUL', '-w', '%{http_code}')) -eq '403')
    $j = (Invoke-CurlExe @("http://127.0.0.1:29180/autotether/hello?cn=$cn")) | ConvertFrom-Json
    Check 'login with the right answer: 200' ((Invoke-CurlExe @("http://127.0.0.1:29180/autotether/login?cn=$cn&sn=$($j.sn)&mac=$(Hmac $plain "autotether/2 car $($j.sn) $cn")")) -match '"ok":true')
    Check 'after login, the car needs no credentials (http and socks)' ((Invoke-CurlExe @('-x', 'http://127.0.0.1:29180', 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200' `
        -and (Invoke-CurlExe @('-x', 'socks5h://127.0.0.1:29180', 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    $r = Sh "printf '\005\001\000' | timeout 3 nc $(WifiIp) 29080 | wc -c; timeout 3 nc -z 10.0.2.15 29080 && echo OPEN-MOBILE; timeout 3 nc -z 127.0.0.1 29080 && echo OPEN-LOOPBACK"
    Check 'other addresses: a client that is not the car gets nothing; nothing listens on mobile data or loopback' ($r -match '^0' -and $r -notmatch 'OPEN') $r
    Check 'debug off: no host name in the log' ((Sh 'logcat -d | grep -c -E "example\.com|cloudflare"').Trim() -eq '0')

    # ---- the car's Wi-Fi goes and comes back; the announce reaches the car
    Adb logcat -c | Out-Null
    Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 2
    Check 'car Wi-Fi lost: the proxy stops at once (2 s)' ((Services) -notcontains 'ProxyService') (Sh 'logcat -d -s AutoTether')
    $udp = Start-Job { $u = New-Object Net.Sockets.UdpClient (New-Object Net.IPEndPoint([Net.IPAddress]::Loopback, 29081)); $u.Client.ReceiveTimeout = 70000
        $ep = New-Object Net.IPEndPoint([Net.IPAddress]::Any, 0); $end = (Get-Date).AddSeconds(70)
        try { while ((Get-Date) -lt $end) { [Text.Encoding]::ASCII.GetString($u.Receive([ref]$ep)) } } catch { } finally { $u.Close() } }      # (all of them: another test's emulator may announce here too)
    Start-Sleep 1
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt 45 -and (Services) -notcontains 'ProxyService') { Start-Sleep 2 }
    $backAfter = [int]$sw.Elapsed.TotalSeconds
    Check "car Wi-Fi back: the proxy starts again ($backAfter s)" ((Services) -contains 'ProxyService') ($(Sh 'logcat -d -s AutoTether') + "`n" + (Nets))
    $a = @(Receive-Job $udp -Wait)
    $m = @($a | ForEach-Object { [regex]::Match("$_", ('^(autotether/2 announce ' + [regex]::Escape((WifiIp)) + ' 29080 \d+) ([0-9a-f]{64})$')) } | Where-Object { $_.Success -and $_.Groups[2].Value -eq (Hmac $plain $_.Groups[1].Value) })
    Check 'the signed announce reaches the car''s UDP 29081' ($m.Count -gt 0) ($a -join "`n")

    # ---- the car goes: Bluetooth, then Wi-Fi: nothing left
    Bt 3; Start-Sleep 2
    Check 'car Bluetooth gone, Wi-Fi still up: the proxy keeps running' ((Services) -contains 'ProxyService')
    Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 6
    $f = Footprint
    Check 'then the Wi-Fi gone: the process ends, nothing left' (Zero $f) ($f | Out-String)
    Start-Sleep 15; $f = Footprint
    Check '15 s later it has not come back (Android did not restart it)' (Zero $f) (($f | Out-String) + (Sh "logcat -d -v time | grep -i -E 'autotether' | tail -n 15"))
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; Start-Sleep 20

    # ---- wireless not ticked: the car's Wi-Fi is not looked for; ticked again while the car is here: looked at again at once
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Tap 'Wireless Android Auto'      # unticks it
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 3
    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 12
    Check 'wireless not ticked: a car Wi-Fi without internet is not taken, no proxy' ((Services) -notcontains 'ProxyService' -and (Sh 'logcat -d -s AutoTether') -match 'wireless Android Auto is not ticked') (Sh 'logcat -d -s AutoTether')
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null
    Tap 'Wireless Android Auto'      # ticked again, the car still connected
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt 20 -and (Services) -notcontains 'ProxyService') { Start-Sleep 2 }
    Check "ticked again with the car connected: its Wi-Fi is looked at again at once, the proxy starts ($([int]$sw.Elapsed.TotalSeconds) s)" ((Services) -contains 'ProxyService') (Sh 'logcat -d -s AutoTether')
    Adb shell 'input keyevent HOME' | Out-Null
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 6
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; Start-Sleep 20

    # ---- the car's Wi-Fi learnt by name (location "all the time")
    Adb shell "cmd location set-location-enabled true; pm grant $Pkg android.permission.ACCESS_FINE_LOCATION; pm grant $Pkg android.permission.ACCESS_COARSE_LOCATION; pm grant $Pkg android.permission.ACCESS_BACKGROUND_LOCATION" | Out-Null
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $all = Screen
    Tap 'Learn the car'; Start-Sleep 2; Tap 'AndroidWifi'; Tap 'OK'
    $ap = if (((Dump) -join ' ') -match 'AndroidWifi \(access point ([0-9a-f]{2}(:[0-9a-f]{2}){5})\)') { $Matches[1] } else { '' }   # the emulator's access point differs between Wi-Fi setups
    Check "learnt on the screen: AndroidWifi and its access point ($ap)" ($ap -ne '')
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 5
    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 3
    Check 'by name: the proxy starts within 3 s of the car''s Bluetooth (no 8 s wait)' ((Services) -contains 'ProxyService' -and (Sh 'logcat -d -s AutoTether') -match 'name matches')
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 4
    $sw = [Diagnostics.Stopwatch]::StartNew()      # the prefs file is edited only with the app's process gone (it would write it back)
    while ((Footprint).processes -ne 0 -and $sw.Elapsed.TotalSeconds -lt 30) { Start-Sleep 2 }
    $pidBefore = Sh "pidof $Pkg"
    Adb shell "am kill $Pkg" | Out-Null; Start-Sleep 1   # a cached process would keep the old values in memory
    Adb shell "sed -i -e 's/>AndroidWifi</>OtherCar</' -e 's/$ap/02:aa:bb:cc:dd:ee/' $prefs" | Out-Null
    Adb shell "chown `$(stat -c %u:%g /data/data/$Pkg) $prefs; chmod 660 $prefs; restorecon $prefs" | Out-Null   # sed -i makes a new root-owned file
    $edited = "pid before: '$pidBefore'; $(Adb shell "ls -lZ $prefs"); file:`n" + ((Adb shell "cat $prefs") -join "`n")
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; Start-Sleep 20
    $edited += "`nprocess before the car: '$(Sh "ps -A -o PID,STIME,NAME | grep $Pkg")'"
    $edited += "`nlog since the car left:`n" + (Sh "logcat -d -v time | grep -i -E 'autotether|companion' | tail -n 60")
    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 12
    Check 'another learnt name: this Wi-Fi is not taken for the car' ((Services) -notcontains 'ProxyService' -and (Sh 'logcat -d -s AutoTether') -match 'other name') `
        "prefs edited: $edited`n$(Sh 'logcat -d -s AutoTether')"
    Bt 3; Start-Sleep 3
    Adb shell "sed -i -e 's/>OtherCar</>AndroidWifi</' -e 's/02:aa:bb:cc:dd:ee/$ap/' $prefs; chown `$(stat -c %u:%g /data/data/$Pkg) $prefs; chmod 660 $prefs; restorecon $prefs" | Out-Null
    Sh "$CaptiveOn; cmd wifi set-wifi-enabled disabled; sleep 3; cmd wifi set-wifi-enabled enabled; sleep 22" | Out-Null
    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 12
    Check 'a Wi-Fi with internet (home in the garage) is never the car''s, even with the learnt name' ((Services) -notcontains 'ProxyService' -and (Sh 'logcat -d -s AutoTether') -match 'has internet')
    Bt 3; Start-Sleep 3

    Sh "$CaptiveOn" | Out-Null
  }

  if ($Part -in 'all', 'cars') {
    # ---- one phone, two cars: each keeps its own pairing; the one whose Bluetooth connects is used
    function Stored { return Adb shell "cat $prefs" }
    function Gone { Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; $sw = [Diagnostics.Stopwatch]::StartNew(); while ((Services) -match 'ProxyService|CarPresenceService' -and $sw.Elapsed.TotalSeconds -lt 30) { Start-Sleep 1 }; $script:goneAfter = [int]$sw.Elapsed.TotalSeconds; Start-Sleep 2 }
    function Here { Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; $sw = [Diagnostics.Stopwatch]::StartNew(); while ((WifiIp) -eq '' -and $sw.Elapsed.TotalSeconds -lt 30) { Start-Sleep 1 }
        Bt 2; while ((Services) -notcontains 'ProxyService' -and $sw.Elapsed.TotalSeconds -lt 60) { Start-Sleep 1 }; Start-Sleep 2; Proxy-Up }
    function Proves([string]$Key) { $cn = '0123456789abcdef0123456789abcdef'      # the phone's hello: made with this car's key?
        $h = ''; for ($i = 0; $i -lt 8 -and $h -notmatch '"sn"'; $i++) { $h = Invoke-CurlExe @('-m', '5', "http://127.0.0.1:29180/autotether/hello?cn=$cn"); if ($h -notmatch '"sn"') { Start-Sleep 1 } }
        if ($h -notmatch '"sn"') { return $false }; $j = $h | ConvertFrom-Json; return ($j.proof -eq (Hmac $Key "autotether/2 phone $cn $($j.sn)")) }
    $keyA = 'ab' * 32; $idA = $script:assoc
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1
    Adb shell "pm grant $Pkg android.permission.BLUETOOTH_CONNECT; pm grant $Pkg android.permission.NEARBY_WIFI_DEVICES" | Out-Null
    Set-Prefs "-e '/name=`"key`"/d' -e '/name=`"carBtName`"/d' -e '/name=`"cable`"/d' -e 's#</map>#<string name=`"key`">$keyA</string><string name=`"carBtName`">First car</string><string name=`"cable`">own</string></map>#'"
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $s = Ask 'STATUS'
    Check 'one car: as before, no list of cars' ($s -match "car=$idA cars=1 paired=true" -and (Hides (Screen) @('Your cars'))) $s
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1
    Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:55" | Out-Null; Start-Sleep 1
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3
    $idB = [regex]::Match((Sh 'logcat -d -s AutoTether'), 'another car: association (\d+)').Groups[1].Value
    Check "a second car ($idB) is added; the first ($idA) stays in use, paired" ($idB -ne '' -and $idB -ne $idA -and (Ask 'STATUS') -match "car=$idA cars=2 paired=true") (Ask 'STATUS')
    Tap 'Pair with your car'
    $all = Screen
    Check 'step 1 lists both, each with Forget' (Shows $all @('Your cars', 'First car', 'Not paired yet', 'Forget', 'Add another car')) $all
    Tap 'Your cars'; Shot 'phone-two-cars'
    Tap 'Not paired yet' -Exact; Start-Sleep 1
    $s = Ask 'STATUS'
    Check 'a tap on the second shows it: not paired, its own choices' ($s -match "car=$idB cars=2 paired=false .*choice=auto") $s
    # a pairing opened for the second car and given up; then the first one is driven
    Tap 'Pair with the car app'; Start-Sleep 1; Adb shell 'input keyevent BACK; input keyevent HOME' | Out-Null; Start-Sleep 1
    $script:assoc = $idA; Here
    Check 'pairing left open for the second, the first car connects: the first one''s key is used' ((Ask 'STATUS') -match "car=$idA cars=2 paired=true" -and (Proves $keyA)) "$(Ask 'STATUS')`n$(Sh 'logcat -d -s AutoTether')"
    Gone; Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew(); while ((WifiIp) -eq '' -and $sw.Elapsed.TotalSeconds -lt 30) { Start-Sleep 1 }
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Tap 'Pair with your car'; Tap 'Not paired yet' -Exact; Start-Sleep 1
    Tap 'Pair with the car app'; Start-Sleep 1
    $digits = [regex]::Match((Dump), 'text="(\d{3} \d{3})"').Groups[1].Value -replace ' ', ''
    Proxy-Up; $keyB = ''
    $h = ''; for ($i = 0; $i -lt 20 -and $h -notmatch '"pairing":true'; $i++) { Start-Sleep 1; $h = Invoke-CurlExe @('-m', '5', 'http://127.0.0.1:29180/autotether/hello') }
    for ($i = 0; $i -lt 3 -and $keyB -eq ''; $i++) { Start-Sleep 2; $r = Pair-Car $digits; $keyB = [regex]::Match($r, '(?m)^key ([0-9a-f]{64})$').Groups[1].Value }
    Start-Sleep 1; $f = Stored
    Check 'paired with the second car: its key is stored, the first one''s is kept' ($keyB -ne '' -and $f -match "name=`"key`">$keyB<" -and $f -match "otherCars.*key=$keyA") "$r`n$f"
    Tap 'Close'; Shot 'phone-two-cars-paired'
    Adb shell 'input keyevent HOME' | Out-Null; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 4

    $script:assoc = $idA; Here
    $s = Ask 'STATUS'
    Check 'the first car connects: its key and its choices are used' ($s -match "car=$idA cars=2 paired=true .*choice=own carPresent=true" -and (Proves $keyA)) "$s`n$(Sh 'logcat -d -s AutoTether')"
    $script:assoc = $idB; Bt 2; Start-Sleep 2
    Check 'the second comes near during that session: nothing changes' ((Ask 'STATUS') -match "car=$idA " -and (Proves $keyA)) (Ask 'STATUS')
    Bt 3; $script:assoc = $idA; Gone
    Check "the first gone: everything ends ($goneAfter s)" ((Services) -notcontains 'ProxyService' -and (Services) -notcontains 'CarPresenceService') "$((Services) -join ', ')`n$(Sh 'logcat -d -v time | grep -i -E ''AutoTether|CDM_'' | tail -n 40')"
    $script:assoc = $idB; Here
    $s = Ask 'STATUS'
    Check 'the second car connects: its own key, by itself' ($s -match "car=$idB cars=2 paired=true .*choice=auto carPresent=true" -and (Proves $keyB) -and -not (Proves $keyA)) "$s`n$(Sh 'logcat -d -s AutoTether')"
    Gone
    $script:assoc = $idA; Here
    Check 'back to the first: still paired, nothing to type' (Proves $keyA) (Sh 'logcat -d -s AutoTether')
    Gone

    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Set-Sharing $false | Out-Null; Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 5
    $script:assoc = $idB; Bt 2; Start-Sleep 4
    Check 'switched off: neither car starts anything' ((Footprint).processes -eq 0); Bt 3
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; Set-Sharing $true | Out-Null
    Tap 'Pair with your car'; Tap 'Your cars'; Tap 'Forget'      # the first row: the car shown, the first one
    $d = Dump; Check '"Forget" asks first, naming the car' ($d -match 'Forget .First car.\?') $d
    Tap 'Forget' -Exact; Start-Sleep 2
    $s = Ask 'STATUS'; $l = Adb shell 'cmd companiondevice list 0'
    Check 'forgotten: that car only; the other is in use with its pairing, and Android watches for that one alone' `
        ($s -match "car=$idB cars=1 paired=true" -and (Stored) -notmatch $keyA -and $l -notmatch '00:44' -and $l -match '00:55') "$s`n$l"
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2

    if ($OldApk) {
        Adb uninstall $Pkg | Out-Null; Start-Sleep 2
        Adb install $OldApk | Out-Null; Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:44; am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3
        Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1
        Set-Prefs "-e 's#</map>#<string name=`"key`">$keyA</string></map>#'"
        Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; Adb shell 'input keyevent HOME' | Out-Null
        $r = Adb install -r $Apk; Read-Assoc; Here
        Check 'updated over the earlier version: the car and its pairing stay' ($r -match 'Success' -and (Ask 'STATUS') -match 'cars=1 paired=true' -and (Proves $keyA)) "$r`n$(Ask 'STATUS')"
        Gone
    }
  }

  if ($Part -in 'all', 'cable', 'switch', 'life') {
    # ---- for the other parts: paired (a key of the test's), the channel to the stand-in car, no Wi-Fi
    Bt 3; Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; Adb shell 'input keyevent HOME' | Out-Null
    Adb shell "for p in NEARBY_WIFI_DEVICES BLUETOOTH_CONNECT; do pm grant $Pkg android.permission.`$p; done; pm grant $Pkg android.permission.ACCESS_LOCAL_NETWORK 2>/dev/null" | Out-Null
    $code = $TestKey
    Set-Prefs "-e '/name=`"key`"/d' -e '/name=`"testChannel`"/d' -e '/name=`"wifi/d' -e 's#</map>#<string name=`"key`">$code</string><string name=`"testChannel`">10.0.2.2:$ChannelPort</string></map>#'"
    New-Assoc; Wifi-Off
  }

  if ($Part -in 'all', 'cable') {
    # ---- Android Auto on the cable: the two apps agree over the channel. Automatic, the phone's hotspot for the car
    Adb logcat -c | Out-Null; Car-Start $code; Bt 2; Start-Sleep 6
    Check 'the car''s Bluetooth, no cable: the car is not called, nothing opened' ((Car-Log) -notmatch 'calls' -and (Services) -notcontains 'ProxyService') (Car-Log)
    Adb shell $Plug | Out-Null
    $ok = Wait-State 'way=own state=ok-own working=true'
    Check "plugged in: the phone's hotspot for the car, both sides done ($script:took s)" $ok (Why)
    $c = Car-Log; $m = [regex]::Match($c, 'asked to join "([^"]+)" \((\w+), password of (\d+), for this car, at ([\d.]+):29080\)')
    $ap = $m.Groups[4].Value
    Check "the car was sent the name and password Android gave ($($m.Groups[1].Value)) and the phone's address on it" ($m.Success -and [int]$m.Groups[3].Value -ge 8) $c
    Check 'the car''s screen is told each step' ($c -match '(?s)say talking auto.*say own-opening auto.*say own-joining auto.*say ok-own auto') $c
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    Check "the proxy listens on the hotspot's address only (${ap}:29080)" ($ap -ne '' -and $dump -match ('listening: \[/' + [regex]::Escape($ap) + ':29080\]')) $dump
    $basic = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("autotether:$code"))
    $r = Sh "(printf 'GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\nProxy-Authorization: Basic $basic\r\n\r\n'; sleep 10) | timeout 20 nc $ap 29080 | head -n 1"
    Check 'a client on the hotspot uses it: http://example.com through the proxy, 200' ($r -match 'HTTP/1\.[01] 200') $r
    $r = Sh "printf 'GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n' | timeout 20 nc $ap 29080 | head -n 1"
    Check 'and without the key: 407' ($r -match ' 407') $r
    $pw = [regex]::Match((Sh "dumpsys wifi | grep -m1 -i 'passphrase ='"), '= (\S+)').Groups[1].Value
    Check 'no hotspot name with its password in the log' ((Sh 'logcat -d -s AutoTether') -notmatch 'pass=' -and ($pw -eq '' -or $pw -match '^<' -or (Sh 'logcat -d -s AutoTether') -notmatch [regex]::Escape($pw))) ''
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $all = Screen
    Check 'the screen says it plainly: online, what the phone does, what the car does' (Shows $all @('The car is online through the phone', 'Phone: sharing over its hotspot for the car.')) $all
    if ($Shots) { Shot 'phone-cable-online-light'; Adb shell 'cmd uimode night yes' | Out-Null; Start-Sleep 8; Shot 'phone-cable-online-dark'; Adb shell 'cmd uimode night no' | Out-Null; Start-Sleep 3 }
    Car-Do 'drop'; Start-Sleep 5
    Check 'Bluetooth drops: the link stays, the phone calls again, the car is not asked to join again' ((Ask 'STATUS') -match 'state=ok-own working=true' -and ([regex]::Matches((Car-Log), 'the phone calls')).Count -eq 2 -and ([regex]::Matches((Car-Log), 'asked to join')).Count -eq 1) (Why)
    Adb shell $Unplug | Out-Null
    for ($i = 0; $i -lt 10; $i++) { Start-Sleep 2; if ((Services) -notcontains 'ProxyService' -and (Sh "ip -4 addr | grep -c 'inet $ap/'").Trim() -eq '0') { break } }
    Check 'unplugged: the car is told to leave, the hotspot closes, no proxy' ((Car-Log) -match 'asked to leave' -and (Services) -notcontains 'ProxyService' -and (Sh "ip -4 addr | grep -c 'inet $ap/'").Trim() -eq '0') (Why)

    # ---- the car cannot join; the VPN not allowed; the car's screen chooses
    Car-Do 'join fail'; Adb shell $Plug | Out-Null
    Check 'the car cannot join: one problem, the same on both screens, tried again by itself' ((Wait-State 'state=car-not-found') -and (Car-Log) -match 'say car-not-found') (Why)
    Car-Do 'join busy'; Car-Do 'try'
    Check 'the car''s Wi-Fi is taken by its own hotspot: it is the car''s turn' (Wait-State 'state=car-wifi-busy') (Why)
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    for ($i = 0; $i -lt 10 -and ($d = Dump) -notmatch "The car('|&apos;|&#39;)s Wi-Fi is taken"; $i++) { Start-Sleep 1 }      # (between two tries of its own it says "Connecting")
    Check 'the phone''s screen says who has to do what' ($d -match "The car('|&apos;|&#39;)s Wi-Fi is taken" -and $d -match 'On the car: switch Wi-Fi on') $d
    Shot 'phone-cable-problem-light'
    Car-Do 'join ok'; Car-Do 'vpn ask'; Car-Do 'try'
    Check 'the VPN not allowed on the car: said, nothing opened' (Wait-State 'state=car-vpn') (Why)
    Car-Do 'vpn ok'
    Check '... allowed: goes on by itself' (Wait-State 'state=ok-own working=true') (Why)

    # ---- my phone's hotspot
    Adb shell 'cmd netpolicy set restrict-background true' | Out-Null
    Car-Do 'choose hotspot'
    Check 'chosen on the car: the phone follows; name and password are missing' ((Wait-State 'choice=hotspot .*state=hotspot-enter') -and (Car-Log) -match 'say hotspot-enter hotspot') (Why)
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; $all = Screen
    Check 'my phone''s hotspot: its settings show under it (name and password, the optional switch)' (Shows $all @("Your hotspot's name and password are missing", 'Allow the hotspot switch')) $all
    Shot 'phone-cable-enter-light'
    Adb shell $Unplug | Out-Null; Start-Sleep 3; Bt 3; Start-Sleep 2
    Set-Prefs "-e 's#</map>#<string name=`"mySsid`">MyPhone</string><string name=`"myPass`">secret123</string></map>#'"
    Bt 2; Start-Sleep 3; Adb shell $Plug | Out-Null
    Check 'Data Saver on: named as the reason, before anything is tried' (Wait-State 'state=hotspot-saver') (Why)
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2; Shot 'phone-cable-saver-light'
    Adb shell 'cmd netpolicy set restrict-background false' | Out-Null
    $ok = Wait-State 'state=hotspot-on' 8
    Check "Data Saver off: noticed at once ($script:took s); now the user has to switch the hotspot on" $ok (Why)
    Adb shell 'cmd wifi start-softap MyPhone wpa2 secret123 -b 2 >/dev/null 2>&1' | Out-Null
    Check 'the user switched it on: the car is sent its name and password and joins; Android shares the internet itself' ((Wait-State 'way=hotspot state=ok-hotspot working=true') -and (Car-Log) -match 'asked to join "MyPhone" \(psk, password of 9, ordinary') (Why)
    Car-Do 'choose auto'; Start-Sleep 3
    Check 'automatic with that hotspot on: it stays in use' (Wait-State 'choice=auto .*state=ok-hotspot working=true') (Why)
    Adb shell 'cmd wifi stop-softap >/dev/null 2>&1' | Out-Null
    Check 'the hotspot goes off: automatic changes over to the one for the car' (Wait-State 'way=own state=ok-own working=true') (Why)
    Adb shell $Unplug | Out-Null; Start-Sleep 4

    # ---- the car's hotspot (AndroidWifi plays it); the car's own Wi-Fi when the phone is on it already
    Sh "$CaptiveOff" | Out-Null; Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; Start-Sleep 6; Forget-Wifi; Start-Sleep 4
    Adb shell 'am force-stop com.android.settings; input keyevent HOME' | Out-Null
    Car-Do 'choose car'; Adb shell $Plug | Out-Null
    Check 'the car''s hotspot, not allowed on the car yet: the car''s turn' (Wait-State 'choice=car .*state=car-hotspot-grant') (Why)
    Car-Do 'canap 1'
    Check '... allowed: the car opens it, the phone asks Android to join' (Wait-State 'state=car-joining') (Why)
    for ($i = 0; $i -lt 20 -and ($d = Dump) -notmatch 'text="Connect"'; $i++) { Start-Sleep 2 }
    Check 'Android asks once on the phone, naming AutoTether and the hotspot' ($d -match 'AutoTether' -and $d -match 'text="AndroidWifi"' -and $d -match 'text="Connect"') $d
    Shot 'phone-cable-connect-light'
    Tap 'Connect' -Exact
    Check 'one tap: the phone joins, the car is told its address' ((Wait-State 'way=car state=ok-car working=true' 40) -and (Car-Log) -match 'the phone is at 10\.0\.2\.\d+:29080') (Why)
    Check 'mobile data stays the phone''s internet' ((Sh 'dumpsys connectivity | grep "Active default network"') -match ": $(NetId 'MOBILE')") (Nets)
    Adb shell $Unplug | Out-Null; Start-Sleep 5
    Check 'unplugged: the phone leaves it, the car closes it' ((NetId 'WIFI') -eq '' -and (Car-Log) -match 'asked to close its hotspot') (Why)
    Car-Do 'canap 0'; Car-Do 'choose auto'; Car-Do 'ap 10.0.2.2'
    Adb shell 'cmd wifi connect-network AndroidWifi open' | Out-Null
    for ($i = 0; $i -lt 25 -and (Services) -notcontains 'ProxyService'; $i++) { Start-Sleep 2 }
    Check 'wireless Android Auto (on the car''s Wi-Fi, no cable): the proxy as ever, the car is not called' ((Services) -contains 'ProxyService' -and (Ask 'STATUS') -match 'session=false') (Why)
    Adb shell $Plug | Out-Null
    Check 'plugged in while on the car''s Wi-Fi: that link is used, no hotspot opened' (Wait-State 'way=link state=ok-link working=true') (Why)
    Adb shell $Unplug | Out-Null; Start-Sleep 14
    Check 'unplugged: wireless goes on as before' ((Services) -contains 'ProxyService' -and (Ask 'STATUS') -match 'session=false') (Why)
    Wifi-Off; Car-Do 'ap none'

    # ---- the car app does not answer; not paired there; the car goes
    Car-Stop; Adb shell $Plug | Out-Null
    Check 'the car app does not answer: said after 25 s, with what to do' (Wait-State 'state=no-answer' 45) (Sh 'logcat -d -s AutoTether')
    Car-Start '-'
    Check 'the car app is not paired: pair (the phone''s turn)' (Wait-State 'state=not-paired' 45) (Why)
    Car-Start ('cd' * 32)
    Check 'the car app has another key: pair again' (Wait-State 'state=bad-key' 60) (Why)
    Car-Start $code
    Check 'the right one: goes on by itself' (Wait-State 'state=ok-own working=true' 90) (Why)
    Bt 3; Start-Sleep 5
    Check 'the car''s Bluetooth gone, still on the cable: the session goes on' ((Ask 'STATUS') -match 'carPresent=false .*state=ok-own working=true') (Why)
    Adb shell $Unplug | Out-Null
    for ($i = 0; $i -lt 10; $i++) { Start-Sleep 4; $f = Footprint; if (Zero $f) { break } }
    # (Android itself can be left with a second binding to the presence service by the force-stops of this test: that one is not the app's. The whole footprint: part "life")
    Check 'unplugged: nothing of the app is left running' ((Zero $f) -or ((Services) -notcontains 'ProxyService' -and ($f.callbacks + $f.alarms + $f.jobs + $f.receivers + $f.wakelocks) -eq 0)) "$($f | Out-String)$((Services) -join ', ')`n$(Sh 'logcat -d -s AutoTether | tail -n 15')"
    Car-Stop
    # ---- from 1.5.1: the old wired ways become "Automatic"; the hotspot mode stays only with the switch allowed
    Set-Prefs "-e '/name=`"cable`"/d' -e 's#</map>#<string name=`"wiredMode`">own</string></map>#'"
    [void](Ask 'STATUS')
    Check 'an update from 1.5.x: the private hotspot becomes "Automatic", the pairing stays' ((Ask 'STATUS') -match 'paired=true .*choice=auto') $script:state
  }

  if ($Part -in 'all', 'switch') {
    # ---- the optional hotspot switch (accessibility service), for "My phone's hotspot"
    Set-Prefs "-e '/name=`"cable`"/d' -e '/name=`"wiredMode`"/d' -e '/name=`"my/d' -e 's#</map>#<string name=`"cable`">hotspot</string><string name=`"mySsid`">AndroidAP</string><string name=`"myPass`">secret123</string></map>#'"
    Wifi-Off; Car-Start $code; New-Assoc
    $Tile = "$Pkg/$Pkg.HotspotTileService"
    function Ap { return [regex]::Match((Sh 'dumpsys activity service com.android.systemui/.SystemUIService | grep -m1 mHotspotState'), 'mHotspotState=(\w+)').Groups[1].Value }
    function Ours { return [regex]::Match((Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml"), 'name="hotspotOurs" value="(\w+)"').Groups[1].Value }
    function Note { return [int](Sh "dumpsys notification | grep -c 'pkg=$Pkg user=UserHandle{0} id=2 .*importance=4'").Trim() }
    function Wait-Ap([string]$Want, [int]$Secs = 15) { $sw = [Diagnostics.Stopwatch]::StartNew(); while ($sw.Elapsed.TotalSeconds -lt $Secs -and (Ap) -ne $Want) { Start-Sleep 1 }; return ((Ap) -eq $Want) }
    function Wait-Log([string]$Pattern, [int]$Secs = 15) { $sw = [Diagnostics.Stopwatch]::StartNew()
        while ($sw.Elapsed.TotalSeconds -lt $Secs -and (Sh 'logcat -d -s AutoTether') -notmatch $Pattern) { Start-Sleep 1 }; return ((Sh 'logcat -d -s AutoTether') -match $Pattern) }
    function Hand-Tile {      # the user taps the Hotspot tile by hand
        Adb shell 'cmd statusbar expand-settings' | Out-Null; Start-Sleep 2
        $m = [regex]::Match((Dump), 'content-desc="Hotspot"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
        if ($m.Success -and ([int]$m.Groups[4].Value - [int]$m.Groups[2].Value) -gt 100) {
            Adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null }
        Start-Sleep 2; Adb shell 'cmd statusbar collapse' | Out-Null; Start-Sleep 1 }
    $tiles = 'internet,bt,hotspot,dnd,flashlight,airplane,rotation,cast,alarm,screenrecord'
    Adb shell "cmd statusbar set-tiles $tiles" | Out-Null      # the emulator's default Quick Settings have no Hotspot tile
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $all = Screen
    Check 'my phone''s hotspot chosen: the hotspot switch and the hotspot settings show under it' (Shows $all @('Allow the hotspot switch', 'Hotspot settings')) $all
    Tap 'Allow the hotspot switch'
    $d = Dump
    Check 'the hotspot switch: a prominent disclosure first (what it does, what it reads incl. the hotspot settings screen, nothing sent), agree or decline' ($d -match 'What it reads' -and $d -match 'hotspot screen' -and $d -match 'Agree, open the settings' -and $d -match 'No thanks') ([regex]::Matches($d, 'text="[^"]+"') -join ' ')
    Tap 'No thanks'
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 3

    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 4
    Adb shell $Plug | Out-Null
    Check 'without the tile switch: plugged in, a high-priority notification asks the user (it opens the tethering settings)' `
        ((Wait-Log 'asked the user \(a notification, opens android\.settings\.(WIFI_)?TETHER_SETTINGS\)') -and (Note) -eq 1 -and (Sh 'logcat -d -s AutoTether') -match 'the tile cannot be used \(the tile switch is not allowed') (Sh 'logcat -d -s AutoTether')
    Adb shell $Unplug | Out-Null; Start-Sleep 3
    Check 'unplugged: the notification goes, nothing is switched off (the hotspot never came on)' ((Note) -eq 0 -and (Ap) -eq 'DISABLED' -and (Ours) -ne 'true') "$(Ap) $(Ours)"

    Adb shell "settings put secure enabled_accessibility_services $Tile; settings put secure accessibility_enabled 1" | Out-Null
    Start-Sleep 4
    Check 'the tile switch allowed: Android binds the accessibility service' ((Sh 'dumpsys accessibility | grep -c "AutoTether hotspot switch"').Trim() -ne '0')
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    $on = Wait-Ap 'ENABLED'
    Check 'plugged in: the hotspot comes on by the Quick Settings tile, and counts as AutoTether''s' ($on -and (Wait-Log 'hotspot on: done, by the Quick Settings tile') -and (Ours) -eq 'true') "$(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"
    Check 'Quick Settings closed again' ((Sh 'dumpsys window | grep -c "mCurrentFocus.*NotificationShade"').Trim() -eq '0')
    Adb logcat -c | Out-Null; Adb shell $Unplug | Out-Null
    Check 'unplugged: AutoTether switches it off again by the tile' ((Wait-Ap 'DISABLED') -and (Wait-Log 'hotspot off: done') -and (Ours) -eq 'false') "$(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"

    Hand-Tile
    $userOn = (Ap) -eq 'ENABLED'
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null; Start-Sleep 5; Adb shell $Unplug | Out-Null; Start-Sleep 8
    Check 'the user''s own hotspot (on before plugging in): used, left alone, and left on at unplugging' ($userOn -and (Ap) -eq 'ENABLED' -and (Ours) -ne 'true' -and (Sh 'logcat -d -s AutoTether') -match 'state: ok-hotspot') "$userOn $(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"
    Hand-Tile
    Check '(the user switched it off again)' ((Wait-Ap 'DISABLED'))

    Adb shell 'input keyevent SLEEP' | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    Check 'screen off: the tile is not tried; the notification asks the user' ((Wait-Log 'the tile cannot be used \(the screen is off\)') -and (Note) -eq 1 -and (Ap) -eq 'DISABLED') (Sh 'logcat -d -s AutoTether')
    Adb shell $Unplug | Out-Null; Start-Sleep 2
    Adb shell 'locksettings set-pin 1234' | Out-Null
    Adb shell 'input keyevent WAKEUP' | Out-Null; Start-Sleep 1; Adb shell 'input keyevent SLEEP' | Out-Null; Start-Sleep 2   # locks with the PIN
    Adb shell 'input keyevent WAKEUP' | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    Check 'locked with a PIN: the tile is tapped, Android asks to unlock, no change within 6 s: the notification instead' `
        ((Wait-Log 'asked the user' 25) -and (Sh 'logcat -d -s AutoTether') -match 'the phone is locked' -and (Sh 'logcat -d -s AutoTether') -match 'no change within 6 s' -and (Ap) -eq 'DISABLED' -and (Note) -eq 1) (Sh 'logcat -d -s AutoTether')
    Adb shell $Unplug | Out-Null; Start-Sleep 2
    Adb shell 'locksettings clear --old 1234' | Out-Null
    Adb shell 'input keyevent SLEEP' | Out-Null; Start-Sleep 1; Adb shell 'input keyevent WAKEUP' | Out-Null; Start-Sleep 1; Adb shell 'wm dismiss-keyguard' | Out-Null; Start-Sleep 2

    # no Hotspot tile in Quick Settings: the hotspot switch on Android's hotspot settings screen instead (the user need not add the tile)
    $NoTile = 'internet,bt,dnd,flashlight,airplane,rotation,cast,alarm,screenrecord'
    function Top { return [regex]::Match((Adb shell 'dumpsys activity activities | grep -m1 topResumedActivity'), 'u0 (\S+)/').Groups[1].Value }
    Adb shell "cmd statusbar set-tiles $NoTile" | Out-Null; Start-Sleep 2
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    $on = Wait-Ap 'ENABLED' 30
    Check 'no Hotspot tile: found on no page, then the hotspot switch on the settings screen switches it on (it counts as AutoTether''s)' `
        ($on -and (Wait-Log 'hotspot on: done, by the hotspot settings screen' 10) -and (Sh 'logcat -d -s AutoTether') -match 'no "Hotspot" tile in Quick Settings' -and (Ours) -eq 'true' -and (Note) -eq 0) "$(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"
    Start-Sleep 3
    Check 'the settings screen is closed again: back where the user was (AutoTether''s screen)' ((Top) -eq $Pkg) (Top)
    Adb shell "cmd statusbar set-tiles $NoTile" | Out-Null; Start-Sleep 2      # (SystemUI may add the tile by itself once the hotspot was on)
    Adb logcat -c | Out-Null; Adb shell $Unplug | Out-Null
    Check 'unplugged: switched off again on the settings screen' ((Wait-Ap 'DISABLED' 30) -and (Wait-Log 'hotspot off: done, by the hotspot settings screen' 10) -and (Ours) -eq 'false') "$(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"
    Start-Sleep 3
    Check 'and the settings screen closed again' ((Top) -eq $Pkg) (Top)
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    $on = Wait-Ap 'ENABLED' 30
    Start-Sleep 3
    Check 'from the home screen too (the app in the background): on by the settings screen, then back on the home screen' `
        ($on -and (Wait-Log 'done, by the hotspot settings screen' 10) -and (Top) -notmatch 'com\.android\.settings') "$(Ap) $(Top)`n$(Sh 'logcat -d -s AutoTether')"
    Adb shell "cmd statusbar set-tiles $NoTile" | Out-Null; Start-Sleep 2
    Adb shell $Unplug | Out-Null; [void](Wait-Ap 'DISABLED' 30); Start-Sleep 2
    Adb shell "cmd statusbar set-tiles $tiles" | Out-Null; Start-Sleep 2

    Adb logcat -c | Out-Null; Adb shell $Plug | Out-Null
    $on = Wait-Ap 'ENABLED'
    Adb shell "kill `$(pidof $Pkg)" | Out-Null; Start-Sleep 3      # (killed while Android's companion service holds it bound: see the clean-up below)
    Check 'the process killed with the hotspot on: "AutoTether switched it on" is kept' ($on -and (Ours) -eq 'true') "$(Ap) $(Ours)"
    Bt 3; Start-Sleep 3; Adb shell $Unplug | Out-Null; Adb logcat -c | Out-Null; Bt 2
    Check 'the car back, not plugged in: the hotspot AutoTether switched on goes off' ((Wait-Ap 'DISABLED' 20) -and (Wait-Log 'hotspot off: done') -and (Ours) -eq 'false') "$(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"

    # 1.2.1: the tile switch is only kept while it is wanted (on, wired ticked, the phone's hotspot the wired way; wireless
    # ticked or not): unticking wired switches it off, so does choosing another way
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Adb logcat -c | Out-Null
    Tap 'Wired Android Auto'         # unticked (wireless stays ticked)
    Start-Sleep 7
    $acc = (Sh 'settings get secure enabled_accessibility_services')
    Check 'wired unticked (wireless still ticked): the tile switch switches itself off' `
        (($acc -notmatch 'HotspotTileService') -and (Sh 'logcat -d -s AutoTether') -match 'switching itself off') "$acc`n$(Sh 'logcat -d -s AutoTether')"
    Tap 'Wired Android Auto'         # ticked again: the phone's hotspot is still the way
    Adb shell "settings put secure enabled_accessibility_services $Tile; settings put secure accessibility_enabled 1" | Out-Null
    Start-Sleep 7
    Check 'wired ticked again, the phone''s hotspot the way, allowed again: the tile switch stays' ((Sh 'settings get secure enabled_accessibility_services') -match 'HotspotTileService' -and (Sh 'dumpsys accessibility | grep -c "AutoTether hotspot switch"').Trim() -ne '0')
    Adb logcat -c | Out-Null
    Tap 'A hotspot just for the car' # another choice
    Start-Sleep 7
    $acc = (Sh 'settings get secure enabled_accessibility_services')
    Check 'another choice: the tile switch switches itself off (Android stops keeping the process for it)' `
        (($acc -notmatch 'HotspotTileService') -and (Sh 'logcat -d -s AutoTether') -match 'switching itself off') "$acc`n$(Sh 'logcat -d -s AutoTether')"
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2
    Adb shell 'settings delete secure enabled_accessibility_services; settings put secure accessibility_enabled 0' | Out-Null
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 8      # (the Wi-Fi: a proxy for it outlives the car's Bluetooth)
    Check 'the tile switch off again: Android unbinds the accessibility service, no hotspot receiver left' `
        ((Services) -notcontains 'HotspotTileService' -and (Sh 'dumpsys accessibility | grep -c "AutoTether hotspot switch"').Trim() -eq '0' `
        -and [int](Sh "dumpsys activity broadcasts | sed -n '/Registered Receivers/,/Receiver Resolver Table/p' | grep -c $Pkg").Trim() -eq 0) ((Services) -join ', ')
    # Clean-up: killing the process while the companion device service held it bound leaves Android 16's companion device
    # manager with a binding it no longer unbinds (seen on the Android 16 QPR2 emulator). A new association clears it.
    Adb shell "am force-stop $Pkg" | Out-Null; New-Assoc; Car-Stop
  }

  if ($Part -in 'all', 'life') {
    Set-Prefs "-e '/name=`"cable`"/d' -e 's#</map>#<string name=`"cable`">own</string></map>#'"
    Sh "$CaptiveOn" | Out-Null; Adb shell 'cmd wifi set-wifi-enabled enabled; cmd wifi connect-network AndroidWifi open' | Out-Null; Start-Sleep 12
    # ---- off, update, reboot
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Set-Sharing $false | Out-Null
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 5
    Bt 2; Start-Sleep 5
    Check 'switched off: the car''s Bluetooth starts nothing' ((Footprint).processes -eq 0)
    Bt 3
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Set-Sharing $true | Out-Null
    Adb shell 'input keyevent HOME' | Out-Null
    Check 'update: install -r' ((Adb install -r $Apk) -match 'Success')
    Start-Sleep 5; Bt 2; Start-Sleep 4
    Check 'after an update the car still starts it' ((Services) -contains 'CarPresenceService')
    Bt 3
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    $all = Screen
    Check 'after an update the choice is kept: a hotspot just for the car' ((Shows $all @('Wireless and wired . a hotspot just for the car' -replace ' \. .*', '')) -and (Ask 'STATUS') -match 'choice=own') $all
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2
    Adb reboot | Out-Null; Start-Sleep 20; Adb wait-for-device | Out-Null; Wait-Boot; Start-Sleep 20
    Adb root | Out-Null; Start-Sleep 3; Adb wait-for-device | Out-Null; Wait-Boot
    Car-Wifi
    $f = Footprint; $svc = (Services) -join ', '; $rec = Sh "dumpsys activity services $Pkg | head -n 40"
    Check 'after a restart of the phone: nothing of AutoTether runs' (Zero $f) (($f | Out-String) + "services: $svc`n$rec")
    Adb logcat -c | Out-Null; Bt 2; for ($i = 0; $i -lt 25 -and (Services) -notcontains 'ProxyService'; $i++) { Start-Sleep 1 }; Start-Sleep 2      # (8 s to see that the Wi-Fi has no internet)
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    Check 'after a restart the car still starts it (no boot receiver needed)' ((Services) -contains 'ProxyService' -and $dump -match 'mobile data') $dump
    Proxy-Up
    Check 'and it carries traffic' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 6

    Check 'uninstall' ((Adb uninstall $Pkg) -match 'Success')
    $sw = [Diagnostics.Stopwatch]::StartNew()      # Android removes it shortly after the package
    while (($l = Adb shell 'cmd companiondevice list 0') -match [regex]::Escape($Pkg) -and $sw.Elapsed.TotalSeconds -lt 20) { Start-Sleep 2 }
    Check 'uninstall removes the association' ($l -notmatch [regex]::Escape($Pkg)) $l
  }
} finally {
    Car-Stop
    if (-not $Keep) {
        $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
        & $adb -s $serial emu kill 2>&1 | Out-Null; Start-Sleep 5
        if (-not $emu.HasExited) { Stop-Process -Id $emu.Id -Force }
        if ($ownServer) { & $adb kill-server 2>&1 | Out-Null }
        $ErrorActionPreference = $old
        Start-Sleep 3; Remove-Item -LiteralPath $run -Recurse -Force -ErrorAction SilentlyContinue
    } else { Write-Host "kept: $serial (adb server $AdbPort), $run" }
}
Write-Host ("{0} failed" -f $failed)
if ($failed) { exit 1 }
