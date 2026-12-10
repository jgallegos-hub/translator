# Runs asr_turns_bench.ts for several turn-detection configs in parallel (separate sessions), with the
# AssemblyAI key read from the Windows user environment (never printed).
# Usage: powershell -File asr_turns_run.ps1 <list> <outPrefix> [extra args for every config]
param([Parameter(Mandatory)][string]$Source, [Parameter(Mandatory)][string]$OutPrefix, [Parameter(ValueFromRemainingArguments)][string[]]$Rest)
$env:ASSEMBLYAI_API_KEY = [Environment]::GetEnvironmentVariable('ASSEMBLYAI_API_KEY', 'User')
Set-Location $PSScriptRoot
$configs = @{
    'balanced'     = @('--mode', 'balanced')
    'max_accuracy' = @('--mode', 'max_accuracy')
    'min_latency'  = @('--mode', 'min_latency')
    'bal_300_1500' = @('--mode', 'balanced', '--min-silence', '300', '--max-silence', '1500')
}
$jobs = foreach ($name in $configs.Keys) {
    $a = @('run', '--allow-net', '--allow-env', '--allow-read', '--allow-write', 'asr_turns_bench.ts', $Source, "${OutPrefix}_$name.json") + $configs[$name] + $Rest
    Start-Process deno -ArgumentList $a -NoNewWindow -PassThru -RedirectStandardError "${OutPrefix}_$name.log"
}
$jobs | Wait-Process
foreach ($name in $configs.Keys) { "== $name"; Get-Content "${OutPrefix}_$name.log" | Select-Object -Last 2 }
