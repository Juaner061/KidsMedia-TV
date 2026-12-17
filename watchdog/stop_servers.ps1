# Stop only the launcher and service processes started for this checkout.
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$scriptPaths = @(
    (Join-Path $projectRoot 'core\asr\asr_server.py'),
    (Join-Path $projectRoot 'media\media_server.py'),
    (Join-Path $projectRoot 'brain\brain_server.py')
)
$scriptPattern = '(?:^|["\s])(?:' + (($scriptPaths | ForEach-Object { [regex]::Escape($_) }) -join '|') + ')(?=$|["\s])'
$wrapperPath = [regex]::Escape((Join-Path $PSScriptRoot 'run_one.bat'))

Get-CimInstance Win32_Process -Filter "Name = 'cmd.exe'" |
    Where-Object { $_.CommandLine -match $wrapperPath -and $_.CommandLine -match $scriptPattern } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -ErrorAction SilentlyContinue }

Get-CimInstance Win32_Process -Filter "Name LIKE 'python%.exe'" |
    Where-Object { $_.CommandLine -match $scriptPattern } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -ErrorAction SilentlyContinue }
