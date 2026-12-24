#requires -Version 5.1
<#
.SYNOPSIS
  Tries the car app on a throwaway emulator (Android 11 by default, as many head units run), with its own emulator
  port and its own adb server (defaults 5660 and 5149, clear of the ports other work uses). Created here, deleted at
  the end (-Keep keeps it). About 10 minutes.

      .\tests\emulator.ps1                     (writes dist\autotether-car-<version>.emulator.txt and .log)

  How the car and the phone are played:
   - the head unit's hotspot: the app's test setting "testHotspot" = 10.0.2.15/24 (the emulator's own network; an
     emulator has no hotspot). The phone is on it as 10.0.2.2, which is this laptop;
   - the phone: tests\PhoneSim.java, the phone app's own proxy core (..\..\app\src: ProxyServer, Auth, Codes) on
     127.0.0.1:29080 of this laptop, so the app's /24 probe finds it at 10.0.2.2:29080. Later a second one on 29180
     that only announces itself (UDP to the emulator's 29081, through the emulator's UDP redirect);
   - the internet: names ending in ".test" resolve on the phone's side to three small services on this laptop
     (web, a 5 MB download, an echo); example.com is also fetched for real;
   - the head unit's apps: the emulator's shell (uid 2000, inside the VPN), with toybox nc and ping, and for the 5 MB
     download Download.java (built here into a dex, run with app_process).
  Nothing runs as root on the emulator. Only the emulator and the processes this script started are stopped.
#>
param(
    [string]$Apk,
    [string]$SdkRoot = 'D:\Android\sdk-extra',
    [string]$Image = 'system-images\android-30\google_apis\x86_64',
    [int]$EmuPort = 5660,
    [int]$AdbPort = 5149,
    [int]$PhonePort = 29080,
    [int]$AnnounceHostPort = 29181,
    [switch]$Keep
)
$ErrorActionPreference = 'Stop'
$here = Split-Path $PSScriptRoot -Parent
$gradle = Get-Content -Raw (Join-Path $here 'android\app\build.gradle')
$Pkg = [regex]::Match($gradle, "appPackage\s*=\s*'([^']+)'").Groups[1].Value
$version = [regex]::Match($gradle, "appVersionName\s*=\s*'([^']+)'").Groups[1].Value
if (-not $Apk) { $Apk = Join-Path $here "dist\autotether-car-$version.apk" }
if (-not (Test-Path -LiteralPath $Apk)) { throw "No ${Apk}: run .\build.ps1 first" }
$java = (Get-Content -Raw (Join-Path $here 'local.json') | ConvertFrom-Json).java
$mainSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
if (-not (Test-Path (Join-Path $SdkRoot $Image))) { throw "No $Image in $SdkRoot" }
$emulator = Join-Path $SdkRoot 'emulator\emulator.exe'
$adb = Join-Path $mainSdk 'platform-tools\adb.exe'
$apiLevel = [regex]::Match($Image, 'android-(\d+)').Groups[1].Value

# ---- ports: ours only, and free
foreach ($p in @($EmuPort, ($EmuPort + 1), $AdbPort, $PhonePort, ($PhonePort + 100))) {
    if ($p -in 5566, 5046, 5041) { throw "port $p is reserved for other work" }
    if (Get-NetTCPConnection -LocalPort $p -ErrorAction SilentlyContinue | Where-Object State -ne TimeWait) { throw "TCP port $p is in use" }
}
if (Get-NetUDPEndpoint -LocalPort $AnnounceHostPort -ErrorAction SilentlyContinue) { throw "UDP port $AnnounceHostPort is in use" }

$base = if (Test-Path 'D:\') { 'D:\Temp\autotether-car-emu' } else { Join-Path $env:TEMP 'autotether-car-emu' }
$run = Join-Path $base ([guid]::NewGuid().ToString('N').Substring(0, 8))
$avdHome = Join-Path $run 'avd'; $avd = "autotether_car_api$apiLevel"
New-Item -ItemType Directory -Force "$avdHome\$avd.avd", "$run\tmp", "$run\classes" | Out-Null
@('avd.ini.encoding=UTF-8', "path=$avdHome\$avd.avd", "target=android-$apiLevel") | Set-Content -Encoding ascii "$avdHome\$avd.ini"
@('avd.ini.encoding=UTF-8', 'abi.type=x86_64', 'hw.cpu.arch=x86_64', 'hw.cpu.ncore=4', 'hw.ramSize=3072', 'disk.dataPartition.size=3G',
  'hw.lcd.width=1920', 'hw.lcd.height=1080', 'hw.lcd.density=160', "image.sysdir.1=$Image\", 'tag.id=google_apis', "target=android-$apiLevel") |
    Set-Content -Encoding ascii "$avdHome\$avd.avd\config.ini"

$serial = "emulator-$EmuPort"
$env:ANDROID_ADB_SERVER_PORT = "$AdbPort"; $env:ADB_MDNS_AUTO_CONNECT = '0'
$env:ANDROID_SDK_ROOT = $SdkRoot; $env:ANDROID_AVD_HOME = $avdHome; $env:ANDROID_TMP = "$run\tmp"
$report = Join-Path $here "dist\autotether-car-$version.emulator.txt"
$logFile = Join-Path $here "dist\autotether-car-$version.emulator.log"
$lines = New-Object System.Collections.Generic.List[string]
function Say([string]$t) { Write-Host $t; $lines.Add($t) }

$failed = 0
function Check([string]$Name, [bool]$Ok, [string]$Detail = '') {
    if (-not $Ok) { $script:failed++ }
    Say ("{0}  {1}{2}" -f $(if ($Ok) { 'PASS' } else { 'FAIL' }), $Name, $(if ($Detail -and -not $Ok) { "`n      $($Detail -replace "`n", "`n      ")" } else { '' }))
}
function Adb { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & $adb -s $serial @args 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
function Sh([string]$Command) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = $Command | & $adb -s $serial shell 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }
    return ($o -join "`n") }
function Wait-Boot { $sw = [Diagnostics.Stopwatch]::StartNew()
    while ((Adb shell getprop sys.boot_completed).Trim() -ne '1') { if ($sw.Elapsed.TotalMinutes -gt 8) { throw 'the emulator did not come up' }; Start-Sleep 3 } }
function Wait-Until([scriptblock]$Cond, [int]$Seconds) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $Seconds) { try { if (& $Cond) { return $true } } catch { }; Start-Sleep 2 }
    return $false
}
function App {
    $o = Adb shell "am broadcast -n $Pkg/dev.autotether.car.DebugReceiver -a autotether.debug.STATUS"
    $i = $o.IndexOf('data="'); if ($i -lt 0) { return $null }
    $j = $o.Substring($i + 6); $j = $j.Substring(0, $j.LastIndexOf('"'))
    try { return $j | ConvertFrom-Json } catch { return $null }
}
function App-Set([string]$Extras) { Sh "am broadcast -n $Pkg/dev.autotether.car.DebugReceiver -a autotether.debug.SET $Extras" | Out-Null; Start-Sleep 1 }   # (through stdin: quotes such as "" reach the device as typed)
function Dump {      # (again when uiautomator finds no idle moment: the status card changes every second)
    for ($i = 0; $i -lt 6; $i++) {
        $d = Adb shell 'rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml'
        # a slow test machine: Android's "isn't responding" dialog over the app is answered "Wait", and the screen read again
        $w = [regex]::Match($d, 'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
        if ($d -match 't responding' -and $w.Success) {
            Adb shell input tap ([int](([int]$w.Groups[1].Value + [int]$w.Groups[3].Value) / 2)) ([int](([int]$w.Groups[2].Value + [int]$w.Groups[4].Value) / 2)) | Out-Null
            Start-Sleep 2; continue
        }
        if ($d -match '</hierarchy>') { return $d }; Start-Sleep 1
    }
    return $d
}
function Type-Digits([string]$Digits) {      # into the digits field, checked (a slow emulator can drop a key), typed again if not
    Tap '6 digits' -Exact
    for ($i = 0; $i -lt 3; $i++) {
        Adb shell "input text $Digits" | Out-Null; Start-Sleep 1
        if ((Dump) -match ('text="' + $Digits + '"')) { return }
        Adb shell 'input keyevent KEYCODE_MOVE_END; for k in 1 2 3 4 5 6 7 8; do input keyevent KEYCODE_DEL; done' | Out-Null
    }
}
function Top { for ($i = 0; $i -lt 3; $i++) { Adb shell 'input swipe 700 100 700 1000 150' | Out-Null }; Start-Sleep 1 }      # (from a spot that is no button: where the page cannot scroll, a swipe is a tap)
function Texts {      # every text on the screen, scrolled through top to bottom (views that are gone are not there)
    Top
    $all = ''
    for ($i = 0; $i -lt 5; $i++) { $all += (Dump); Adb shell 'input swipe 700 950 700 350 600' | Out-Null; Start-Sleep 1 }
    Top
    return (([regex]::Matches($all, 'text=(?:"([^"]+)"|''([^'']+)'')') | ForEach-Object { [Net.WebUtility]::HtmlDecode($_.Groups[1].Value + $_.Groups[2].Value) } | Select-Object -Unique) -join "`n")
}
function Shows([string]$All, [string[]]$T) { foreach ($x in $T) { if ($All -notmatch ('(?m)^' + [regex]::Escape($x))) { return $false } }; return $true }
function Hides([string]$All, [string[]]$T) { foreach ($x in $T) { if ($All -match ('(?m)^' + [regex]::Escape($x))) { return $false } }; return $true }
function Tap([string]$Text, [switch]$Exact) {      # scrolls (down, then back up) until the text is in view
    $end = if ($Exact) { '"' } else { '[^"]*"' }
    $pattern = 'text="' + [regex]::Escape($Text) + $end + '[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $m = [regex]::Match((Dump), $pattern)
    for ($i = 0; -not $m.Success -and $i -lt 11; $i++) {
        if ($i -lt 5) { Adb shell 'input swipe 700 950 700 350 600' | Out-Null } else { Adb shell 'input swipe 700 100 700 1000 300' | Out-Null }
        Start-Sleep 1
        $m = [regex]::Match((Dump), $pattern)
    }
    if (-not $m.Success) { $seen = ([regex]::Matches((Dump), 'text="([^"]+)"') | ForEach-Object { $_.Groups[1].Value }) -join ' | '; throw "nothing on the screen says '$Text' (it shows: $seen)" }
    Adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null
    Start-Sleep 2
}
function HttpProxy { return (Sh 'settings get global http_proxy').Trim() }
function Log { return Adb shell 'logcat -d -s AutoTether:I' }
function Services { return @([regex]::Matches((Adb shell "dumpsys activity services $Pkg"), 'ServiceRecord\{\S+ u0 \S+/\.(\S+)\}') | ForEach-Object { $_.Groups[1].Value }) }

# ---- the pretend phone
& (Join-Path $java 'bin\javac.exe') -encoding UTF-8 -d "$run\classes" (Get-ChildItem (Join-Path $here '..\app\src\dev\autotether\phone') -Filter '*.java' |
    Where-Object { $_.Name -in 'Codes.java', 'Pake.java', 'Auth.java', 'ProxyServer.java' } | ForEach-Object FullName) (Join-Path $PSScriptRoot 'PhoneSim.java')
if ($LASTEXITCODE) { throw 'javac failed (PhoneSim)' }
# the download client for the emulator (Download.java), as a dex for app_process
$d8 = (Get-ChildItem (Join-Path $mainSdk 'build-tools\*\d8.bat') | Sort-Object { [version](($_.Directory.Name -replace '[^\d.]', '') + '.0') } | Select-Object -Last 1).FullName
New-Item -ItemType Directory -Force "$run\dl" | Out-Null
& (Join-Path $java 'bin\javac.exe') --release 8 -Xlint:-options -encoding UTF-8 -d "$run\dl" (Join-Path $PSScriptRoot 'Download.java')
if ($LASTEXITCODE) { throw 'javac failed (Download)' }
& $d8 --output "$run\dl" "$run\dl\Download.class"
if ($LASTEXITCODE -or -not (Test-Path "$run\dl\classes.dex")) { throw 'd8 failed (Download)' }
$dex = "$run\dl\classes.dex"
$code = '0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0'      # a pairing key, set over ADB where pairing is not the point
$phones = @()
function Start-Phone([int]$Port, [int]$Announce = 0, [string]$Digits = '') {
    $out = "$run\phone-$Port-$([guid]::NewGuid().ToString('N').Substring(0, 4)).txt"
    $p = Start-Process (Join-Path $java 'bin\java.exe') -PassThru -WindowStyle Hidden -RedirectStandardOutput $out -RedirectStandardError "$out.err" `
        -ArgumentList (@('-cp', "`"$run\classes`"", 'dev.autotether.phone.PhoneSim', $Port, $(if ($Digits) { '-' } else { $code }), $Announce, $Port) + @($Digits | Where-Object { $_ }))
    $script:phones += $p
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while (-not ((Get-Content -Raw -ErrorAction SilentlyContinue $out) -match 'serving')) { if ($sw.Elapsed.TotalSeconds -gt 20) { throw "the pretend phone did not start: $(Get-Content -Raw "$out.err")" }; Start-Sleep 1 }
    $m = [regex]::Match((Get-Content -Raw $out), 'services web=(\d+) big=(\d+) echo=(\d+)')
    return [pscustomobject]@{ proc = $p; out = $out; web = [int]$m.Groups[1].Value; big = [int]$m.Groups[2].Value; echo = [int]$m.Groups[3].Value }
}
function Hosts($Phone) { return @(Get-Content $Phone.out | Where-Object { $_ -like 'host *' }) }
function Stop-Phone($Phone) { if (-not $Phone.proc.HasExited) { Stop-Process -Id $Phone.proc.Id -Force }; Start-Sleep 1 }

Say "AutoTether car app emulator check, $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
Say "apk  $Apk  sha256 $((Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash.ToLower())"
$keepTemp = $env:TEMP, $env:TMP; $env:TEMP = "$run\tmp"; $env:TMP = "$run\tmp"
$emu = Start-Process $emulator -PassThru -WindowStyle Hidden -ArgumentList "-avd $avd -no-window -no-audio -no-boot-anim -no-snapshot -port $EmuPort -gpu swiftshader_indirect"
$env:TEMP, $env:TMP = $keepTemp
try {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
    Wait-Boot
    Say "device  Android $((Adb shell getprop ro.build.version.release).Trim()) (API $apiLevel), shell uid $((Sh 'id -u').Trim())"
    Check 'install' ((Adb install -r $Apk) -match 'Success')
    $nc = (Sh 'which nc; which ping').Trim()
    Say "tools on the emulator: $($nc -replace "`n", ', ')"

    Say '-- the screen: the setup steps, and only what applies'
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3
    $t = Texts
    $aapt = (Get-ChildItem (Join-Path $mainSdk 'build-tools\*\aapt2.exe') | Sort-Object FullName | Select-Object -Last 1).FullName
    $label = [regex]::Match(((& $aapt dump badging $Apk) -join "`n"), "application-label:'([^']*)'").Groups[1].Value
    Check 'the name is AutoTether, in plain words: "Your phone''s internet, in this car"; no "head unit" on the screen' `
        ((Shows $t @('AutoTether', "Your phone's internet, in this car")) -and $t -notmatch '(?i)head unit|AutoTether Car') $t
    Check 'first run, off: only the header, "Off" and the switch (no steps, no choices, no Advanced)' `
        ((Shows $t @('Off', 'Switch on to use', 'Use the phone')) -and (Hides $t @('Pair with the phone', 'VPN', 'Wireless Android Auto', 'Advanced', 'How the phone connects', 'Look again'))) $t
    Tap 'Use the phone'
    $t = Texts
    $nums = @($t -split "`n" | Where-Object { $_ -in '1', '2', '3' })
    Check 'switched on: the three steps appear together, numbered 1, 2, 3; step 1 (pairing with the phone, 6 digits) is the next one' `
        ((Shows $t @('Finish setup', 'Pair with the phone', '6 digits', 'Pair', 'On the phone: AutoTether', 'How this car uses it', 'How the phone connects', 'Advanced')) -and (Hides $t @('Forget the pairing')) -and ($nums -join ',') -eq '1,2,3') "$($nums -join ',')`n$t"
    Check 'VPN and wireless Android Auto ticked (both recommended); wired not ticked, so its ways stay hidden' `
        ((Shows $t @('VPN', 'Recommended', 'Wireless Android Auto', 'Wired Android Auto', 'Tick one or both')) -and (Hides $t @('Join the phone', 'This car', 'With the cable')) -and (App).wireless -and -not (App).wired) $t
    Check 'VPN chosen: "Allow VPN" shows; hidden until relevant: the system proxy''s ADB command, the hotspot''s "Allow" and "Turn it on now", the log' `
        ((Shows $t @('Allow VPN')) -and (Hides $t @('adb shell', 'Turn it on now', 'Saved Wi-Fi', "AutoTether $version"))) $t
    # pairing for real: the pretend phone has pairing open with 482913 (as after "Pair with the car app" on the phone)
    # no hotspot and no Android Auto: the car looks on the Wi-Fi it is a client of (the home Wi-Fi case: here a pretend
    # one, 10.0.2.0/24, where the pretend phone is 10.0.2.2)
    $pp = Start-Phone $PhonePort 0 '482913'
    App-Set '--es testLan 10.0.2.15/24'      # (the emulator's own Wi-Fi does not stay connected on API 30: a pretend one, as testHotspot)
    # (Enter: the keyboard's Done pairs too)
    try { Type-Digits '000000'; Adb shell 'input keyevent 66' | Out-Null } catch { Say "      (typing the digits: $_)" }
    $ok = Wait-Until { (App).pair -eq 'wrong' -and (Get-Content -Raw $pp.out) -match 'tries left' } 40      # (the pretend phone's log can come a moment later)
    $t = Texts
    Check 'pairing, other digits typed: "did not match", not paired, the phone counted one try' ($ok -and (Shows $t @('The digits did not match')) -and -not (App).codeSet `
        -and (Get-Content -Raw $pp.out) -match 'pairing: the car sent its share \(2 tries left\)' -and (Get-Content -Raw $pp.out) -notmatch '(?m)^paired') "$((App) | ConvertTo-Json -Compress)`n$t`n$(Get-Content -Raw $pp.out)"
    try { Type-Digits '482913'; Tap 'Pair' -Exact } catch { Say "      (typing the digits: $_)" }
    $ok = Wait-Until { (App).codeSet } 40
    $paired = [regex]::Match((Get-Content -Raw $pp.out), '(?m)^paired ([0-9a-f]{64})').Groups[1].Value
    $t = Texts
    Check 'pairing, the right digits: paired (both sides have the same new key), step 1 done and folded, its number kept' `
        ($ok -and $paired -ne '' -and (Shows $t @('Paired with the phone')) -and (Hides $t @('On the phone: AutoTether', 'The digits did not match')) -and ($t -split "`n") -contains '1') "$((App) | ConvertTo-Json -Compress)`n$t`n$(Get-Content -Raw $pp.out)"
    Check 'pairing went over this car''s Wi-Fi (no hotspot, no Android Auto: the home Wi-Fi case)' ((Log) -match 'pairing: looking for the phone with pairing open on the Wi-Fi' -and (Log) -notmatch 'pairing: looking for the phone with pairing open on the link') (Log)
    App-Set '--es testLan ""'      # (the rest as before: the hotspot played by the test setting)
    App-Set '--es testHotspot 10.0.2.15/24'
    Adb shell "appops set $Pkg ACTIVATE_VPN allow" | Out-Null       # what the user's "OK" in Android's VPN dialog records
    App-Set '--ez retry true'
    $ok = Wait-Until { $s = App; $s.loggedIn -or $s.connected } 90
    Check 'and with that key the car finds the phone (its proof checked) and logs in' $ok "$((App) | ConvertTo-Json -Compress)`n$(Get-Content -Raw $pp.out)"
    Adb shell "appops set $Pkg ACTIVATE_VPN default" | Out-Null
    App-Set '--es testHotspot ""'
    Stop-Phone $pp
    Tap 'Paired with the phone'
    Tap 'Forget the pairing'
    $t = (Dump)
    Check '"Forget the pairing" asks first, in a dialog drawn at the screen''s scale' ($t -match 'Forget the pairing\?' -and $t -match 'text="Cancel"') $t
    Tap 'Cancel' -Exact
    Check 'Cancel keeps the pairing' (App).codeSet
    Tap 'System proxy' -Exact
    $t = Texts
    Check 'system proxy chosen: its ADB command appears, "Allow VPN" goes' ((Shows $t @('adb shell pm grant', 'This mode writes')) -and (Hides $t @('Allow VPN'))) $t
    Tap 'VPN' -Exact
    Check 'VPN again: the command goes, "Allow VPN" is back' ((Hides (Texts) @('adb shell pm grant')) -and (Shows (Texts) @('Allow VPN')))
    Tap 'Wired Android Auto'
    $t = Texts
    $s = App
    Check 'wired ticked as well: both ticked; its two main ways appear, joining the phone''s hotspot chosen (the default, recommended); the private hotspot folded away under Advanced' `
        ((Shows $t @('With the cable', 'Join the phone', "This car's own hotspot", 'More ways for the cable', 'Wireless and wired', 'Wi-Fi settings', 'Now: not on the phone')) -and (Hides $t @('A private hotspot', 'Saved Wi-Fi')) -and $t -match '(?m)^Wireless and wired . the phone.s hotspot' `
         -and $s.wireless -and $s.wired -and $s.wiredWay -eq 'phone' -and -not $s.privateOn -and -not $s.hotspotOn) "$($s | ConvertTo-Json -Compress)`n$t"
    Tap "This car's own hotspot"
    $t = Texts
    Check 'this car''s own hotspot chosen: "Allow", its ADB command and "Turn it on now" appear' ((Shows $t @('adb shell appops', 'Turn it on now', 'If it cannot')) -and (App).hotspotOn -and -not (App).privateOn) $t
    Tap 'More ways for the cable'
    Tap 'A private hotspot'
    $ok = Wait-Until { (App).phoneWifiResult -match 'added|kept' } 20
    $t = Texts
    Check 'Advanced opened, the private hotspot chosen: kept as a saved Wi-Fi, "In use" on the fold, the summary says so' `
        ($ok -and (Shows $t @('In use: a private hotspot', 'Saved Wi-Fi: ')) -and (Hides $t @('Turn it on now')) -and $t -match '(?m)^Wireless and wired . private hotspot' -and (App).privateOn -and (App).wiredWay -eq 'private') "$((App) | ConvertTo-Json -Compress)`n$t"
    Tap 'Join the phone'
    $ok = Wait-Until { (App).phoneWifiResult -match 'removed' } 20
    $t = Texts
    Check 'joining the phone''s hotspot chosen instead (one of the three): the private hotspot''s saved Wi-Fi is removed (nothing of its own left for Android to join)' `
        ($ok -and (Hides $t @('Turn it on now', 'adb shell appops', 'Saved Wi-Fi', 'In use')) -and (Shows $t @('Join the phone', 'Wi-Fi settings')) -and (App).wiredWay -eq 'phone' -and -not (App).privateOn) "$((App) | ConvertTo-Json -Compress)`n$t"
    Tap 'Wireless Android Auto'
    $t = Texts
    Check 'wireless unticked: wired only, joining the phone''s hotspot: steps 1 and 2 not needed (the VPN not allowed yet is no step to do), step 3 done' `
        (($t -match '(?m)^Wired . the phone.s hotspot') -and (Shows $t @('Not needed for the phone', 'Waiting for the phone', 'Starts by itself when this car joins the phone')) -and (Hides $t @('Finish setup')) -and -not (App).wireless -and (App).wired) $t
    Tap 'Wired Android Auto'
    $t = Texts
    Check 'nothing ticked: the wired ways go, step 3 says to tick one, the status card asks to finish it' `
        ((Shows $t @('Tick at least one', 'Finish setup')) -and (Hides $t @('With the cable', 'Join the phone')) -and -not (App).wired) $t
    Tap 'Wireless Android Auto'
    Check 'wireless ticked again' ((App).wireless -and -not (App).wired -and (Shows (Texts) @('Wireless')))
    Tap 'Advanced'
    Check 'Advanced opens on a tap (the version, the log)' (Shows (Texts) @("AutoTether $version for the car")) (Texts)
    Tap 'Advanced'
    Tap 'Use the phone'
    $t = Texts
    Check 'switched off again: back to the header, "Off" and the switch only' ((Shows $t @('Off', 'Use the phone')) -and (Hides $t @('Pair with the phone', 'Wireless Android Auto', 'Advanced'))) $t
    Check "the launcher label is AutoTether ($label)" ($label -eq 'AutoTether')
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1

    Say '-- VPN mode: the phone found by the probe of the hotspot''s subnet'
    $a = Start-Phone $PhonePort
    Check 'before it is switched on: no service' (-not (App).service)
    App-Set "--es code $code --es testHotspot 10.0.2.15/24 --es kind vpn --ez on true"
    $ok = Wait-Until { (App).state -eq 'needs-consent' } 30
    Check 'on, kind VPN, not allowed yet: "needs-consent", nothing started' ($ok -and -not (App).vpn.up) "$((App) | ConvertTo-Json -Compress)"
    Adb shell "appops set $Pkg ACTIVATE_VPN allow" | Out-Null       # what the user's "OK" in Android's VPN dialog records
    App-Set '--ez retry true'
    $ok = Wait-Until { $s = App; $s.connected -and $s.vpn.up } 90
    $s = App
    $why = if ($ok) { '' } else {      # what the emulator itself sees (a pretend phone the probe cannot reach was seen now and then)
        "$($s | ConvertTo-Json -Compress -Depth 4)`nfrom the emulator's shell: " + (Sh "printf 'GET /autotether/hello?cn=00112233445566778899aabbccddeeff HTTP/1.1\r\nConnection: close\r\n\r\n' | nc -w 3 10.0.2.2 $PhonePort | head -n 1") +
        "`n$(Sh 'dumpsys connectivity | grep -E ''Active default network|^  NetworkAgentInfo'' | cut -c1-160')`nthe pretend phone: $((Get-Content $a.out -Tail 5) -join ' | ')`nlog: $((Log) -join "`n")" }
    Check 'allowed: the phone found by the probe, its proof checked, logged in, VPN up' ($ok -and $s.phone -eq "10.0.2.2:$PhonePort" -and (Log) -match 'the probe') $why
    Say "      underlying network: $($s.vpn.underlying); $($s.vpn.routes)"
    Check 'the VPN is a network Android knows' ((Sh 'dumpsys connectivity | grep -c "VPN CONNECTED"').Trim() -ne '0' -or (Sh 'dumpsys connectivity') -match 'type: VPN\[\], state: CONNECTED') ''

    $ping = Sh 'ping -c 1 -W 1 web.test 2>&1 | head -1'
    Check "a name resolves to a fake address in the VPN's pool ($($ping.Trim()))" ($ping -match '\((198\.19\.\d+\.\d+)\)')
    $r = Sh "printf 'GET /hello HTTP/1.0\r\nHost: web.test\r\n\r\n' | nc -w 10 web.test $($a.web)"
    Check 'HTTP through the VPN and the phone: the right answer' ($r -match 'autotether-e2e-ok') $r
    Check 'the name went to the phone (the phone resolved it)' ((Hosts $a) -contains 'host web.test') ((Hosts $a) -join ', ')
    # The 5 MB download, 4 times. What is checked is the car app's part: every byte it read from the phone was taken
    # by the app, in order, and the connection ended normally (its own count, "recent" in the status, against what
    # the app read). Whether all 5 MB reached the car app from the laptop is the emulator's network, not the app: on
    # this test machine the emulator's link to the laptop (10.0.2.2) itself loses a few bytes near the end of a long
    # transfer, also on a connection that does not go through AutoTether at all. So that is shown,
    # with the same download outside the VPN next to it, and not counted. (Before 0.5.3 the test used toybox nc,
    # which itself lost what was unread when the FIN came: see Download.java.)
    $dl = Adb push $dex /data/local/tmp/download.dex
    for ($k = 1; $k -le 4; $k++) {
        $sw = [Diagnostics.Stopwatch]::StartNew()
        $r = (Sh "CLASSPATH=/data/local/tmp/download.dex app_process / Download big.test $($a.big) 2>&1").Trim()
        $secs = [math]::Max(0.1, $sw.Elapsed.TotalSeconds)
        $got = [regex]::Match($r, 'read (\d+) first-difference (-?\d+) end (\S+)')
        $n = if ($got.Success) { [long]$got.Groups[1].Value } else { -1 }
        $line = $null
        Wait-Until { $script:line = @((App).vpn.recent | Where-Object { $_ -like "big.test:$($a.big):*" }) | Select-Object -Last 1; [bool]$script:line } 10 | Out-Null
        $rec = [regex]::Match("$line", ': (\d+) bytes from the phone, (\d+) taken by the app, (.+)$')
        $from = if ($rec.Success) { [long]$rec.Groups[1].Value } else { -2 }; $taken = if ($rec.Success) { [long]$rec.Groups[2].Value } else { -3 }
        Check ("the 5 MB download through the VPN, try {0}: every byte the car app got from the phone went to the app ({1:N0} from the phone, {2:N0} taken, {3:N0} read; {4:N1} s, {5:N1} MB/s)" -f $k, $from, $taken, $n, $secs, ($n / 1MB / $secs)) `
            ($rec.Success -and $from -eq $taken -and $taken -eq $n -and $got.Groups[3].Value -eq 'eof' -and $rec.Groups[3].Value -eq 'ended' -and $from -gt 5000000) "$r`n$line`n$dl"
        $direct = (Sh "CLASSPATH=/data/local/tmp/download.dex app_process / Download 10.0.2.2 $($a.big) 2>&1").Trim()
        Say ("      note: from the laptop to the car app {0} of 5,242,880 bytes{1}; the same download outside the VPN (the emulator's own link only): {2}" -f $from,
            $(if ($got.Success -and $got.Groups[2].Value -ne '-1') { ", first difference at $($got.Groups[2].Value)" } else { '' }), $direct)
    }
    $r = Sh "(echo hello-car; sleep 2) | nc -w 5 echo.test $($a.echo)"
    Check 'both ways (echo in upper case)' ($r -match 'HELLO-CAR') $r
    $r = Sh "(printf 'HEAD / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n'; sleep 8) | nc -w 15 example.com 80"
    Check 'a real site (example.com) through the phone' ($r -match '^HTTP/1\.\d \d{3}') "$r; the phone's log: $((Get-Content $a.out | Select-Object -Last 6) -join ' | ')"
    $before = (Hosts $a).Count
    $r = Sh "printf 'GET /hello HTTP/1.0\r\n\r\n' | nc -w 10 10.0.2.2 $($a.web)"
    Check 'the hotspot''s subnet stays out of the VPN (10.0.2.2 reached directly, not through the phone)' ($r -match 'autotether-e2e-ok' -and (Hosts $a).Count -eq $before) "$r; hosts $before -> $((Hosts $a).Count)"
    $q = Sh 'ping -c 1 -W 2 1.1.1.1 >/dev/null 2>&1; echo $?'
    Check 'ICMP is not carried (ping 1.1.1.1 gets no answer)' ($q.Trim() -ne '0')

    Say '-- the phone goes, another one announces itself'
    Stop-Phone $a
    $ok = Wait-Until { $s = App; -not $s.connected -and -not $s.vpn.up } 90
    Check 'the phone gone: VPN down, looking again, the status says why' ($ok -and (App).lastError -match 'no longer answers') "$((App) | ConvertTo-Json -Compress -Depth 4)"
    Adb emu redir add "udp:$($AnnounceHostPort):29081" | Out-Null
    $b = Start-Phone ($PhonePort + 100) $AnnounceHostPort
    $ok = Wait-Until { $s = App; $s.connected -and $s.vpn.up -and $s.phone -eq "10.0.2.2:$($PhonePort + 100)" } 60
    Check 'a phone on another port found by its announce only (UDP 29081), logged in, VPN up again' ($ok -and (Log) -match 'its announce') "$((App) | ConvertTo-Json -Compress -Depth 4)"
    $r = Sh "printf 'GET /hello HTTP/1.0\r\n\r\n' | nc -w 10 web.test $($b.web)"
    Check 'HTTP through the new phone' ($r -match 'autotether-e2e-ok') $r
    $ann = Sh "echo 'autotether/2 announce 10.0.2.2 29999 1 0000' | timeout 3 nc -u 10.0.2.15 29081"     # (toybox nc -u does not end by itself)
    Start-Sleep 2
    Check 'an announce with a wrong mac is not taken' ((Log) -match 'was not taken' -and (App).phone -eq "10.0.2.2:$($PhonePort + 100)")

    Say '-- a restart of the head unit'
    Stop-Phone $b
    $a = Start-Phone $PhonePort
    Adb reboot | Out-Null
    Start-Sleep 10
    Adb wait-for-device | Out-Null
    Wait-Boot
    $ok = Wait-Until { $s = App; $s.service -and $s.connected -and $s.vpn.up } 120
    Check 'after a restart: started at boot by itself, the phone found, VPN up (the VPN allowance kept)' $ok "$((App) | ConvertTo-Json -Compress -Depth 4)"
    $r = Sh "printf 'GET /hello HTTP/1.0\r\n\r\n' | nc -w 10 web.test $($a.web)"
    Check 'HTTP through the VPN after the restart' ($r -match 'autotether-e2e-ok') $r

    Say '-- System proxy mode'
    App-Set '--es kind system'
    $ok = Wait-Until { (App).state -eq 'needs-grant' } 30
    Check 'kind "system" without WRITE_SECURE_SETTINGS: "needs-grant", VPN down, no proxy set' ($ok -and -not (App).vpn.up -and (HttpProxy) -in 'null', ':0', '') "$((App) | ConvertTo-Json -Compress -Depth 4); http_proxy $(HttpProxy)"
    Adb shell "pm grant $Pkg android.permission.WRITE_SECURE_SETTINGS" | Out-Null
    App-Set '--ez retry true'
    $ok = Wait-Until { (App).connected -and (HttpProxy) -eq "10.0.2.2:$PhonePort" } 90
    Check 'granted: logged in, Android''s http_proxy set to the phone, no VPN' ($ok -and -not (App).vpn.up) "$((App) | ConvertTo-Json -Compress -Depth 4); http_proxy $(HttpProxy)"
    Stop-Phone $a
    $ok = Wait-Until { -not (App).connected -and (HttpProxy) -in ':0', 'null', '' } 90
    Check 'the phone gone: http_proxy cleared (":0")' $ok "http_proxy $(HttpProxy)"
    $a = Start-Phone $PhonePort
    App-Set '--ez retry true'
    $ok = Wait-Until { (HttpProxy) -eq "10.0.2.2:$PhonePort" } 90
    Check 'the phone back: set again' $ok "http_proxy $(HttpProxy)"
    App-Set '--ez on false'
    $ok = Wait-Until { (HttpProxy) -in ':0', 'null', '' -and -not (App).service } 30
    Check 'switched off: http_proxy cleared, the service ended' $ok "http_proxy $(HttpProxy); $((App) | ConvertTo-Json -Compress)"
    Stop-Phone $a
    Sh 'settings put global http_proxy 10.0.2.99:29080' | Out-Null
    App-Set '--ez on true'
    $ok = Wait-Until { (App).service -and (HttpProxy) -eq ':0' } 30
    Check 'a proxy of its own left by a crash (port 29080) is cleared when the app starts' $ok "http_proxy $(HttpProxy)"
    App-Set '--ez on false'
    Start-Sleep 2
    Sh 'settings put global http_proxy proxy.example:8080' | Out-Null
    App-Set '--ez on true'
    Start-Sleep 8
    Check 'someone else''s proxy is never cleared' ((HttpProxy) -eq 'proxy.example:8080') "http_proxy $(HttpProxy)"
    App-Set '--ez on false'
    Start-Sleep 2
    Check 'someone else''s proxy is not cleared at switching off either' ((HttpProxy) -eq 'proxy.example:8080') "http_proxy $(HttpProxy)"
    Sh 'settings put global http_proxy :0' | Out-Null

    Say '-- what runs when there is nothing to do'
    Check 'switched off: no service of the app' ((Services).Count -eq 0) ((Services) -join ', ')
    App-Set '--es kind vpn --es testHotspot "" --ez on true'
    $ok = Wait-Until { (App).state -eq 'no-hotspot' } 30
    $s = App
    Check 'on, no hotspot: waiting only (no announce listener, no VPN, no phone)' ($ok -and -not $s.announce -and -not $s.vpn.up -and -not $s.phoneFound) "$($s | ConvertTo-Json -Compress -Depth 4)"
    $threads = (Sh "ps -T -p `$(pidof $Pkg) | wc -l").Trim()
    Say "      threads of the app's process while waiting: $threads"

    Say '-- wireless and wired ticked: each session as the link really is'
    App-Set '--es testHotspot 10.0.2.15/24 --ez wireless false --ez wired true --es wiredWay phone'
    Start-Sleep 4
    $s = App
    Check 'wireless not ticked (wired only, joining the phone''s hotspot): this car''s own hotspot is not taken as the link (no probe, no announce listener)' `
        ($s.state -eq 'no-hotspot' -and $s.link -eq '' -and -not $s.announce -and -not $s.wireless -and $s.wiredWay -eq 'phone') "$($s | ConvertTo-Json -Compress -Depth 4)"
    App-Set '--ez wireless true'
    $ok = Wait-Until { $s = App; $s.state -eq 'looking' -and $s.linkKind -eq 'own-hotspot' } 30
    Check 'both ticked: this car''s own hotspot up means a wireless session: it is the link at once and the phone is looked for there' $ok "$((App) | ConvertTo-Json -Compress -Depth 4)"
    App-Set '--es testHotspot "" --ez wired false'
    $ok = Wait-Until { (App).state -eq 'no-hotspot' } 30
    Check 'wireless only again, no hotspot: waiting' $ok "$((App) | ConvertTo-Json -Compress -Depth 4)"

    Say '-- wired Android Auto: the phone''s ordinary hotspot (AndroidWifi with internet, marked metered as an Android hotspot marks itself, plays it)'
    App-Set '--ez wireless false --ez wired true --es wiredWay phone'
    $ok = Wait-Until { (App).state -eq 'no-hotspot' } 20
    $s = App
    Check 'on a Wi-Fi with internet that is not metered (home Wi-Fi): not the phone''s hotspot; nothing saved, no VPN' `
        ($ok -and -not $s.meteredWifi -and -not $s.shared -and $s.phoneWifiId -eq -1 -and -not $s.vpn.up -and $s.link -eq '') "$($s | ConvertTo-Json -Compress -Depth 4)"
    # Android's own hotspot marks itself metered to its clients (DHCP "ANDROID_METERED"); the emulator's Wi-Fi does not, so
    # the user's "metered" override stands in: the same capability (no NOT_METERED), applied at once, no reconnect
    $r = Sh 'cmd netpolicy set metered-network AndroidWifi true'
    $ok = Wait-Until { (App).meteredWifi } 30
    Say "      metered by cmd netpolicy: $(if ($ok) { 'yes' } else { "no ('$($r.Trim())')" })"
    $ok = Wait-Until { (App).state -eq 'shared' } 20
    $s = App
    Check 'on the phone''s hotspot (a metered Wi-Fi with internet): recognised, "shared"; nothing started (no VPN, no proxy, no announce listener, no saved Wi-Fi)' `
        ($ok -and $s.shared -and -not $s.vpn.up -and -not $s.announce -and $s.phoneWifiId -eq -1 -and (HttpProxy) -in ':0', 'null', '' -and $s.link -eq '') "$($s | ConvertTo-Json -Compress -Depth 4)"
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3
    $t = Texts
    Check 'the screen says so: "On the phone''s hotspot", nothing for AutoTether to do; the way''s box says "Now: on the phone''s hotspot"' `
        ((Shows $t @("On the phone's hotspot", "Android gives this car the phone's internet", "Now: on the phone's hotspot")) -and (Hides $t @('Finish setup', 'Look again'))) $t
    App-Set '--es code ""'
    $ok = Wait-Until { (App).state -eq 'shared' -and -not (App).codeSet } 20
    $t = Texts
    Check 'without a pairing code too (not needed for the phone''s hotspot): still "shared", step 1 says it is not needed' ($ok -and (Shows $t @('Not needed for the phone', "On the phone's hotspot"))) "$((App) | ConvertTo-Json -Compress)`n$t"
    App-Set "--es code $code"
    App-Set '--es legacyWiredWay phone'      # as 0.3.0 left it after the user tapped its "Join the phone's hotspot" (then the private hotspot)
    $ok = Wait-Until { (App).phoneWifiResult -match 'added|kept' } 20
    $t = Texts
    $s = App
    Check 'carried over from 0.3.0: its "phone" choice (the private hotspot then) stays the private hotspot, shown under Advanced, opened, "In use"' `
        ($ok -and $s.wiredWay -eq 'private' -and $s.privateOn -and (Shows $t @('A private hotspot for AutoTether', 'In use: a private hotspot', 'Saved Wi-Fi: '))) "$($s | ConvertTo-Json -Compress)`n$t"
    Check 'and with the phone''s ordinary hotspot it still has internet and stays out of the way ("shared", no VPN)' ($s.state -eq 'shared' -and -not $s.vpn.up) "$($s | ConvertTo-Json -Compress -Depth 4)"
    App-Set '--es legacyWiredWay ""'
    $s = App
    Check 'nothing chosen in 0.3.0: the new default, joining the phone''s hotspot; the saved Wi-Fi removed again' ((Wait-Until { (App).phoneWifiResult -match 'removed' } 20) -and (App).wiredWay -eq 'phone') "$((App) | ConvertTo-Json -Compress)"
    Adb shell 'input keyevent HOME' | Out-Null
    Sh 'cmd netpolicy set metered-network AndroidWifi undefined' | Out-Null
    $ok = Wait-Until { $s = App; -not $s.meteredWifi -and $s.state -eq 'no-hotspot' } 30
    Check 'not metered again: not the phone''s hotspot any more, waiting' $ok "$((App) | ConvertTo-Json -Compress -Depth 4)"
    App-Set '--ez wireless true --ez wired false'

    Say '-- wired Android Auto: the head unit as a client of the phone''s private hotspot (AndroidWifi without internet plays it)'
    $own = 'AutoTether-' + (& { $h = New-Object Security.Cryptography.HMACSHA256 (, [Text.Encoding]::ASCII.GetBytes($code))
        (($h.ComputeHash([Text.Encoding]::UTF8.GetBytes('autotether/2 wifi name')) | ForEach-Object { $_.ToString('x2') }) -join '') }).Substring(0, 6).ToUpper()
    $a = Start-Phone $PhonePort
    Adb logcat -c | Out-Null
    App-Set '--ez wired true --es wiredWay private'      # wireless stays ticked: both at once
    $ok = Wait-Until { (App).phoneWifiResult -match 'added|kept' } 20
    $nets = Sh 'cmd wifi list-networks'
    Check "the phone's private hotspot kept as a saved Wi-Fi ($own, from the code; addNetwork still open to an app targeting API 28)" ($ok -and $nets -match [regex]::Escape($own)) "$((App).phoneWifiResult)`n$nets"
    $s = App
    Check 'on a Wi-Fi with internet (AndroidWifi as it is): not taken for the phone''s hotspot' ($s.link -eq '' -and -not $s.phoneFound) "$($s | ConvertTo-Json -Compress -Depth 4)"
    $captiveOff = 'settings put global captive_portal_http_url http://192.0.2.1/generate_204; settings put global captive_portal_https_url https://192.0.2.1/generate_204; settings put global captive_portal_fallback_url http://192.0.2.1/gen_204; settings put global captive_portal_other_fallback_urls http://192.0.2.1/x'
    Sh "$captiveOff; svc wifi disable; sleep 3; svc wifi enable" | Out-Null
    $ok = Wait-Until { $s = App; $s.connected -and $s.vpn.up } 120
    $s = App
    Check 'on a Wi-Fi without internet: its gateway asked (only it), the phone found there, logged in, VPN up' `
        ($ok -and $s.link -match 'gateway 10\.0\.2\.2' -and $s.phone -eq "10.0.2.2:$PhonePort") "$($s | ConvertTo-Json -Compress -Depth 4)`n$(Sh 'dumpsys connectivity | grep -E ''^  NetworkAgentInfo'' | cut -c1-300')"
    $r = Sh "printf 'GET /hello HTTP/1.0\r\nHost: web.test\r\n\r\n' | nc -w 10 web.test $($a.web)"
    Check 'traffic goes through the phone (the e2e page through the VPN)' ($r -match 'autotether-e2e-ok') $r
    App-Set '--es wiredWay phone'
    $ok = Wait-Until { (App).phoneWifiResult -match 'removed' } 20
    Start-Sleep 4
    $s = App
    Check 'the main way "Join the phone''s hotspot" works with this hotspot too (a Wi-Fi without internet whose gateway is the phone): still connected, only the saved Wi-Fi of its own removed' `
        ($ok -and $s.connected -and $s.vpn.up -and $s.wiredWay -eq 'phone') "$($s | ConvertTo-Json -Compress -Depth 4)"
    App-Set '--ez wired false'
    $ok = Wait-Until { (App).phoneWifiResult -match 'removed|none' } 20
    Check 'switched off: the saved Wi-Fi removed again' ($ok -and (Sh 'cmd wifi list-networks') -notmatch [regex]::Escape($own)) "$((App).phoneWifiResult)"
    Sh 'settings delete global captive_portal_http_url; settings delete global captive_portal_https_url; settings delete global captive_portal_fallback_url; settings delete global captive_portal_other_fallback_urls; svc wifi disable; sleep 3; svc wifi enable; sleep 15' | Out-Null
    Stop-Phone $a

    Say '-- wired Android Auto: the head unit''s own hotspot turned on by the app'
    Adb logcat -c | Out-Null
    App-Set '--ez wired true --es wiredWay car --ez hotspotNow true'
    $ok = Wait-Until { (App).hotspotResult -match 'Modify system settings' } 30
    Check 'without "Modify system settings": nothing asked of Android, the status says what is missing' ($ok -and -not (App).tetherAllowed) "$((App) | ConvertTo-Json -Compress -Depth 4)"
    Adb shell "appops set $Pkg WRITE_SETTINGS allow" | Out-Null
    Start-Sleep 3          # (HotspotRule: no double tap within 2 s)
    App-Set '--ez hotspotNow true'
    $ok = Wait-Until { (App).hotspotResult -match 'turned the hotspot on|refused|not possible|no answer' } 45
    $res = (App).hotspotResult
    $hidden = (Sh "logcat -d | grep -i -E 'hiddenapi|Accessing hidden' | grep -i -E 'tether' | head -n 5").Trim()
    $apState = (Sh "dumpsys wifi | grep -i -E 'SoftApState|mWifiApState|Soft ?AP state|WifiApState' | head -n 3").Trim()
    Say "      result: $res"
    Say "      hidden API log: $(if ($hidden) { $hidden -replace "`n", ' | ' } else { '(none)' })"
    Say "      Wi-Fi service's AP state: $(if ($apState) { $apState -replace "`n", ' | ' } else { '(none)' })"
    Check 'allowed: Android was asked through the hidden call (the call was not closed to the app) and answered' ($ok -and $res -notmatch 'not possible') "$res"
    $ok = Wait-Until { (App).hotspot } 40
    $s = App
    Check "Android turned it on, and the app sees it as the hotspot (its address: the broadcast names the interface)" ($res -match 'turned the hotspot on' -and $ok) "$res; $($s | ConvertTo-Json -Compress -Depth 4); $((Sh 'ip -4 addr') -replace "`n", ' | ')"
    App-Set '--ez wired false'
    App-Set '--ez on false'
} finally {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { (Log) | Set-Content -Encoding utf8 $logFile } catch { }
    foreach ($p in $phones) { if (-not $p.HasExited) { Stop-Process -Id $p.Id -Force } }
    if (-not $Keep) {
        & $adb -s $serial emu kill 2>&1 | Out-Null; Start-Sleep 5
        if (-not $emu.HasExited) { Stop-Process -Id $emu.Id -Force }
        # (and its qemu, which can outlive the emulator process when the console did not answer: only this run's, by its AVD name and port)
        Get-CimInstance Win32_Process -Filter "Name like 'qemu%'" | Where-Object { $_.CommandLine -match [regex]::Escape($avd) -and $_.CommandLine -match "-port $EmuPort" } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
        & $adb kill-server 2>&1 | Out-Null
        Start-Sleep 3; Remove-Item -LiteralPath $run -Recurse -Force -ErrorAction SilentlyContinue
    } else { Write-Host "kept: $serial (adb server $AdbPort), $run" }
    $ErrorActionPreference = $old
}
Say ("{0} failed" -f $failed)
$lines | Set-Content -Encoding utf8 $report
if ($failed) { exit 1 }
