#requires -Version 5.1
<#
.SYNOPSIS
  Tries the car app on a throwaway emulator (Android 11 by default, as many head units run), with its own emulator
  port and its own adb server (defaults 5660 and 5149, clear of the ports other work uses). Created here, deleted at
  the end (-Keep keeps it). Three parts, together about 15 minutes:

      .\tests\emulator.ps1 -Part ui           (the screen, the pairing with six digits)
      .\tests\emulator.ps1 -Part proxy        (VPN and system proxy, restart)
      .\tests\emulator.ps1 -Part cable        (Android Auto on the cable: what the phone asks for over Bluetooth)

      .\tests\emulator.ps1                     (writes dist\autotether-car-<version>.emulator.txt and .log)

  How the car and the phone are played:
   - the head unit's hotspot: the app's test setting "testHotspot" = 10.0.2.15/24 (the emulator's own network; an
     emulator has no hotspot). The phone is on it as 10.0.2.2, which is this laptop;
   - the phone: tests\PhoneSim.java, the phone app's own proxy core (..\..\app\src: ProxyServer, Auth, Codes) on
     127.0.0.1:29080 of this laptop, so the app's /24 probe finds it at 10.0.2.2:29080. Later a second one on 29280
     that only announces itself (UDP to the emulator's 29081, through the emulator's UDP redirect);
   - the phone's call over Bluetooth: ..\..\tests\PhoneCall.java over TCP (the app's test setting "testChannel" and an adb
     forward), told line by line what to ask for; the Wi-Fi it asks the car to join is the emulator's own (AndroidWifi);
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
    [ValidateSet('all', 'ui', 'proxy', 'cable')][string]$Part = 'all',
    [int]$ChannelPort = 29191,       # the stand-in for Bluetooth, on this laptop
    [long]$Cores = 0,                # processor cores for the emulator (an affinity mask, such as 0x3000); 0: all
    [switch]$Keep
)
$env:ANDROID_EMULATOR_FEATURES = '-WiFiPacketStream'      # each emulator its own Wi-Fi: the shared one drops out, and pairing then finds no phone (NOTES.md)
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
$ownServer = -not (Get-NetTCPConnection -LocalPort $AdbPort -State Listen -ErrorAction SilentlyContinue)      # one already there (the phone's suite next to this one) is used, and left running
foreach ($p in @($PhonePort, ($PhonePort + 200))) {
    if ($p -in 5566, 5046, 5041) { throw "port $p is reserved for other work" }
    if (Get-NetTCPConnection -LocalPort $p -ErrorAction SilentlyContinue | Where-Object State -ne TimeWait) { throw "TCP port $p is in use" }
}
if (Get-NetUDPEndpoint -LocalPort $AnnounceHostPort -ErrorAction SilentlyContinue) { throw "UDP port $AnnounceHostPort is in use" }

$base = if (Test-Path 'D:\') { 'D:\Temp\autotether-car-emu' } else { Join-Path $env:TEMP 'autotether-car-emu' }
$run = Join-Path $base ([guid]::NewGuid().ToString('N').Substring(0, 8))
$avdHome = Join-Path $run 'avd'; $avd = "autotether_car_api$apiLevel"
New-Item -ItemType Directory -Force "$avdHome\$avd.avd", "$run\tmp", "$run\classes" | Out-Null
@('avd.ini.encoding=UTF-8', "path=$avdHome\$avd.avd", "target=android-$apiLevel") | Set-Content -Encoding ascii "$avdHome\$avd.ini"
@('avd.ini.encoding=UTF-8', 'abi.type=x86_64', 'hw.cpu.arch=x86_64', 'hw.cpu.ncore=2', 'hw.ramSize=2560', 'disk.dataPartition.size=3G',
  'hw.lcd.width=1920', 'hw.lcd.height=1080', 'hw.lcd.density=160', "image.sysdir.1=$Image\", 'tag.id=google_apis', "target=android-$apiLevel") |
    Set-Content -Encoding ascii "$avdHome\$avd.avd\config.ini"

$serial = "emulator-$EmuPort"
$env:ANDROID_ADB_SERVER_PORT = "$AdbPort"; $env:ADB_MDNS_AUTO_CONNECT = '0'
$env:ANDROID_SDK_ROOT = $SdkRoot; $env:ANDROID_AVD_HOME = $avdHome; $env:ANDROID_TMP = "$run\tmp"
$report = Join-Path $here "dist\autotether-car-$version.emulator$(if ($Part -ne 'all') { "-$Part" }).txt"
$logFile = Join-Path $here "dist\autotether-car-$version.emulator$(if ($Part -ne 'all') { "-$Part" }).log"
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
function Top { for ($i = 0; $i -lt 3; $i++) { Adb shell 'input swipe 897 100 897 1000 150' | Out-Null }; Start-Sleep 1 }      # (between the two columns, where no button is: a swipe the emulator is too slow for is a tap)
function Texts {      # every text on the screen, scrolled through top to bottom (views that are gone are not there)
    Top
    $all = ''
    for ($i = 0; $i -lt 5; $i++) { $all += (Dump); Adb shell 'input swipe 897 950 897 350 600' | Out-Null; Start-Sleep 1 }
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
        if ($i -lt 5) { Adb shell 'input swipe 897 950 897 350 600' | Out-Null } else { Adb shell 'input swipe 897 100 897 1000 300' | Out-Null }
        Start-Sleep 1
        $m = [regex]::Match((Dump), $pattern)
    }
    if (-not $m.Success) { $seen = ([regex]::Matches((Dump), 'text="([^"]+)"') | ForEach-Object { $_.Groups[1].Value }) -join ' | '; throw "nothing on the screen says '$Text' (it shows: $seen)" }
    Adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null
    Start-Sleep 2
}
function HttpProxy { return (Sh 'settings get global http_proxy').Trim() }
function Log { return Adb shell 'logcat -d -s AutoTether:I' }
function Services { return @([regex]::Matches((Adb shell "dumpsys activity services $Pkg"), "ServiceRecord\{\S+ u0 $([regex]::Escape($Pkg))/\.(\S+)\}") | ForEach-Object { $_.Groups[1].Value }) }

# ---- the pretend phone
& (Join-Path $java 'bin\javac.exe') -encoding UTF-8 -d "$run\classes" (Get-ChildItem (Join-Path $here '..\app\src\dev\autotether\phone') -Filter '*.java' |
    Where-Object { $_.Name -in 'Codes.java', 'Pake.java', 'Auth.java', 'ProxyServer.java', 'Msg.java', 'Chan.java' } | ForEach-Object FullName) (Join-Path $PSScriptRoot 'PhoneSim.java') (Join-Path $here '..\tests\PhoneCall.java')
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
function Start-Phone([int]$Port, [int]$Announce = 0, [string]$Digits = '', [string]$Key = $code) {
    $out = "$run\phone-$Port-$([guid]::NewGuid().ToString('N').Substring(0, 4)).txt"
    $p = Start-Process (Join-Path $java 'bin\java.exe') -PassThru -WindowStyle Hidden -RedirectStandardOutput $out -RedirectStandardError "$out.err" `
        -ArgumentList (@('-cp', "`"$run\classes`"", 'dev.autotether.phone.PhoneSim', $Port, $(if ($Digits) { '-' } else { $Key }), $Announce, $Port) + @($Digits | Where-Object { $_ }))
    $script:phones += $p
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while (-not ((Get-Content -Raw -ErrorAction SilentlyContinue $out) -match 'serving')) { if ($sw.Elapsed.TotalSeconds -gt 20) { throw "the pretend phone did not start: $(Get-Content -Raw "$out.err")" }; Start-Sleep 1 }
    $m = [regex]::Match((Get-Content -Raw $out), 'services web=(\d+) big=(\d+) echo=(\d+)')
    return [pscustomobject]@{ proc = $p; out = $out; web = [int]$m.Groups[1].Value; big = [int]$m.Groups[2].Value; echo = [int]$m.Groups[3].Value }
}
# the phone's call over the channel (PhoneCall.java), told what to say on its standard input
$script:call = $null
function Call-Start([string]$Key) {
    Call-Stop
    Adb forward "tcp:$ChannelPort" tcp:29090 | Out-Null
    $script:callLog = "$run\call-$([guid]::NewGuid().ToString('N').Substring(0, 4)).txt"
    $i = New-Object Diagnostics.ProcessStartInfo (Join-Path $java 'bin\java.exe'), "-cp `"$run\classes`" dev.autotether.phone.PhoneCall 127.0.0.1:$ChannelPort $Key `"$script:callLog`""
    $i.UseShellExecute = $false; $i.RedirectStandardInput = $true; $i.CreateNoWindow = $true
    $script:call = [Diagnostics.Process]::Start($i); Start-Sleep 3 }
function Call-Stop { if ($script:call -and -not $script:call.HasExited) { $script:call.StandardInput.Close(); if (-not $script:call.WaitForExit(3000)) { $script:call.Kill() } }; $script:call = $null }
function Call-Say([string]$Line) { $script:call.StandardInput.WriteLine($Line); $script:call.StandardInput.Flush() }
function Call-Log { $f = New-Object IO.FileStream $script:callLog, 'Open', 'Read', 'ReadWrite'; $t = New-Object IO.StreamReader $f; try { $t.ReadToEnd() } finally { $t.Close() } }
function Heard([string]$Pattern, [int]$Secs = 20) { return (Wait-Until { (Call-Log) -match $Pattern } $Secs) }
function CWhy { return "$(Call-Log)`n$((App) | ConvertTo-Json -Compress -Depth 4)`n$(Log)" }
function Wifis { return Sh 'cmd wifi list-networks' }
function Hosts($Phone) { return @(Get-Content $Phone.out | Where-Object { $_ -like 'host *' }) }
function Stop-Phone($Phone) { if (-not $Phone.proc.HasExited) { Stop-Process -Id $Phone.proc.Id -Force }; Start-Sleep 1 }

Say "AutoTether car app emulator check, $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
Say "apk  $Apk  sha256 $((Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash.ToLower())"
$old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'; & $adb start-server 2>&1 | Out-Null; $ErrorActionPreference = $old
$emu = $null
if ((Adb get-state).Trim() -eq 'device') { Say "(the emulator already running on port $EmuPort, kept from before)"; Adb uninstall $Pkg | Out-Null; $Keep = $true } else {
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
    Wait-Boot
    Say "device  Android $((Adb shell getprop ro.build.version.release).Trim()) (API $apiLevel), shell uid $((Sh 'id -u').Trim())"
    Check 'install' ((Adb install -r $Apk) -match 'Success')
    $nc = (Sh 'which nc; which ping').Trim()
    Say "tools on the emulator: $($nc -replace "`n", ', ')"

  if ($Part -in 'all', 'ui') {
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
        ((Shows $t @('Finish setup', 'Pair with the phone', '6 digits', 'Pair', 'On the phone: AutoTether', 'How this car uses it', 'How the phone connects', 'Advanced')) -and (Hides $t @('Forget', 'Pair another phone')) -and ($nums -join ',') -eq '1,2,3') "$($nums -join ',')`n$t"
    Check 'VPN chosen; wireless and wired Android Auto ticked; under wired whose hotspot is used: four choices, automatic first' `
        ((Shows $t @('VPN', 'Recommended', 'Wireless Android Auto', 'Wired Android Auto', 'Tick one or both', 'Whose hotspot, with the cable', 'Automatic', 'A hotspot just for the car', "My phone's hotspot", "The car's hotspot")) -and (App).wireless -and (App).wired -and (App).cable -eq 'auto') $t
    Check 'VPN chosen: "Allow VPN" shows; hidden until relevant: the system proxy''s ADB command, the car''s hotspot''s "Allow", the log' `
        ((Shows $t @('Allow VPN')) -and (Hides $t @('adb shell', 'Use a fixed name', 'Before an app may open', "AutoTether $version"))) $t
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
    # a second phone: both stay paired
    $p2 = Start-Phone $PhonePort 0 '715204'
    App-Set '--es testLan 10.0.2.15/24'
    Tap 'Paired with the phone'
    try { Type-Digits '715204'; Tap 'Pair' -Exact } catch { Say "      (typing the digits: $_)" }
    $ok = Wait-Until { (App).phones -eq 2 } 40
    $t = Texts
    Check 'a second phone paired: both are listed, each with Forget' ($ok -and (Shows $t @('Paired: Phone 1, Phone 2'))) "$((App) | ConvertTo-Json -Compress)`n$t"
    App-Set '--es testLan ""'
    $t = Texts
    Check 'opened: the two phones and "Pair another phone"' (Shows $t @('Phone 1', 'Phone 2', 'Paired on', 'Forget', 'Pair another phone')) $t
    Top;     Adb shell "screencap -p /data/local/tmp/two.png" | Out-Null; Adb pull /data/local/tmp/two.png (Join-Path $here "dist\two-phones.png") | Out-Null
    Stop-Phone $p2
    Tap 'Forget'
    $t = (Dump)
    Check '"Forget" asks first, naming the phone' ($t -match 'Forget .Phone 1.\?' -and $t -match 'text="Cancel"') $t
    Tap 'Cancel' -Exact
    Check 'Cancel keeps both' ((App).phones -eq 2)
    Tap 'Forget'
    Tap 'Forget' -Exact
    Check 'Forget removes that one only' ((Wait-Until { (App).phones -eq 1 } 10) -and (App).codeSet)
    Tap 'System proxy' -Exact
    $t = Texts
    Check 'system proxy chosen: its ADB command appears, "Allow VPN" goes' ((Shows $t @('adb shell pm grant', 'This mode writes')) -and (Hides $t @('Allow VPN'))) $t
    Tap 'VPN' -Exact
    Check 'VPN again: the command goes, "Allow VPN" is back' ((Hides (Texts) @('adb shell pm grant')) -and (Shows (Texts) @('Allow VPN')))
    Tap "The car's hotspot"
    $t = Texts
    Check 'the car''s hotspot chosen: what Android asks for first, and the button' ((Shows $t @('Before an app may open a hotspot', 'Allow', 'Use a fixed name')) -and (App).cable -eq 'car' -and $t -match "(?m)^Wireless and wired \S+ the car's hotspot") $t
    Tap "My phone's hotspot"
    $t = Texts
    Check 'my phone''s hotspot chosen instead: nothing to set on the car' ((App).cable -eq 'hotspot' -and (Hides $t @('Before an app may open a hotspot'))) $t
    Tap 'Automatic'
    Tap 'Wired Android Auto'
    $t = Texts
    Check 'wired unticked: the choices go' ((Hides $t @('Whose hotspot', 'Automatic')) -and -not (App).wired -and (App).line -ne 'listening') $t
    Tap 'Wireless Android Auto'
    $t = Texts
    Check 'nothing ticked: step 3 says to tick one, the status card asks to finish it' ((Shows $t @('Tick at least one', 'Finish setup')) -and -not (App).wireless) $t
    Tap 'Wireless Android Auto'
    Tap 'Wired Android Auto'
    Check 'both ticked again' ((App).wireless -and (App).wired -and (App).cable -eq 'auto')
    Tap 'Advanced'
    Check 'Advanced opens on a tap (the version, the log)' (Shows (Texts) @("AutoTether $version for the car")) (Texts)
    Tap 'Advanced'
    Tap 'Use the phone'
    $t = Texts
    Check 'switched off again: back to the header, "Off" and the switch only' ((Shows $t @('Off', 'Use the phone')) -and (Hides $t @('Pair with the phone', 'Wireless Android Auto', 'Advanced'))) $t
    Check "the launcher label is AutoTether ($label)" ($label -eq 'AutoTether')
    Adb shell 'input keyevent HOME' | Out-Null; Start-Sleep 1

  }

  if ($Part -in 'all', 'proxy') {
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
    $code2 = 'ab' * 32                            # the second phone this car is paired with, its key its own
    App-Set "--es also $code2"
    $b = Start-Phone ($PhonePort + 200) $AnnounceHostPort -Key $code2
    $ok = Wait-Until { $s = App; $s.connected -and $s.vpn.up -and $s.phone -eq "10.0.2.2:$($PhonePort + 200)" } 60
    Check 'the car''s second phone (its own key, another port) found by its announce only (UDP 29081), logged in, VPN up again' ($ok -and (Log) -match 'its announce') "$((App) | ConvertTo-Json -Compress -Depth 4)"
    $r = Sh "printf 'GET /hello HTTP/1.0\r\n\r\n' | nc -w 10 web.test $($b.web)"
    Check 'HTTP through the new phone' ($r -match 'autotether-e2e-ok') $r
    $ann = Sh "echo 'autotether/2 announce 10.0.2.2 29999 1 0000' | timeout 3 nc -u 10.0.2.15 29081"     # (toybox nc -u does not end by itself)
    Start-Sleep 2
    Check 'an announce with a wrong mac is not taken' ((Log) -match 'was not taken' -and (App).phone -eq "10.0.2.2:$($PhonePort + 200)")

    Say '-- a restart of the head unit; the first phone is back, without pairing again'
    Stop-Phone $b
    $a = Start-Phone $PhonePort
    Adb reboot | Out-Null
    Start-Sleep 10
    Adb wait-for-device | Out-Null
    Wait-Boot
    $ok = Wait-Until { $s = App; $s.service -and $s.connected -and $s.vpn.up -and $s.phones -eq 2 } 120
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

  }

  if ($Part -in 'all', 'cable') {
    Say '-- Android Auto on the cable: the phone calls over Bluetooth (played by TCP)'
    Adb root | Out-Null; Start-Sleep 4; Adb wait-for-device | Out-Null; Wait-Boot
    Sh "settings put global hide_error_dialogs 1; svc wifi enable" | Out-Null
    Adb shell "appops set $Pkg ACTIVATE_VPN allow" | Out-Null
    App-Set '--es testHotspot "" --es testChannel 29090 --es kind vpn --es code "" --ez wireless true --ez wired true --ez on true'
    $ok = Wait-Until { (App).line -eq 'listening' } 30
    Check 'on, no phone: it waits for the call, nothing else (no VPN, no announce listener)' ($ok -and -not (App).vpn.up -and -not (App).announce) "$((App) | ConvertTo-Json -Compress -Depth 4)"
    Call-Start $code
    Check 'not paired here: the phone is told so, nothing else' ((Heard 'down: not-paired') -and (Call-Log) -notmatch 't=st') (CWhy)
    # six digits over the channel, no Wi-Fi needed
    Call-Start 'pair'
    $digits = [regex]::Match((Call-Log), 'digits (\d{6})').Groups[1].Value
    App-Set "--es pair $(if ($digits -eq '000000') { '000001' } else { '000000' })"
    Check 'other digits: did not match, not paired' ((Wait-Until { (App).pair -eq 'wrong' } 30) -and -not (App).codeSet) (CWhy)
    Call-Start 'pair'
    $digits = [regex]::Match((Call-Log), 'digits (\d{6})').Groups[1].Value
    App-Set "--es pair $digits"
    Check "the digits the phone shows ($digits): paired over Bluetooth" ((Wait-Until { (App).codeSet } 30) -and (Log) -match 'pairing: done over Bluetooth') (CWhy)
    Call-Start 'pair'
    $digits = [regex]::Match((Call-Log), 'digits (\d{6})').Groups[1].Value
    App-Set "--es pair $digits"
    Check 'a second phone paired over Bluetooth: the first stays' (Wait-Until { (App).phones -eq 2 } 30) (CWhy)
    App-Set "--es code $('cd' * 32)"
    Call-Start $code
    Check 'another key: refused, no word about this car' ((Heard 'down: bad-key') -and (Call-Log) -notmatch 't=st') (CWhy)
    App-Set "--es code $code"
    Call-Start $code
    Check 'the same key: talking, the phone hears how things are here' (Heard 't=st&wifi=1&ap=none') (CWhy)

    Say '-- the phone''s hotspot for the car'
    if ((Wifis) -notmatch 'AndroidWifi') { Adb shell 'cmd wifi connect-network AndroidWifi open' | Out-Null }      # (an emulator kept from a run before: that one forgot it)
    [void](Wait-Until { (Sh 'cmd wifi status') -match 'connected to "AndroidWifi"' } 40)
    $home1 = Wifis
    Call-Say 'say code=own-joining choice=own'
    Check 'the phone''s choice and its state are taken over' (Wait-Until { (App).cable -eq 'own' -and (App).say -eq 'own-joining' } 10) (CWhy)
    Adb shell "am start -W -n $Pkg/.MainActivity" | Out-Null; Start-Sleep 3
    Check 'the screen says what the phone does and what this car does' (Shows (Texts) @('Connecting', 'Phone: its hotspot is open.')) (Texts)
    Call-Say 'join id=11 kind=own ssid=AndroidShare_0001 pass=testtest1 sec=psk gw=192.168.49.1 port=29080'
    Check 'a hotspot that is not there: said after 50 s' (Heard 'link=failed&jid=11&err=not-found' 75) (CWhy)
    Check 'and the car is back on its own Wi-Fi by itself, its saved ones as before' ((Wait-Until { (Sh 'cmd wifi status') -match 'connected to "AndroidWifi"' } 40) -and (Wifis) -eq $home1) "$home1`n$(Wifis)"
    Call-Say 'join id=12 kind=own ssid=AndroidWifi sec=open gw=10.0.2.2 port=29080'
    Check 'the name of a Wi-Fi the user saved: refused by Android, that entry untouched' ((Heard 'jid=12&err=refused') -and (Wifis) -eq $home1) (CWhy)
    Call-Say 'leave id=12'
    $a = Start-Phone $PhonePort
    foreach ($id in [regex]::Matches((Wifis), '(?m)^\s*(\d+)\s+AndroidWifi') | ForEach-Object { $_.Groups[1].Value }) { Adb shell "cmd wifi forget-network $id" | Out-Null }
    Start-Sleep 4
    $sw = [Diagnostics.Stopwatch]::StartNew()
    Call-Say 'join id=13 kind=own ssid=AndroidWifi sec=open gw=10.0.2.2 port=29080'
    $ok = Heard 'link=connected&jid=13' 60
    Check "joined, the phone's proof checked, VPN up ($([int]$sw.Elapsed.TotalSeconds) s)" ($ok -and (App).connected -and (App).vpn.up) (CWhy)
    $r = Sh "printf 'GET /hello HTTP/1.0\r\nHost: web.test\r\n\r\n' | nc -w 10 web.test $($a.web)"
    Check 'traffic goes through the phone (its proxy)' ($r -match 'autotether-e2e-ok') $r
    Call-Say 'say code=ok-own choice=own'; Start-Sleep 2
    Check 'the screen: online through the phone' (Shows (Texts) @('The car is online through the phone')) (Texts)
    Call-Stop; Start-Sleep 5
    Check 'Bluetooth gone: the working link stays' ((App).connected -and (App).vpn.up) "$((App) | ConvertTo-Json -Compress -Depth 4)"
    Call-Start $code
    Check 'Bluetooth back: the phone hears which hotspot this car is on' (Heard 'link=connected&jid=13') (CWhy)
    Call-Say 'leave id=13'
    Check 'the phone says leave: VPN down, the hotspot removed from the saved Wi-Fis' ((Wait-Until { -not (App).vpn.up } 20) -and (Wifis) -notmatch 'AndroidWifi') (CWhy)

    Say '-- my phone''s hotspot (Android shares the internet itself)'
    Call-Say 'join id=14 kind=hotspot ssid=AndroidWifi sec=open gw=10.0.2.2'
    Check 'joined, internet found on it: "shared", no VPN' ((Heard 'link=shared&jid=14' 60) -and -not (App).vpn.up) (CWhy)
    Call-Say 'leave id=14'; Start-Sleep 3
    Check 'left: it stays among the saved Wi-Fis' ((Wifis) -match 'AndroidWifi') (Wifis)

    Say '-- the car''s hotspot'
    Call-Say 'ap open=1 known=0'
    Check 'location not allowed: the phone hears what is missing' (Heard 't=apinfo&ok=0&err=grant') (CWhy)
    Adb shell "pm grant $Pkg android.permission.ACCESS_FINE_LOCATION; pm grant $Pkg android.permission.ACCESS_COARSE_LOCATION; settings put secure location_mode 3" | Out-Null
    App-Set '--ez retry true'; Start-Sleep 2
    Check '"Only while using the app" is not enough: this car does not offer it' ((Call-Log) -notmatch 'canap=1') (CWhy)
    Adb shell "pm grant $Pkg android.permission.ACCESS_BACKGROUND_LOCATION" | Out-Null
    App-Set '--ez retry true'
    Check '"Allow all the time": offered' (Heard 'canap=1') (CWhy)
    Adb shell 'input keyevent HOME' | Out-Null
    Call-Say 'ap open=1 known=0'
    Check 'opened from the background; its name and password go to the phone' (Heard 't=apinfo&ok=1&ssid=\S+&pass=\S+&sec=psk' 30) ((CWhy) -replace 'pass=[^&\s]+', 'pass=...')
    Check 'and this car''s address on it' (Heard 'ap=ours&apip=\d+\.\d+\.\d+\.\d+') ''
    Check 'the password is not in the app''s log' ((Log) -notmatch 'pass=') ''
    Call-Say 'ap open=0'
    Check 'closed when the phone says so' (Wait-Until { -not (App).ownHotspotOpen } 15) "$((App) | ConvertTo-Json -Compress -Depth 4)"

    Say '-- chosen on this car; the phone gone; switched off'
    App-Set '--es cable car'
    Check 'a choice made here goes to the phone' (Heard 't=choose&way=car') (CWhy)
    Call-Stop; App-Set '--es cable auto'; Call-Start $code
    Check 'made while Bluetooth is away: told when it is back' (Heard 't=choose&way=auto') (CWhy)
    Call-Say 'say code=idle choice=auto'
    Check 'the session over: the screen is as without the cable' (Wait-Until { (App).say -eq '' } 10) (CWhy)
    App-Set '--ez wired false'
    Check 'wired not ticked: the call ends, nobody listens' ((Heard 'down:') -and (App).line -ne 'listening') (CWhy)
    App-Set '--ez wired true --ez on false'; Start-Sleep 3
    Check 'switched off: no service of the app' ((Services).Count -eq 0) ((Services) -join ', ')
    Call-Stop; Stop-Phone $a
  }
} finally {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { Call-Stop } catch { }
    try { (Log) | Set-Content -Encoding utf8 $logFile } catch { }
    foreach ($p in $phones) { if (-not $p.HasExited) { Stop-Process -Id $p.Id -Force } }
    if (-not $Keep) {
        & $adb -s $serial emu kill 2>&1 | Out-Null; Start-Sleep 5
        if (-not $emu.HasExited) { Stop-Process -Id $emu.Id -Force }
        # (and its qemu, which can outlive the emulator process when the console did not answer: only this run's, by its AVD name and port)
        Get-CimInstance Win32_Process -Filter "Name like 'qemu%'" | Where-Object { $_.CommandLine -match [regex]::Escape($avd) -and $_.CommandLine -match "-port $EmuPort" } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
        if ($ownServer) { & $adb kill-server 2>&1 | Out-Null }
        Start-Sleep 3; Remove-Item -LiteralPath $run -Recurse -Force -ErrorAction SilentlyContinue
    } else { & $adb -s $serial emu redir del "udp:$AnnounceHostPort" 2>&1 | Out-Null; Write-Host "kept: $serial (adb server $AdbPort), $run" }
    $ErrorActionPreference = $old
}
Say ("{0} failed" -f $failed)
$lines | Set-Content -Encoding utf8 $report
if ($failed) { exit 1 }
