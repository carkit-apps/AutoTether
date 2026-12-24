#requires -Version 5.1
<#
.SYNOPSIS
  Tries AutoTether on a throwaway Android 16 emulator, with its own emulator port and its own adb server
  (defaults 5640 and 5137, clear of the ports other work uses). Created here, deleted at the end (-Keep keeps it).

      .\tests\emulator.ps1

  How the car is played:
   - the car's Bluetooth: a companion-device association made with `cmd companiondevice associate`, and
     `simulate-device-event <id> 2/3` for connected / disconnected;
   - the car's Wi-Fi: the emulator's own Wi-Fi (AndroidWifi), made to fail Android's internet check (the
     check's addresses point nowhere), so mobile data stays the default network, as in the car;
   - the car itself: the laptop. The emulator sees the laptop as 10.0.2.2, which is also the Wi-Fi's gateway,
     so the proxy takes it for the car. A forwarded port (laptop 29180) and a DNAT rule inside the emulator
     bring the laptop's connections to the phone's Wi-Fi address; the car's announce port is the laptop's
     UDP 29081.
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
    [string]$Shots,                 # a folder: the first run (light, dark) and the pairing dialog saved there as phone-*.png
    [switch]$Keep
)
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
@('avd.ini.encoding=UTF-8', 'abi.type=x86_64', 'hw.cpu.arch=x86_64', 'hw.cpu.ncore=4', 'hw.ramSize=4096', 'disk.dataPartition.size=4G',
  'hw.lcd.width=1080', 'hw.lcd.height=2400', 'hw.lcd.density=420', "image.sysdir.1=$Image\", 'tag.id=google_apis', "target=android-$Api") |
    Set-Content -Encoding ascii "$avdHome\$avd.avd\config.ini"

$serial = "emulator-$EmuPort"
$env:ANDROID_ADB_SERVER_PORT = "$AdbPort"; $env:ADB_MDNS_AUTO_CONNECT = '0'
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
    try { $o = & curl.exe -s -m 40 @A 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }; return ($o -join "`n") }
function Dump { Adb shell 'uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml' }
function Tap([string]$Text) {      # scrolls the screen (down, then back up) until the text is in view
    $pattern = 'text="' + [regex]::Escape($Text) + '[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $m = [regex]::Match((Dump), $pattern)
    for ($i = 0; -not $m.Success -and $i -lt 9; $i++) {
        if ($i -lt 3) { Adb shell 'input swipe 540 1700 540 900 300' | Out-Null } else { Adb shell 'input swipe 540 700 540 1900 300' | Out-Null }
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
function Choose-Private {      # the private hotspot is under the small "Advanced" fold of the wired ways: opened first if closed
    if (-not ((Dump) -match 'text="A private hotspot')) {
        $all = Screen
        if (Hides $all @('A private hotspot')) { Tap 'More ways for the cable' }
    }
    Tap 'A private hotspot'
}
function Hmac([string]$Key, [string]$Msg) { $h = New-Object Security.Cryptography.HMACSHA256 (, [Text.Encoding]::ASCII.GetBytes($Key))
    (($h.ComputeHash([Text.Encoding]::UTF8.GetBytes($Msg)) | ForEach-Object { $_.ToString('x2') }) -join '') }
function Services { return @([regex]::Matches((Adb shell "dumpsys activity services $Pkg"), 'ServiceRecord\{\S+ u0 \S+/\.(\w+)') | ForEach-Object { $_.Groups[1].Value }) }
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
        if ($sw.Elapsed.TotalMinutes -gt 3) { throw 'mobile data never validated' }; Start-Sleep 3 }
    Sh "$CaptiveOff; cmd wifi set-wifi-enabled disabled; sleep 3; cmd wifi set-wifi-enabled enabled; sleep 25" | Out-Null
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
    Adb emu redir add tcp:29180:29080 | Out-Null }

Write-Host "AutoTether emulator check, $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
# the car's side of the pairing (tests\PairCar.java, with the app's own Pake), compiled once
$java = (Get-Content -Raw (Join-Path $here 'car\local.json') | ConvertFrom-Json).java
New-Item -ItemType Directory -Force "$run\classes" | Out-Null
$old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
& (Join-Path $java 'bin\javac.exe') -encoding UTF-8 -d "$run\classes" (Join-Path $here 'app\src\dev\autotether\phone\Pake.java') (Join-Path $here 'tests\PairCar.java') 2>&1 | ForEach-Object { "$_" } | Out-Host
$ErrorActionPreference = $old
if ($LASTEXITCODE) { throw 'javac failed (PairCar)' }
function Pair-Car([string]$Digits) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & (Join-Path $java 'bin\java.exe') -cp "$run\classes" dev.autotether.phone.PairCar 127.0.0.1:29180 $Digits 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
Write-Host "apk  $Apk  sha256 $((Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash.ToLower())"
$keepTemp = $env:TEMP, $env:TMP; $env:TEMP = "$run\tmp"; $env:TMP = "$run\tmp"
$emu = Start-Process $emulator -PassThru -WindowStyle Hidden -ArgumentList "-avd $avd -no-window -no-audio -no-boot-anim -no-snapshot -port $EmuPort -gpu swiftshader_indirect"
$env:TEMP, $env:TMP = $keepTemp
try {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
    Wait-Boot; Adb root | Out-Null; Start-Sleep 3; Adb wait-for-device | Out-Null; Wait-Boot
    Write-Host "device  Android $((Adb shell getprop ro.build.version.release).Trim())"
    Car-Wifi
    $wifi = NetId 'WIFI'; $mobile = NetId 'MOBILE'
    Check "setup: the Wi-Fi has no validated internet and mobile data is the default (wifi $wifi, mobile $mobile)" `
        ((Nets) -notmatch "network\{$wifi\}[^\n]*&VALIDATED" -and (Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile")

    # ---- install, the car (association), the pairing opened on the screen (6 digits; the car types them later)
    Check 'install' ((Adb install -r $Apk) -match 'Success')
    Adb shell "pm grant $Pkg android.permission.POST_NOTIFICATIONS" | Out-Null
    Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:44" | Out-Null
    $script:assoc = [regex]::Match((Adb shell 'cmd companiondevice list 0'), "(\d+) \| $([regex]::Escape($Pkg))").Groups[1].Value
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    # ---- the screen at first run: the setup steps, and only what applies
    $all = Screen
    Check 'first run: the status card says to finish the setup, step 1 is the next one, the master switch is there' `
        (Shows $all @('Finish setup', '0 of 3 steps done', 'Share internet with the car', 'Pair with your car', 'Pair with AutoTether on the car: 6 digits', 'Pair with the car app')) $all
    Check 'first run: step 3 offers wireless (recommended) and wired, as two boxes, one or both; nothing ticked yet' `
        (Shows $all @('How does your car run Android Auto?', 'Tick one or both below', 'Tick one or both:', 'Wireless Android Auto', 'Wired Android Auto', 'Recommended')) $all
    Check 'no "head unit" and no "AutoTether Car" anywhere on the phone''s screen' ($all -notmatch '(?i)head unit|AutoTether Car') $all
    Check 'first run: hidden until relevant: the wired ways, the car''s Wi-Fi, the hotspot switch, the car''s hotspot, the advanced details' `
        (Hides $all @('Share the phone', 'A private hotspot', 'Join the car', 'Learn the car', 'Allow the hotspot switch', 'Set the car', 'Debug log (', 'Session')) $all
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
        ((Shows $all @("Pairing open: type $($digits.Substring(0, 3)) $($digits.Substring(3)) on the car", '0 of 3 steps done. Next: pair with your car'))) $all
    Tap 'Advanced'
    $all = Screen
    Check 'Advanced opens on a tap: the debug log switch, the session, the log' (Shows $all @('Debug log (', 'Session', 'Log')) $all
    Tap 'Advanced'
    Tap 'Wireless Android Auto'
    $all = Screen
    Check 'wireless ticked: the car''s Wi-Fi (learn, optional) appears, the wired ways stay hidden; step 3 done, step 1 still next' `
        ((Shows $all @('Learn the car', '1 of 3 steps done. Next: pair with your car')) -and (Hides $all @('Share the phone', 'A private hotspot', 'Join the car', 'Set the car', 'Allow the hotspot switch'))) $all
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
        $ep = New-Object Net.IPEndPoint([Net.IPAddress]::Any, 0); try { [Text.Encoding]::ASCII.GetString($u.Receive([ref]$ep)) } catch { '' } finally { $u.Close() } }
    Start-Sleep 1
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt 45 -and (Services) -notcontains 'ProxyService') { Start-Sleep 2 }
    $backAfter = [int]$sw.Elapsed.TotalSeconds
    Check "car Wi-Fi back: the proxy starts again ($backAfter s)" ((Services) -contains 'ProxyService') ($(Sh 'logcat -d -s AutoTether') + "`n" + (Nets))
    $a = Receive-Job $udp -Wait
    $m = [regex]::Match("$a", ('^(autotether/2 announce ' + [regex]::Escape((WifiIp)) + ' 29080 \d+) ([0-9a-f]{64})$'))
    Check 'the signed announce reaches the car''s UDP 29081' ($m.Success -and $m.Groups[2].Value -eq (Hmac $plain $m.Groups[1].Value)) "$a"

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
    Check 'wireless ticked: the car''s Wi-Fi (learn, optional) shows; the wired ways stay hidden; step 3 done' `
        ((Shows $all @('Learn the car', 'Wireless')) -and (Hides $all @('Share the phone', 'A private hotspot', 'Join the car', 'Set the car', 'Allow the hotspot switch'))) $all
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
    $prefs = "/data/data/$Pkg/shared_prefs/autotether.xml"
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

    # ---- wired Android Auto: the phone joins the car's own hotspot (AndroidWifi plays it) as a local-only network
    Sh "$CaptiveOff" | Out-Null
    foreach ($id in [regex]::Matches((Adb shell 'cmd wifi list-networks'), '(?m)^\s*(\d+)\s+AndroidWifi') | ForEach-Object { $_.Groups[1].Value }) {
        Adb shell "cmd wifi forget-network $id" | Out-Null }
    Start-Sleep 8
    Check 'setup: the phone on no Wi-Fi (AndroidWifi forgotten), mobile data the default' ((NetId 'WIFI') -eq '' -and (Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile") (Nets)
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Tap 'Wired Android Auto'
    $all = Screen
    Check 'wired ticked as well (both at once): the two main wired ways appear, the private hotspot folded away under Advanced; the car''s Wi-Fi stays (wireless still ticked)' `
        ((Shows $all @('Share the phone', "Join the car's own hotspot", 'More ways for the cable', 'How the car gets online', 'Learn the car', 'Wireless and wired')) -and (Hides $all @('A private hotspot')) `
         -and $all -match '(?m)^Wireless and wired . the phone.s hotspot') $all
    Check 'the default wired way is the recommended phone''s hotspot (its hotspot switch shows; no way stored, nothing chosen yet)' `
        ((Shows $all @('Allow the hotspot switch', 'Hotspot settings')) -and (Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -notmatch 'name="wiredMode"') $all
    Tap 'Join the car'     # the car's hotspot instead of the phone's
    $all = Screen
    Check 'the car''s hotspot chosen: its name and password appear, the hotspot switch does not' `
        ((Shows $all @('Set the car', 'Start it now')) -and (Hides $all @('Allow the hotspot switch'))) $all
    Tap 'Set the car'; Tap 'Name, as the car'; Adb shell 'input text AndroidWifi' | Out-Null; Tap 'OK'
    Check 'the hotspot set on the screen (open, no password)' ((Dump) -match 'The car.s hotspot: AndroidWifi \(open, no password\)')
    Adb logcat -c | Out-Null
    Tap 'Start it now'
    $sw = [Diagnostics.Stopwatch]::StartNew(); $d = ''
    while ($sw.Elapsed.TotalSeconds -lt 40 -and -not (($d = Dump) -match 'package="com\.android\.settings"[^>]*' -and $d -match 'text="AndroidWifi"')) { Start-Sleep 2 }
    Check 'first time: Android asks the user (its own dialog lists the hotspot)' ($d -match 'text="AndroidWifi"') $d
    # Android 16 shows a single match as text with a Connect button (button1); older versions list it to tap first.
    # ("Connect" alone would hit the dialog's title, "Connect to device".)
    $b = [regex]::Match((Dump), 'resource-id="android:id/button1"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
    if (-not $b.Success) { Tap 'AndroidWifi'; $b = [regex]::Match((Dump), 'resource-id="android:id/button1"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') }
    if ($b.Success) { Adb shell input tap ([int](([int]$b.Groups[1].Value + [int]$b.Groups[3].Value) / 2)) ([int](([int]$b.Groups[2].Value + [int]$b.Groups[4].Value) / 2)) | Out-Null }
    Start-Sleep 12
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    $wifiNet = NetId 'WIFI'
    $wifiLine = [regex]::Match((Nets), "network\{$wifiNet\}[^\n]*").Value
    Check 'joined: the proxy serves on the hotspot, the car is its gateway, out through mobile data' ($dump -match 'car hotspot \(wired Android Auto\): joined' -and $dump -match 'car address: 10\.0\.2\.2' -and $dump -match "mobile data \(network $mobile\)") ($dump + "`n" + (Sh 'logcat -d | grep -E "WifiNetworkFactory|AutoTether|NetworkRequest" | tail -n 40') + "`nscreen: " + ([regex]::Matches((Dump), 'text="[^"]+"') -join ' '))
    Check 'the hotspot is a local-only network (no INTERNET capability) and mobile data stays the default' `
        ($wifiNet -ne '' -and $wifiLine -notmatch '&INTERNET' -and (Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile") "$wifiLine`n$(Sh 'dumpsys connectivity | grep "Active default network"')"
    Proxy-Up
    Check 'the car uses it: https://example.com 200 through the joined hotspot' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'the access point learnt (an open hotspot is re-joined without asking only by it)' ((Sh 'logcat -d -s AutoTether') -match 'access point learnt')
    $off = Set-Sharing $false; Start-Sleep 3      # off: the screen's join ends, Android leaves the hotspot
    Check 'switched off: the proxy and the hotspot let go' ($off -and (Services) -notcontains 'ProxyService' -and (NetId 'WIFI') -eq '') ("switch read back off: $off`n" + (Nets))
    Check 'switched on again' (Set-Sharing $true) ([regex]::Matches((Dump), '(text|package)="[^"]+"') -join ' ')
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 5

    Adb logcat -c | Out-Null
    Bt 2; Start-Sleep 12
    Check 'car Bluetooth connected, no USB accessory mode: the hotspot is not joined' ((Services) -notcontains 'ProxyService' -and (NetId 'WIFI') -eq '') (Sh 'logcat -d -s AutoTether')
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true' | Out-Null
    Start-Sleep 15
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    $d = Dump
    Check 'USB accessory mode (wired Android Auto): joined by itself, no dialog, proxy serving' `
        ($dump -match 'car hotspot \(wired Android Auto\): joined' -and $d -notmatch 'package="com\.android\.settings"') "$dump`n$(Sh 'logcat -d -s AutoTether')`nprocess: '$(Sh "pidof $Pkg")'`nprefs: $(Sh "cat /data/data/$Pkg/shared_prefs/autotether.xml")`nscreen: $([regex]::Matches($d, 'text="[^"]+"') -join ' ')"
    Proxy-Up
    Check 'and the car uses it' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'mobile data stays the default network while joined' ((Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile")
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false' | Out-Null
    Start-Sleep 5
    Check 'unplugged (accessory mode ends): the proxy stops, Android leaves the hotspot' ((Services) -notcontains 'ProxyService' -and (NetId 'WIFI') -eq '') "$(Nets)`n$(Sh 'logcat -d -s AutoTether')"
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true' | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt 45 -and -not ((Adb shell "dumpsys activity service $Pkg/.ProxyService") -match 'hotspot \(wired Android Auto\): joined')) { Start-Sleep 2 }
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    Check "plugged in again: joined again ($([int]$sw.Elapsed.TotalSeconds) s)" ($dump -match 'hotspot \(wired Android Auto\): joined') ($dump + "`n" + (Sh 'logcat -d -s AutoTether'))
    Bt 3; Start-Sleep 8
    $f = Footprint
    Check 'car Bluetooth gone: hotspot let go, the process ends, nothing left (no USB receiver either)' ((NetId 'WIFI') -eq '' -and (Zero $f)) (($f | Out-String) + (Nets))
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false' | Out-Null

    # ---- wired Android Auto, the default way: the phone opens a local-only hotspot of its own, named from the code
    $ownName = 'AutoTether-' + (Hmac $plain 'autotether/2 wifi name').Substring(0, 6).ToUpper()
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 2
    Choose-Private
    Check "the screen names the phone's own hotspot, worked out from the code ($ownName)" ((Dump) -match [regex]::Escape($ownName))
    $all = Screen
    Check 'the private hotspot chosen under Advanced: the fold says it is in use, the step''s summary names it' `
        ((Shows $all @('In use: a private hotspot', 'A private hotspot')) -and $all -match '(?m)^Wireless and wired . private hotspot') $all
    Adb shell "pm grant $Pkg android.permission.NEARBY_WIFI_DEVICES" | Out-Null
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 5
    Adb logcat -c | Out-Null
    Bt 2; Start-Sleep 5
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true' | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew(); $dump = ''
    while ($sw.Elapsed.TotalSeconds -lt 40 -and -not (($dump = Adb shell "dumpsys activity service $Pkg/.ProxyService") -match 'listening: \[')) { Start-Sleep 2 }
    $ownLog = Sh 'logcat -d -s AutoTether'
    if ($ownLog -match 'under a name of its own \((\S+), not') {
        # what the Android 16 QPR2 and 17 emulators do: the name from the code is ignored (README, "Wired Android Auto")
        $given = $Matches[1]
        Start-Sleep 65          # past the first retry time: there must be none
        $ownLog = Sh 'logcat -d -s AutoTether'
        Check "USB accessory mode: the phone opens a hotspot by itself (from the background); Android named it $given, not $ownName, so it is closed at once, reported, and not tried again" `
            ($ownLog -match "the phone's hotspot closed" -and ([regex]::Matches($ownLog, "opening the phone's own hotspot")).Count -eq 1 -and (Services) -notcontains 'ProxyService') $ownLog
        Bt 3; Start-Sleep 8
        $f = Footprint
        Check 'car Bluetooth gone: the process ends, nothing left' (Zero $f) ($f | Out-String)
    } else {
        Check 'USB accessory mode: the phone opens its own hotspot by itself (from the background), the proxy serves on it' `
            ($dump -match ("open \(" + [regex]::Escape($ownName) + "\)") -and $dump -match 'listening: \[') "$dump`n$ownLog`n$(Sh 'logcat -d | grep -i -E "softap|localonly|hotspot" | tail -n 30')"
        $ownAddr = [regex]::Match($ownLog, "the phone's hotspot is \S+ (\d+\.\d+\.\d+\.\d+)/").Groups[1].Value
        Check "it listens on the hotspot's address only (${ownAddr}:29080), not on mobile data" ($ownAddr -ne '' -and $dump -match ("listening: \[/" + [regex]::Escape($ownAddr) + ":29080\]")) $dump
        $wifiDump = (Sh "dumpsys wifi | grep -F '$ownName' | head -n 3") + "`n" + (Sh "dumpsys wifi | grep -E 'SecurityType = |Passphrase = ' | head -n 4")
        Check 'Android runs it with that name and WPA2' ($wifiDump -match [regex]::Escape($ownName) -and $wifiDump -match 'SecurityType = 1' -and $wifiDump -match 'Passphrase = <non-empty>') $wifiDump
        Check 'no internet sharing by Android: the phone has no Wi-Fi network, mobile data stays the default' `
            ((NetId 'WIFI') -eq '' -and (Sh 'dumpsys connectivity | grep "Active default network"') -match ": $mobile") (Nets)
        $basic = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("autotether:$code"))
        $r = Sh "(printf 'GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nProxy-Authorization: Basic $basic\r\nConnection: close\r\n\r\n'; sleep 12) | nc -w 15 $ownAddr 29080 | head -n 1"     # (the sleep: nc must not end at the end of its input)
        Check 'a client on the hotspot uses it: http://example.com through the proxy, 200' ($r -match 'HTTP/1\.[01] 200') $r
        $r = Sh "printf 'GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n' | nc -w 15 $ownAddr 29080 | head -n 1"
        Check 'and without the code: 407' ($r -match ' 407') $r
        Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false' | Out-Null
        Start-Sleep 5
        Check 'unplugged: the proxy stops and the hotspot closes' ((Services) -notcontains 'ProxyService' -and (Sh "ip -4 addr | grep -c 'inet $ownAddr/'").Trim() -eq '0') "$(Sh "ip -4 addr")`n$(Sh 'logcat -d -s AutoTether')"
        Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true' | Out-Null
        $sw = [Diagnostics.Stopwatch]::StartNew()
        while ($sw.Elapsed.TotalSeconds -lt 40 -and -not ((Adb shell "dumpsys activity service $Pkg/.ProxyService") -match 'listening: \[')) { Start-Sleep 2 }
        Check 'plugged in again: open again, same name' ((Adb shell "dumpsys activity service $Pkg/.ProxyService") -match ("open \(" + [regex]::Escape($ownName) + "\)"))
        Bt 3; Start-Sleep 8
        $f = Footprint
        Check 'car Bluetooth gone: the hotspot closes, the process ends, nothing left' ((Zero $f) -and (Sh "ip -4 addr | grep -c 'inet $ownAddr/'").Trim() -eq '0') (($f | Out-String) + (Sh 'logcat -d -s AutoTether'))
    }
    Adb shell 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false' | Out-Null
    Sh "$CaptiveOn" | Out-Null      # back to the real internet check (mobile data must validate after the restart below)
    Adb shell "cmd wifi connect-network AndroidWifi open" | Out-Null; Start-Sleep 15

    # ---- wired Android Auto, the phone's ordinary hotspot (MODE_PHONE_HOTSPOT): the Hotspot tile through the accessibility
    #      service, else a notification. (Android's tethering call with "Modify system settings" is not tried: Android 16 refuses it.)
    $Plug = 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected true --ez configured true --ez accessory true'
    $Unplug = 'am broadcast -a android.hardware.usb.action.USB_STATE --ez connected false'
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
    Tap 'Share the phone'
    Check 'the mode is chosen on the screen (stored)' ((Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -match 'name="wiredMode">hotspot<')
    $all = Screen
    Check 'the phone''s hotspot chosen: the hotspot switch and the hotspot settings appear, the car''s hotspot settings do not; no step to add a Quick Settings tile' `
        ((Shows $all @('Allow the hotspot switch', 'Hotspot settings', 'Start it now')) -and (Hides $all @('Set the car')) -and $all -notmatch '(?i)add the hotspot tile|Quick Settings tile') $all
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
    Check 'the user''s own hotspot (on before plugging in): left alone, and left on at unplugging' ($userOn -and (Ap) -eq 'ENABLED' -and (Ours) -ne 'true' -and (Sh 'logcat -d -s AutoTether') -match 'was on already: left alone') "$userOn $(Ap) $(Ours)`n$(Sh 'logcat -d -s AutoTether')"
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
    Choose-Private                   # another way: the phone's local-only hotspot
    Start-Sleep 7
    $acc = (Sh 'settings get secure enabled_accessibility_services')
    Check 'another wired way chosen: the tile switch switches itself off (Android stops keeping the process for it)' `
        (($acc -notmatch 'HotspotTileService') -and (Sh 'logcat -d -s AutoTether') -match 'switching itself off') "$acc`n$(Sh 'logcat -d -s AutoTether')"
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2
    Adb shell 'settings delete secure enabled_accessibility_services; settings put secure accessibility_enabled 0' | Out-Null
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 8      # (the Wi-Fi: a proxy for it outlives the car's Bluetooth)
    Check 'the tile switch off again: Android unbinds the accessibility service, no hotspot receiver left' `
        ((Services) -notcontains 'HotspotTileService' -and (Sh 'dumpsys accessibility | grep -c "AutoTether hotspot switch"').Trim() -eq '0' `
        -and [int](Sh "dumpsys activity broadcasts | sed -n '/Registered Receivers/,/Receiver Resolver Table/p' | grep -c $Pkg").Trim() -eq 0) ((Services) -join ', ')
    # Clean-up: killing the process while the companion device service held it bound leaves Android 16's companion device
    # manager with a binding it no longer unbinds (seen on the Android 16 QPR2 emulator). A new
    # association clears it for the steps that follow.
    Adb shell "cmd companiondevice disassociate 0 $Pkg 02:00:00:00:00:44" | Out-Null; Start-Sleep 3
    Adb shell "am force-stop $Pkg" | Out-Null; Start-Sleep 2
    Adb shell "cmd companiondevice associate 0 $Pkg 02:00:00:00:00:44" | Out-Null
    $script:assoc = [regex]::Match((Adb shell 'cmd companiondevice list 0'), "(\d+) \| $([regex]::Escape($Pkg))").Groups[1].Value
    Adb shell 'cmd wifi set-wifi-enabled enabled' | Out-Null; Start-Sleep 15
    Start-Sleep 5                    # (the wired way is already back to the phone's local-only hotspot, above)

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
    Check 'after an update the wired way chosen before is kept: the private hotspot, under Advanced, shown open and "In use"' `
        ((Shows $all @('In use: a private hotspot', 'A private hotspot')) -and (Adb shell "cat /data/data/$Pkg/shared_prefs/autotether.xml") -match 'name="wiredMode">own<') $all
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 2
    Adb reboot | Out-Null; Start-Sleep 20; Adb wait-for-device | Out-Null; Wait-Boot; Start-Sleep 20
    Adb root | Out-Null; Start-Sleep 3; Adb wait-for-device | Out-Null; Wait-Boot
    Car-Wifi
    $f = Footprint; $svc = (Services) -join ', '; $rec = Sh "dumpsys activity services $Pkg | head -n 40"
    Check 'after a restart of the phone: nothing of AutoTether runs' (Zero $f) (($f | Out-String) + "services: $svc`n$rec")
    Adb logcat -c | Out-Null; Bt 2; Start-Sleep 5
    $dump = Adb shell "dumpsys activity service $Pkg/.ProxyService"
    Check 'after a restart the car still starts it (no boot receiver needed)' ((Services) -contains 'ProxyService' -and $dump -match 'mobile data') $dump
    Proxy-Up
    Check 'and it carries traffic' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@127.0.0.1:29180", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Bt 3; Adb shell 'cmd wifi set-wifi-enabled disabled' | Out-Null; Start-Sleep 6

    Check 'uninstall' ((Adb uninstall $Pkg) -match 'Success')
    $sw = [Diagnostics.Stopwatch]::StartNew()      # Android removes it shortly after the package
    while (($l = Adb shell 'cmd companiondevice list 0') -match [regex]::Escape($Pkg) -and $sw.Elapsed.TotalSeconds -lt 20) { Start-Sleep 2 }
    Check 'uninstall removes the association' ($l -notmatch [regex]::Escape($Pkg)) $l
} finally {
    if (-not $Keep) {
        $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
        & $adb -s $serial emu kill 2>&1 | Out-Null; Start-Sleep 5
        if (-not $emu.HasExited) { Stop-Process -Id $emu.Id -Force }
        & $adb kill-server 2>&1 | Out-Null
        $ErrorActionPreference = $old
        Start-Sleep 3; Remove-Item -LiteralPath $run -Recurse -Force -ErrorAction SilentlyContinue
    } else { Write-Host "kept: $serial (adb server $AdbPort), $run" }
}
Write-Host ("{0} failed" -f $failed)
if ($failed) { exit 1 }
