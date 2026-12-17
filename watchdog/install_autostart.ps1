# Register a Task Scheduler logon task that auto-starts the PC backend.
# The backend itself restarts crashed servers via watchdog\run_one.bat (5s loop),
# so Task Scheduler only needs to launch pc_servers.vbs once at logon.
# Run as Administrator:  powershell -ExecutionPolicy Bypass -File install_autostart.ps1
$ErrorActionPreference = "Stop"
if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
        ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Error "Administrator rights required. Re-run from an elevated prompt."
}

$name = "KMTV-PCServers"
$vbs  = Join-Path $PSScriptRoot "pc_servers.vbs"
$dir  = $PSScriptRoot

$action  = New-ScheduledTaskAction -Execute "wscript.exe" -Argument "`"$vbs`"" -WorkingDirectory $dir
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
    -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew

Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger `
    -Settings $settings -Description "TV Assistant PC backend (asr/media/brain, restart-on-crash)" -Force | Out-Null
Write-Host "Task '$name' registered: starts backend at logon for $env:USERNAME."
Write-Host "Start now:  Start-ScheduledTask -TaskName $name"
