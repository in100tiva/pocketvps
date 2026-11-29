# Smoke test of the PocketVPS Docker API through `adb forward tcp:2375 tcp:2375`.
# Usage: .\tools\smoke.ps1 -Token <token shown in the app>
param([Parameter(Mandatory)] [string] $Token, [string] $Base = "http://127.0.0.1:2375/v1.41")
$ErrorActionPreference = "Stop"
$h = @{ "X-PocketVPS-Token" = $Token }
function Invoke-Api($Method, $Path, $Body = $null, $TimeoutSec = 600) {
    $req = @{ Method = $Method; Uri = "$Base$Path"; Headers = $h; UseBasicParsing = $true; TimeoutSec = $TimeoutSec }
    if ($Body) { $req.Body = ($Body | ConvertTo-Json -Depth 6 -Compress); $req.ContentType = "application/json" }
    Invoke-WebRequest @req
}

"1) sem token -> " + $(try { Invoke-WebRequest "$Base/_ping" -UseBasicParsing | Out-Null; "ACEITOU (falha!)" } catch { [int]$_.Exception.Response.StatusCode })
"2) ping -> " + (Invoke-Api GET "/_ping").Content
$v = (Invoke-Api GET "/version").Content | ConvertFrom-Json
"3) version -> $($v.Version) api $($v.ApiVersion) $($v.Os)/$($v.Arch) kernel $($v.KernelVersion)"
"4) pull alpine:latest"
$t = [Diagnostics.Stopwatch]::StartNew()
((Invoke-Api POST "/images/create?fromImage=alpine&tag=latest").Content -split "`n" | Where-Object { $_ } | Select-Object -Last 2) | ForEach-Object { "   $_" }
"   ($([int]$t.Elapsed.TotalSeconds)s)"
"5) images -> " + (((Invoke-Api GET "/images/json").Content | ConvertFrom-Json) | ForEach-Object { "$($_.RepoTags) $([int]($_.Size/1MB))MB" })
foreach ($n in "smoke-ticker") { try { Invoke-Api DELETE "/containers/$n`?force=1" | Out-Null } catch {} }
$body = @{ Image = "alpine:latest"; Cmd = @("sh", "-c", "cat /etc/os-release | head -1; id; while true; do echo tick `$(date +%T); sleep 1; done"); HostConfig = @{ RestartPolicy = @{ Name = "always" } } }
$c = (Invoke-Api POST "/containers/create?name=smoke-ticker" $body).Content | ConvertFrom-Json
"6) create -> $($c.Id.Substring(0,12))"
"7) start -> " + (Invoke-Api POST "/containers/smoke-ticker/start").StatusCode
Start-Sleep 4
"8) ps -> " + (((Invoke-Api GET "/containers/json").Content | ConvertFrom-Json) | ForEach-Object { "$($_.Names) [$($_.State)] $($_.Status)" })
$raw = (Invoke-Api GET "/containers/smoke-ticker/logs?stdout=1&stderr=1").RawContentStream.ToArray()
$text = New-Object Text.StringBuilder; $i = 0
while ($i + 8 -le $raw.Length) { $len = ($raw[$i+4] -shl 24) -bor ($raw[$i+5] -shl 16) -bor ($raw[$i+6] -shl 8) -bor $raw[$i+7]; [void]$text.Append([Text.Encoding]::UTF8.GetString($raw, $i + 8, $len)); $i += 8 + $len }
"9) logs ->"; ($text.ToString() -split "`n" | Select-Object -First 4) | ForEach-Object { "   $_" }
$t = [Diagnostics.Stopwatch]::StartNew()
"10) stop -> " + (Invoke-Api POST "/containers/smoke-ticker/stop?t=5").StatusCode + " em $([math]::Round($t.Elapsed.TotalSeconds,1))s"
$st = ((Invoke-Api GET "/containers/smoke-ticker/json").Content | ConvertFrom-Json).State
"11) inspect -> Running=$($st.Running) ExitCode=$($st.ExitCode)"
"12) rm -> " + (Invoke-Api DELETE "/containers/smoke-ticker").StatusCode

