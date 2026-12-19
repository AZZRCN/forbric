# Collect the Toolkit spike evidence from both launches into one file.
# Reads: run summary, game latest.log, proof.json, patches.json.
# Does not turn absence into a pass: it prints "MISSING" for every expected artifact.
param(
    [string]$Run1 = 'E:\forbric\toolkit\evidence\run1',
    [string]$Run2 = 'E:\forbric\toolkit\evidence\run2',
    [string]$OutFile = 'E:\forbric\toolkit\evidence\PROOF-LINES.txt'
)

$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)
$lines = New-Object System.Collections.Generic.List[string]

$lines.Add("# Toolkit spike-1 evidence collected $(Get-Date -Format o)")
$lines.Add('')

foreach ($run in @(@{Name='run1'; Dir=$Run1}, @{Name='run2'; Dir=$Run2})) {
    $lines.Add("## $($run.Name)  $($run.Dir)")
    $summary = Join-Path $run.Dir 'run-summary.json'
    if (Test-Path $summary) {
        $s = Get-Content -LiteralPath $summary -Raw -Encoding UTF8 | ConvertFrom-Json
        $lines.Add("worldLoaded=$($s.worldLoaded) exitReason=$($s.exitReason) screenshots=$($s.screenshots) failureReason=$($s.failureReason)")
    } else {
        $lines.Add('run-summary.json: MISSING')
    }
    $pattern = '\[Toolkit(Index|Proof|Patch)?\]|HardnessProbe|SelfTest|IndexProbe'
    $matched = 0
    foreach ($logName in @('client-stdout.log', 'latest.log', 'hidden-desktop.log')) {
        $log = Join-Path $run.Dir $logName
        if (-not (Test-Path $log)) {
            $lines.Add("$logName`: MISSING")
            continue
        }
        $hits = @(Select-String -LiteralPath $log -Pattern $pattern | ForEach-Object { $_.Line })
        $lines.Add("--- $logName hits=$($hits.Count) ---")
        foreach ($line in $hits) {
            $lines.Add($line)
            $matched++
        }
    }
    $lines.Add("total toolkit lines matched=$matched")
    foreach ($name in @('proof.json', 'patches.json')) {
        $candidate = Join-Path $run.Dir $name
        if (-not (Test-Path $candidate)) {
            $gameCandidate = Join-Path (Join-Path $run.Dir 'game') $name
            if (Test-Path $gameCandidate) { $candidate = $gameCandidate }
        }
        if (-not (Test-Path $candidate)) {
            $g = if ($run.Name -eq 'run1') { 'C:\temp\toolkit-gd1\toolkit' } else { 'C:\temp\toolkit-gd2\toolkit' }
            $liveCandidate = Join-Path $g $name
            if (Test-Path $liveCandidate) { $candidate = $liveCandidate }
        }
        if (Test-Path $candidate) {
            $lines.Add("--- $name ($candidate) ---")
            $lines.Add((Get-Content -LiteralPath $candidate -Raw -Encoding UTF8))
        } else {
            $lines.Add("$name`: MISSING (also copy the game's toolkit/ directory here)")
        }
    }
    $lines.Add('')
}

[System.IO.File]::WriteAllLines($OutFile, $lines, $utf8)
Write-Host "wrote $OutFile ($($lines.Count) lines)"
