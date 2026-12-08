# Runs asr_cloud_bench.ts with the cloud ASR keys read from the Windows user environment
# (so a shell opened before the keys were saved still works). Keys are never printed.
# Usage: powershell -File asr_cloud_run.ps1 <list|folder> <out.csv> [extra args for the bench]
param([Parameter(Mandatory)][string]$Source, [Parameter(Mandatory)][string]$Out, [Parameter(ValueFromRemainingArguments)][string[]]$Rest)
foreach ($n in 'SONIOX_API_KEY', 'ASSEMBLYAI_API_KEY', 'ELEVENLABS_STT_API_KEY') {
    $v = [Environment]::GetEnvironmentVariable($n, 'User')
    if ($v) { Set-Item -Path "Env:$n" -Value $v } else { Write-Warning "$n is not set" }
}
Set-Location $PSScriptRoot
deno run --allow-net --allow-env --allow-read --allow-write asr_cloud_bench.ts $Source $Out @Rest
