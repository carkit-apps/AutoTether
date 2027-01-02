#requires -Version 5.1
<#
.SYNOPSIS
  End-to-end on the laptop, no Android: the proxy core (the same Java as in the app) on 127.0.0.1, used by curl
  over SOCKS5 and HTTP, with real sites. Checks the credentials, the login and that names are resolved by
  the proxy (socks5h).

      .\tests\e2e.ps1
#>
param([string]$Java, [int]$Port = 29195)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $Java) { $Java = (Get-Content -Raw (Join-Path $root 'car\local.json') | ConvertFrom-Json).java }
$out = Join-Path $env:TEMP "autotether-e2e-$PID"
New-Item -ItemType Directory -Force $out | Out-Null
$src = Join-Path $root 'app\src\dev\autotether\phone'
& (Join-Path $Java 'bin\javac.exe') -encoding UTF-8 -d $out @('Codes', 'Pake', 'Wired', 'Auth', 'ProxyServer', 'Msg', 'Chan', 'Words', 'Plan' | ForEach-Object { Join-Path $src "$_.java" }) `
    @('Msg', 'Chan', 'Words', 'Pake', 'CarSide', 'Contract', 'Json' | ForEach-Object { Join-Path $root "car\android\app\src\main\java\dev\autotether\car\$_.java" }) `
    (Join-Path $root 'tests\desk\DeskTests.java') (Join-Path $root 'tests\desk\CableTests.java')
if ($LASTEXITCODE) { throw 'javac failed' }
$code = '5a1d0c3b2e4f6a7988796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f'
$log = Join-Path $out 'server.txt'
$srv = Start-Process (Join-Path $Java 'bin\java.exe') -ArgumentList '-cp', "`"$out`"", 'dev.autotether.phone.DeskTests', 'serve', $Port, $code -PassThru -WindowStyle Hidden -RedirectStandardOutput $log
$failed = 0
function Check([string]$Name, [bool]$Ok) { if (-not $Ok) { $script:failed++ }; Write-Host ("{0}  {1}" -f $(if ($Ok) { 'PASS' } else { 'FAIL' }), $Name) }
function Invoke-CurlExe([string[]]$A) { $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & curl.exe -s -m 30 @A 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $old }; return ($o -join "`n") }
function Hmac([string]$Key, [string]$Msg) { $h = New-Object Security.Cryptography.HMACSHA256 (, [Text.Encoding]::ASCII.GetBytes($Key))
    (($h.ComputeHash([Text.Encoding]::UTF8.GetBytes($Msg)) | ForEach-Object { $_.ToString('x2') }) -join '') }
try {
    Start-Sleep 2
    $p = "127.0.0.1:$Port"
    Check 'socks5h without credentials: refused' ((Invoke-CurlExe @('-x', "socks5h://$p", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -match '^000')
    Check 'socks5h with the code: https://example.com 200' ((Invoke-CurlExe @('-x', "socks5h://autotether:$code@$p", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'socks5h with the key in upper case' ((Invoke-CurlExe @('-x', "socks5h://autotether:$($code.ToUpper())@$p", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'socks5 (address resolved by curl) with the code' ((Invoke-CurlExe @('-x', "socks5://autotether:$code@$p", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'http proxy without credentials: 407' ((Invoke-CurlExe @('-x', "http://$p", 'http://example.com/', '-o', 'NUL', '-w', '%{http_code}')) -eq '407')
    Check 'http proxy CONNECT with the code: 200' ((Invoke-CurlExe @('-x', "http://autotether:$code@$p", 'https://www.wikipedia.org/', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'http proxy plain http with the code: 200' ((Invoke-CurlExe @('-x', "http://autotether:$code@$p", 'http://example.com/', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    $big = Invoke-CurlExe @('-x', "socks5h://autotether:$code@$p", 'https://speed.cloudflare.com/__down?bytes=20000000', '-o', 'NUL', '-w', '%{http_code} %{size_download}')
    Check "20 MB download: $big" ($big -eq '200 20000000')
    $cn = 'aabbccddeeff00112233445566778899'
    $j = (Invoke-CurlExe @("http://$p/autotether/hello?cn=$cn")) | ConvertFrom-Json
    Check 'hello: proof checks out' ($j.proof -eq (Hmac $code "autotether/2 phone $cn $($j.sn)"))
    Check 'login' ((Invoke-CurlExe @("http://$p/autotether/login?cn=$cn&sn=$($j.sn)&mac=$(Hmac $code "autotether/2 car $($j.sn) $cn")")) -match '"ok":true')
    Check 'after login: http proxy without credentials 200' ((Invoke-CurlExe @('-x', "http://$p", 'https://example.com', '-o', 'NUL', '-w', '%{http_code}')) -eq '200')
    Check 'loopback destinations refused (403)' ((Invoke-CurlExe @('-x', "http://$p", "http://127.0.0.1:$Port/", '-o', 'NUL', '-w', '%{http_code}')) -eq '403')
    $hosts = Get-Content $log | Where-Object { $_ -like 'host *' }
    Check "the proxy resolved the names itself (debug host log: $(($hosts | Select-Object -Unique) -join ', '))" ($hosts -contains 'host example.com' -and $hosts -contains 'host speed.cloudflare.com')
} finally {
    Stop-Process -Id $srv.Id -Force -ErrorAction SilentlyContinue
    Start-Sleep 1
    Remove-Item -LiteralPath $out -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host "$failed failed"
if ($failed) { exit 1 }
