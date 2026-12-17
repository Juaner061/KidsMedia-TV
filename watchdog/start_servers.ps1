# 幂等启动三条守护链，重复登录/手动触发不叠加 supervisor。
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$logDirectory = Join-Path $PSScriptRoot 'logs'
$launcherMutex = [Threading.Mutex]::new($false, 'Local\KMTV-PCServers-Launcher')
$acquired = $false
try {
    $acquired = $launcherMutex.WaitOne(10000)
    if (-not $acquired) { throw 'Another backend launcher is busy.' }
    New-Item -ItemType Directory -Path $logDirectory -Force | Out-Null
    $services = @(
        @{ Name = 'asr'; Script = 'core\asr\asr_server.py' },
        @{ Name = 'media'; Script = 'media\media_server.py' },
        @{ Name = 'brain'; Script = 'brain\brain_server.py' }
    )
    foreach ($service in $services) {
        $scriptPath = Join-Path $projectRoot $service.Script
        $existing = Get-CimInstance Win32_Process -Filter "Name = 'cmd.exe'" |
            Where-Object { $_.CommandLine -and $_.CommandLine.Contains('run_one.bat') -and $_.CommandLine.Contains($scriptPath) }
        if ($existing) {
            Write-Output "$($service.Name): supervisor already running"
            continue
        }
        $wrapper = Join-Path $PSScriptRoot 'run_one.bat'
        $logPath = Join-Path $logDirectory "$($service.Name).log"
        $arguments = '/c ""{0}" "{1}" "{2}""' -f $wrapper, $logPath, $scriptPath
        Start-Process -FilePath $env:ComSpec -ArgumentList $arguments -WorkingDirectory $projectRoot -WindowStyle Hidden
        Write-Output "$($service.Name): supervisor started"
    }
}
finally {
    if ($acquired) { $launcherMutex.ReleaseMutex() }
    $launcherMutex.Dispose()
}
