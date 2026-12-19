$ErrorActionPreference = 'Stop'
$principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    $script = '"' + $PSCommandPath + '"'
    $child = Start-Process powershell.exe -PassThru -Verb RunAs -WindowStyle Hidden -Wait -ArgumentList @(
        '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $script
    )
    if ($child.ExitCode -ne 0) { throw 'Firewall setup failed. Check administrator approval.' }
    Write-Output 'Private home network rules installed.'
    if (!(Get-NetConnectionProfile | Where-Object NetworkCategory -eq Private)) {
        Write-Warning 'No Private network is active. Check your Windows network profile.'
    }
    exit
}
$python = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'runtime\python.exe')).Path
$bytes = [Text.Encoding]::UTF8.GetBytes($python.ToLowerInvariant())
$hash = [Security.Cryptography.SHA256]::Create()
try { $id = [BitConverter]::ToString($hash.ComputeHash($bytes)).Replace('-', '').Substring(0, 16) }
finally { $hash.Dispose() }
$name = "KidsMediaTV-$id"
foreach ($protocol in 'TCP', 'UDP') {
    $ruleName = "$name-$protocol"
    $ports = if ($protocol -eq 'TCP') { 28090,28091,28300,28310 } else { 28091 }
    if (Get-NetFirewallRule -Name $ruleName -ErrorAction SilentlyContinue) {
        Enable-NetFirewallRule -Name $ruleName
    } else {
        New-NetFirewallRule -Name $ruleName -DisplayName "KidsMedia TV home network $protocol" `
            -Program $python -Direction Inbound -Action Allow -Protocol $protocol -LocalPort $ports `
            -RemoteAddress LocalSubnet -Profile Private | Out-Null
    }
}
