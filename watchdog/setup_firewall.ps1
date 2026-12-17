# Private-profile inbound rules. Phones reach Media only.
param(
    [Parameter(Mandatory = $true)]
    [ipaddress]$TvIp,
    [ipaddress[]]$PhoneIp = @(),
    [ValidateRange(1, 65535)][int]$AsrPort = 8300,
    [ValidateRange(1, 65535)][int]$MediaPort = 8090,
    [ValidateRange(1, 65535)][int]$BrainPort = 8310
)

$ErrorActionPreference = "Stop"
if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
        ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Error "Administrator rights required. Re-run from an elevated prompt."
}

if (@($AsrPort, $MediaPort, $BrainPort | Sort-Object -Unique).Count -ne 3) {
    throw 'The three service ports must be distinct.'
}

$tvAddress = $TvIp.ToString()
$mediaAddresses = @($tvAddress) + @($PhoneIp | ForEach-Object { $_.ToString() })
$rules = @(
    @{ Name = "KMTV-ASR-8300"; Port = $AsrPort; Addresses = @($tvAddress) },
    @{ Name = "KMTV-Media-8090"; Port = $MediaPort; Addresses = $mediaAddresses },
    @{ Name = "KMTV-Brain-8310"; Port = $BrainPort; Addresses = @($tvAddress) }
)

foreach ($r in $rules) {
    $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
    if ($existing) { Remove-NetFirewallRule -DisplayName $r.Name }
    New-NetFirewallRule -DisplayName $r.Name `
        -Direction Inbound -Protocol TCP -LocalPort $r.Port `
        -RemoteAddress $r.Addresses -Profile Private -Action Allow | Out-Null
    Write-Host ("rule {0}: TCP {1} in, Private only, remote {2}" -f $r.Name, $r.Port, ($r.Addresses -join ', '))
}

Get-NetConnectionProfile | ForEach-Object {
    if ($_.NetworkCategory -ne "Private") {
        Write-Warning ("Profile '{0}' is '{1}' - Private-only rules will NOT match." -f $_.Name, $_.NetworkCategory)
    }
}
Write-Host "Done."
