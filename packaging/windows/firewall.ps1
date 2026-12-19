$ErrorActionPreference = 'Stop'
$principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    $script = '"' + $PSCommandPath + '"'
    Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -Wait -ArgumentList @(
        '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $script
    )
    exit
}
$python = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'runtime\python.exe')).Path
$bytes = [Text.Encoding]::UTF8.GetBytes($python.ToLowerInvariant())
$hash = [Security.Cryptography.SHA256]::Create()
try { $id = [BitConverter]::ToString($hash.ComputeHash($bytes)).Replace('-', '').Substring(0, 16) }
finally { $hash.Dispose() }
$name = "KidsMediaTV-$id"
$rule = Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue
if ($null -eq $rule) {
    New-NetFirewallRule -Name $name -DisplayName 'KidsMedia TV home network' -Program $python -Direction Inbound -Action Allow -Protocol TCP -LocalPort 28090,28300,28310 -RemoteAddress LocalSubnet -Profile Private | Out-Null
} else {
    Enable-NetFirewallRule -Name $name
}
