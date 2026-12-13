param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9_.:-]+$')]
    [string] $Serial,
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string] $Adb,
    [ValidateRange(2,30)]
    [int] $Seconds = 6,
    [ValidateSet('idle','scroll','transition','stream','overlay')]
    [string] $Phase = 'idle'
)

$ErrorActionPreference = 'Stop'
$adbPath = (Resolve-Path -LiteralPath $Adb).Path
$package = 'com.wangzan101.mika.dev'
$device = (& $adbPath -s $Serial get-state | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $device -ne 'device') { throw 'ADB device unavailable' }

function Measure-MikaFrames {
    param([string] $Executable, [string] $Device, [string] $Package)
    $raw = @(& $Executable -s $Device shell dumpsys gfxinfo $Package framestats)
    if ($LASTEXITCODE -ne 0) { throw 'gfxinfo failed' }
    $total = @($raw | Select-String -Pattern '^\s*Total frames rendered:\s*([0-9]+)\s*$')
    $owners = @($raw | Select-String -Pattern '^\*\* Graphics info for pid ([0-9]+) ')
    if ($owners.Count -ne 1 -or $total.Count -eq 0) { throw 'Missing or ambiguous process-level render counter' }
    $owner = [long]$owners[0].Matches[0].Groups[1].Value
    $line = $total[0].Matches[0]
    $frames = [System.Collections.Generic.HashSet[long]]::new()
    $columns = @()
    foreach ($entry in $raw) {
        if ($entry -match '^Flags,(?:[^,]+,)*IntendedVsync,') {
            $columns = $entry.TrimEnd(',').Split(',')
            continue
        }
        if ($entry -eq '---PROFILEDATA---') { $columns = @(); continue }
        if ($columns.Count -lt 3 -or $entry -notmatch '^0,') { continue }
        $vsync = [array]::IndexOf($columns, 'IntendedVsync')
        if ($vsync -lt 0) { continue }
        $fields = $entry.TrimEnd(',').Split(',')
        [long] $time = 0
        if ($fields.Count -eq $columns.Count -and
            [long]::TryParse($fields[$vsync], [ref] $time) -and $time -gt 0) {
            $null = $frames.Add($time)
        }
    }
    return @{ Pid = $owner; FrameCount = [long]$line.Groups[1].Value; Timestamps = $frames }
}

# Existing counters are read twice; no reset or setting mutation.
$first = Measure-MikaFrames $adbPath $Serial $package
$clock = [System.Diagnostics.Stopwatch]::StartNew()
Write-Information "Sampling $Phase for $Seconds seconds" -InformationAction Continue
Start-Sleep -Seconds $Seconds
$last = Measure-MikaFrames $adbPath $Serial $package
$clock.Stop()
$delta = $last.FrameCount - $first.FrameCount
if ($first.Pid -ne $last.Pid -or $delta -lt 0) { throw 'Mika process restarted; sample invalid' }
$new = @($last.Timestamps | Where-Object { -not $first.Timestamps.Contains($_) } | Sort-Object)
$intervals = @()
for ($i = 1; $i -lt $new.Count; ++$i) {
    $dt = ($new[$i] - $new[$i - 1]) / 1000000
    if ($dt -gt 0 -and $dt -lt 2000) { $intervals += $dt }
}
$number = [double]$clock.Elapsed.TotalSeconds
$median = $null
if ($intervals.Count -gt 0) {
    $ordered = @($intervals | Sort-Object)
    $mid = [int][Math]::Floor($ordered.Count / 2)
    $median = if ($ordered.Count % 2 -eq 0) {
        [Math]::Round(($ordered[$mid - 1] + $ordered[$mid]) / 2, 2)
    } else { [Math]::Round($ordered[$mid], 2) }
}
[pscustomobject]@{
    phase = $Phase
    duration_seconds = [Math]::Round($number,2)
    rendered_frames = $delta
    app_average_render_fps = [Math]::Round($delta / $number,2)
    new_timestamps_retained = $new.Count
    retained_median_app_vsync_gap_ms = $median
    panel_refresh_hz = $null
    observation = 'Process-wide HWUI activity only; not physical panel refresh, GPU-copy or per-surface proof.'
} | ConvertTo-Json
