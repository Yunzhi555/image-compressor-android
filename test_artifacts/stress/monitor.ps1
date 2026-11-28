# 5000-image stress test - resource sampler (PC side)
# Usage:
#   powershell -ExecutionPolicy Bypass -NoProfile -File .\monitor.ps1 -Label stress5000 -IntervalSec 2
# Stop: create a file named stop.flag in this folder (or Ctrl+C). A summary is printed on exit.
#
# Output: <Label>.csv with columns:
#   ts,elapsed_s,app_cpu_pct,app_res_mb,ff_count,ff_cpu_pct,mem_avail_mb,batt_level,batt_temp_c,java_heap_mb,native_heap_mb,total_pss_mb

param(
    [string]$Label = "stress5000",
    [int]$IntervalSec = 2,
    [int]$Samples = 0,
    [string]$Pkg = "com.lsddh.imagecompressor",
    [string]$Adb = "E:\Androidtools\android-sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = "Continue"
$out = Join-Path $PSScriptRoot "$Label.csv"
Set-Content -Path $out -Value "ts,elapsed_s,app_cpu_pct,app_res_mb,ff_count,ff_cpu_pct,mem_avail_mb,batt_level,batt_temp_c,java_heap_mb,native_heap_mb,total_pss_mb" -Encoding ASCII

function To-MB([string]$v) {
    if (-not $v) { return 0 }
    $x = $v.Trim()
    if ($x -match '^([0-9.]+)([KMG]?)') {
        $n = [double]$Matches[1]
        switch ($Matches[2]) {
            'K' { return [math]::Round($n / 1024, 1) }
            'M' { return [math]::Round($n, 1) }
            'G' { return [math]::Round($n * 1024, 1) }
            default { return [math]::Round($n / 1024, 1) }
        }
    }
    return 0
}

$start = Get-Date
$i = 0
$lastPss = $null
$peak = @{ appCpu = 0.0; appRes = 0.0; ffCpu = 0.0; ffCount = 0; minAvail = 1e9; maxTemp = 0.0; pss = 0.0 }

while ($true) {
    if (Test-Path (Join-Path $PSScriptRoot "stop.flag")) { break }
    $i++
    $elapsed = [math]::Round(((Get-Date) - $start).TotalSeconds, 1)

    # Three plain calls: no pipes / quotes inside the shell string (keeps adb arg passing simple)
    $top = & $Adb shell "top -b -n 2 -d 1 -m 60" 2>$null
    $mem = & $Adb shell "cat /proc/meminfo" 2>$null
    $bat = & $Adb shell "dumpsys battery" 2>$null

    $appCpu = 0.0; $appRes = 0.0; $ffCpu = 0.0; $ffCount = 0
    $avail = 0.0; $level = 0; $temp = 0.0
    $block = 0

    foreach ($line in $top) {
        if ($line -match '^Tasks:') { $block++; continue }
        if ($block -lt 2) { continue }               # only the last sample window
        if ($line -notmatch 'imagecompressor|libffmpeg') { continue }
        $t = @(($line.Trim() -split '\s+'))
        if ($t.Count -lt 11) { continue }
        if ($t[8] -notmatch '^[0-9.]+') { continue }
        $cpu = [double]$t[8]
        $res = To-MB $t[5]
        $argStr = ($t[11..($t.Count - 1)] -join ' ')
        # FFmpeg child first: its path also contains the package name
        if ($argStr -match 'libffmpeg\.so|/ffmpeg') {
            $ffCount++
            $ffCpu += $cpu
        } else {
            $appCpu += $cpu
            $appRes += $res
        }
    }

    foreach ($line in $mem) {
        if ($line -match 'MemAvailable:\s+(\d+)\s+kB') { $avail = [math]::Round([double]$Matches[1] / 1024, 1) }
    }
    foreach ($line in $bat) {
        if ($line -match '^\s*level:\s*(\d+)') { $level = [int]$Matches[1] }
        if ($line -match '^\s*temperature:\s*(\d+)') { $temp = [math]::Round([int]$Matches[1] / 10.0, 1) }
    }

    $javaMb = ""; $nativeMb = ""; $pssMb = ""
    if ($i -eq 1 -or ($i % 15) -eq 0) {
        $mi = & $Adb shell "dumpsys meminfo $Pkg" 2>$null
        $lastPss = @{ java = ""; native = ""; total = "" }
        foreach ($line in $mi) {
            if ($line -match '^\s*Java Heap:\s+(\d+)') { $lastPss.java = [math]::Round([int]$Matches[1] / 1024, 1) }
            if ($line -match '^\s*Native Heap:\s+(\d+)') { $lastPss.native = [math]::Round([int]$Matches[1] / 1024, 1) }
            if ($line -match '^\s*TOTAL PSS:\s+(\d+)') { $lastPss.total = [math]::Round([int]$Matches[1] / 1024, 1) }
        }
    }
    if ($lastPss) { $javaMb = $lastPss.java; $nativeMb = $lastPss.native; $pssMb = $lastPss.total }

    Add-Content -Path $out -Value "$(Get-Date -Format 'HH:mm:ss'),$elapsed,$appCpu,$appRes,$ffCount,$ffCpu,$avail,$level,$temp,$javaMb,$nativeMb,$pssMb" -Encoding ASCII

    if ($appCpu -gt $peak.appCpu) { $peak.appCpu = $appCpu }
    if ($appRes -gt $peak.appRes) { $peak.appRes = $appRes }
    if ($ffCpu -gt $peak.ffCpu) { $peak.ffCpu = $ffCpu }
    if ($ffCount -gt $peak.ffCount) { $peak.ffCount = $ffCount }
    if ($avail -gt 0 -and $avail -lt $peak.minAvail) { $peak.minAvail = $avail }
    if ($temp -gt $peak.maxTemp) { $peak.maxTemp = $temp }
    if ($pssMb -ne "" -and [double]$pssMb -gt $peak.pss) { $peak.pss = [double]$pssMb }

    Write-Host ("{0}s app={1}%/{2}MB ffmpeg={3}/{4}% avail={5}MB bat={6}%/{7}C" -f `
        $elapsed, $appCpu, $appRes, $ffCount, $ffCpu, $avail, $level, $temp)
    Start-Sleep -Seconds $IntervalSec
    if ($Samples -gt 0 -and $i -ge $Samples) { break }
}

Write-Host ""
Write-Host "==== SUMMARY ===="
Write-Host ("samples={0} duration={1}s" -f $i, [math]::Round(((Get-Date) - $start).TotalSeconds, 1))
Write-Host ("app cpu peak={0}%  app res peak={1}MB" -f $peak.appCpu, $peak.appRes)
Write-Host ("ffmpeg concurrency peak={0}  ffmpeg cpu peak={1}%" -f $peak.ffCount, $peak.ffCpu)
Write-Host ("min MemAvailable={0}MB  max battery temp={1}C  max TOTAL PSS={2}MB" -f $peak.minAvail, $peak.maxTemp, $peak.pss)
Write-Host ("csv={0}" -f $out)
