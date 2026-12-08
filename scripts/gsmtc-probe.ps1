<#
.SYNOPSIS
    gsmtc-probe.ps1 - show what the Windows Tapedeck bridge sees via GSMTC.

.DESCRIPTION
    Diagnostic counterpart to scripts/mpris-probe.sh. Answers in one shot:
    "which Windows media sessions exist, which one would Tapedeck pick, and what would it draw?"

    Exit codes:
      0  at least one session found
      2  unsupported PowerShell runtime or Windows GSMTC unavailable
      3  GSMTC is available, but no media sessions are active

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1
    powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Playing
    powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Json
    powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Watch
    powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Ignore "chrome|edge"
#>
param(
    [switch]$Playing,
    [switch]$Json,
    [switch]$Watch,
    [string]$Ignore = $env:GSMTC_IGNORE,
    [int]$IntervalMs = 1000
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

function Die([string]$Message, [int]$Code = 2) {
    [Console]::Error.WriteLine("error: $Message")
    exit $Code
}

if ($PSVersionTable.PSEdition -ne 'Desktop') {
    Die "WinRT GSMTC requires Windows PowerShell 5.1 (powershell.exe), not PowerShell Core ($($PSVersionTable.PSVersion)). Re-run with: powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1" 2
}

try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
    $null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType=WindowsRuntime]
} catch {
    Die "Windows GSMTC WinRT APIs unavailable (requires Windows 10 1809+ with Media Feature Pack): $($_.Exception.Message)" 2
}

$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]

function Await-WinRt($Op, [Type]$ResultType, [int]$TimeoutMs = 2000) {
    $task = $asTaskGeneric.MakeGenericMethod($ResultType).Invoke($null, @($Op))
    if (-not $task.Wait($TimeoutMs)) {
        return $null
    }
    return $task.Result
}

$mgrType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]
$propsType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties]
$minEpoch = [DateTimeOffset]::new(1971, 1, 1, 0, 0, 0, [TimeSpan]::Zero)

try {
    $mgr = Await-WinRt ($mgrType::RequestAsync()) $mgrType 5000
    if ($null -eq $mgr) {
        Die "Timed out requesting Windows GSMTC session manager." 2
    }
} catch {
    Die "Cannot access Windows GSMTC sessions: $($_.Exception.Message)" 2
}

function Format-Time([double]$Seconds) {
    if ($Seconds -lt 0 -or [double]::IsNaN($Seconds) -or [double]::IsInfinity($Seconds)) {
        return '--:--'
    }
    $total = [long][Math]::Floor($Seconds)
    return '{0}:{1:00}' -f ([long][Math]::Floor($total / 60)), ($total % 60)
}

function Get-StateRank([string]$Status) {
    switch ($Status.ToLowerInvariant()) {
        'playing' { return 3 }
        'paused'  { return 2 }
        default   { return 1 }
    }
}

function Get-EffectivePosSec($Session, [long]$NowMs) {
    $durMs = [Math]::Max(0L, $Session.endMs - $Session.startMs)
    $baseSec = [Math]::Max(0.0, ($Session.posMs - $Session.startMs) / 1000.0)
    $hasTimeline = ($durMs -gt 0L) -or ($Session.posMs -gt $Session.startMs)

    $pos = $baseSec
    if ($Session.status -eq 'Playing' -and $Session.updatedMs -gt 0L -and $hasTimeline) {
        $deltaSec = [Math]::Max(0.0, ($NowMs - $Session.updatedMs) / 1000.0)
        $rate = if ($Session.rate -gt 0.0) { $Session.rate } else { 1.0 }
        $pos = $baseSec + ($deltaSec * $rate)
    }
    if ($durMs -gt 0L) {
        return [Math]::Min($pos, $durMs / 1000.0)
    }
    return $pos
}

function Collect-Snapshot {
    $cur = $mgr.GetCurrentSession()
    $curId = if ($null -ne $cur) { [string]$cur.SourceAppUserModelId } else { '' }
    $items = New-Object System.Collections.ArrayList

    foreach ($s in @($mgr.GetSessions())) {
        if ($null -eq $s) { continue }
        try {
            $appId = [string]$s.SourceAppUserModelId
            if ([string]::IsNullOrWhiteSpace($appId)) { continue }
            if (-not [string]::IsNullOrEmpty($Ignore) -and ($appId -match $Ignore)) { continue }

            $info = $s.GetPlaybackInfo()
            $tl = $s.GetTimelineProperties()
            $props = Await-WinRt ($s.TryGetMediaPropertiesAsync()) $propsType 1500

            $status = if ($null -ne $info) { [string]$info.PlaybackStatus } else { 'Stopped' }
            $rate = if ($null -ne $info -and $null -ne $info.PlaybackRate) { [double]$info.PlaybackRate } else { 1.0 }

            $startMs = 0L; $endMs = 0L; $posMs = 0L; $updatedMs = 0L
            if ($null -ne $tl) {
                $startMs = [long][Math]::Round($tl.StartTime.TotalMilliseconds)
                $endMs = [long][Math]::Round($tl.EndTime.TotalMilliseconds)
                $posMs = [long][Math]::Round($tl.Position.TotalMilliseconds)
                if ($tl.LastUpdatedTime -gt $minEpoch) {
                    $updatedMs = [long]$tl.LastUpdatedTime.ToUnixTimeMilliseconds()
                }
            }

            $null = $items.Add([ordered]@{
                appId       = $appId
                isCurrent   = ($appId -eq $curId)
                status      = $status
                title       = if ($null -ne $props -and $null -ne $props.Title) { [string]$props.Title } else { '' }
                artist      = if ($null -ne $props -and $null -ne $props.Artist) { [string]$props.Artist } else { '' }
                album       = if ($null -ne $props -and $null -ne $props.AlbumTitle) { [string]$props.AlbumTitle } else { '' }
                albumArtist = if ($null -ne $props -and $null -ne $props.AlbumArtist) { [string]$props.AlbumArtist } else { '' }
                startMs     = $startMs
                endMs       = $endMs
                posMs       = $posMs
                updatedMs   = $updatedMs
                rate        = $rate
            })
        } catch {
            continue
        }
    }

    return [ordered]@{
        type     = 'sessions'
        nowMs    = [long][DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        sessions = @($items.ToArray())
    }
}

function Elect-Session($Sessions) {
    if ($Sessions.Count -eq 0) { return $null }
    return ($Sessions | Sort-Object `
        @{ Expression = { -(Get-StateRank $_.status) } }, `
        @{ Expression = { if ([string]::IsNullOrWhiteSpace($_.title)) { 1 } else { 0 } } }, `
        @{ Expression = { if ($_.isCurrent) { 0 } else { 1 } } }, `
        @{ Expression = { $_.appId } } | Select-Object -First 1)
}

if ($Watch) {
    $sleepMs = [Math]::Max(250, $IntervalMs)
    if ($Json) {
        while ($true) {
            $snap = Collect-Snapshot
            [Console]::Out.WriteLine(($snap | ConvertTo-Json -Compress -Depth 5))
            [Console]::Out.Flush()
            Start-Sleep -Milliseconds $sleepMs
        }
    } else {
        Write-Output "Watching Windows GSMTC sessions every ${sleepMs}ms (Ctrl+C to stop)..."
        $lastSummary = ''
        while ($true) {
            $snap = Collect-Snapshot
            $best = Elect-Session $snap.sessions
            if ($null -eq $best) {
                $summary = "(no active sessions)"
            } else {
                $artist = if ($best.artist) { $best.artist } else { $best.albumArtist }
                $durSec = [Math]::Max(0L, $best.endMs - $best.startMs) / 1000.0
                $posSec = Get-EffectivePosSec $best $snap.nowMs
                $timeStr = if ($durSec -gt 0) { "$(Format-Time $posSec) / $(Format-Time $durSec)" } else { Format-Time $posSec }
                $summary = "$($best.appId) [$($best.status)] $($best.title) - $artist ($timeStr)"
            }
            if ($summary -ne $lastSummary) {
                [Console]::Out.WriteLine("$(Get-Date -Format 'HH:mm:ss')  $summary")
                [Console]::Out.Flush()
                $lastSummary = $summary
            }
            Start-Sleep -Milliseconds $sleepMs
        }
    }
    exit 0
}

$snap = Collect-Snapshot
$sessions = $snap.sessions

if ($Json) {
    [Console]::Out.WriteLine(($snap | ConvertTo-Json -Compress -Depth 5))
    if ($sessions.Count -eq 0) { exit 3 }
    exit 0
}

if ($sessions.Count -eq 0) {
    if (-not $Playing) {
        Write-Output "No active Windows GSMTC media sessions."
        Write-Output ""
        Write-Output "  Checks:"
        Write-Output "    1. Is media currently playing or paused? Browsers only register a session while media is active."
        Write-Output "    2. Does the player appear in Windows' volume/media flyout (Win+A or media keys)?"
        Write-Output "    3. Classic players like Foobar2000 or MusicBee may need a SMTC plugin enabled."
    }
    exit 3
}

$best = Elect-Session $sessions

if ($Playing) {
    if ($null -eq $best) {
        Write-Output "none"
        exit 0
    }
    $artist = if ($best.artist) { $best.artist } else { $best.albumArtist }
    $durSec = [Math]::Max(0L, $best.endMs - $best.startMs) / 1000.0
    $posSec = Get-EffectivePosSec $best $snap.nowMs
    $durFmt = if ($durSec -gt 0) { Format-Time $durSec } else { '--:--' }
    if ([string]::IsNullOrWhiteSpace($best.title)) {
        Write-Output "$($best.appId)`t$($best.status)`t"
    } else {
        Write-Output "$($best.appId)`t$($best.status)`t$(Format-Time $posSec)`t$durFmt`t$($best.title) - $artist"
    }
    exit 0
}

Write-Output "runtime  : Windows PowerShell $($PSVersionTable.PSVersion)"
Write-Output "sessions : $($sessions.Count)"
Write-Output ""

$idx = 1
foreach ($s in $sessions) {
    $marker = if ($s.isCurrent) { " (system current)" } else { "" }
    Write-Output "[$idx] $($s.appId)$marker"
    Write-Output "    state  : $($s.status)"
    if ([string]::IsNullOrWhiteSpace($s.title)) {
        Write-Output "    track  : -  (no metadata: idle session or untitled stream)"
        Write-Output ""
        $idx++
        continue
    }
    $artist = if ($s.artist) { $s.artist } else { $s.albumArtist }
    $durSec = [Math]::Max(0L, $s.endMs - $s.startMs) / 1000.0
    $posSec = Get-EffectivePosSec $s $snap.nowMs
    $durFmt = if ($durSec -gt 0) { Format-Time $durSec } else { '--:--' }
    $updStr = if ($s.updatedMs -gt 0) {
        [DateTimeOffset]::FromUnixTimeMilliseconds($s.updatedMs).ToLocalTime().ToString('HH:mm:ss.fff')
    } else {
        'unset'
    }
    Write-Output "    title  : $($s.title)"
    Write-Output "    artist : $(if ($artist) { $artist } else { '-' })"
    Write-Output "    album  : $(if ($s.album) { $s.album } else { '-' })"
    Write-Output "    time   : $(Format-Time $posSec) / $durFmt   (raw $($s.posMs)ms, updated $updStr, rate $($s.rate))"
    Write-Output ""
    $idx++
}

if ($null -eq $best -or $best.status -eq 'Stopped' -or $best.status -eq 'Closed' -or $best.status -eq 'Opened') {
    Write-Output "Tapedeck would show: nothing (no session is Playing or Paused)"
} elseif ([string]::IsNullOrWhiteSpace($best.title)) {
    Write-Output "Tapedeck would show: nothing ($($best.appId) has no track metadata)"
} else {
    $artist = if ($best.artist) { $best.artist } else { $best.albumArtist }
    $heading = if ($artist) { "$($best.title) - $artist" } else { $best.title }
    $border = if ($best.status -eq 'Playing') { 'pink' } else { 'amber' }
    $durSec = [Math]::Max(0L, $best.endMs - $best.startMs) / 1000.0
    $posSec = Get-EffectivePosSec $best $snap.nowMs
    $durFmt = if ($durSec -gt 0) { Format-Time $durSec } else { '--:--' }
    Write-Output "Tapedeck would mirror: $($best.appId)"
    Write-Output "  heading: $heading"
    Write-Output "  border : $border"
    Write-Output "  time   : $(Format-Time $posSec) / $durFmt"
    if ($durSec -le 0) {
        Write-Output "  note   : no duration reported, so the HUD shows elapsed time only (or hides if 0)"
    }
}
exit 0
