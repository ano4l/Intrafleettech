# Writes deploy/.env with random secrets. Usage: deploy/new-env.ps1 -AdminEmail admin@your-domain
# Refuses to replace an existing file: its passwords are already inside the database volume.
param([Parameter(Mandatory = $true)][string]$AdminEmail)
$ErrorActionPreference = "Stop"
$target = Join-Path $PSScriptRoot ".env"
if (Test-Path $target) { throw "deploy/.env already exists; not replacing it" }

function New-Secret([int]$bytes) {
    $buffer = New-Object byte[] $bytes
    $generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $generator.GetBytes($buffer) } finally { $generator.Dispose() }
    return -join ($buffer | ForEach-Object { $_.ToString("x2") })
}

$lines = @(
    "POSTGRES_PASSWORD=$(New-Secret 24)",
    "IFT_OWNER_PASSWORD=$(New-Secret 24)",
    "IFT_APP_PASSWORD=$(New-Secret 24)",
    "IFT_SYSTEM_PASSWORD=$(New-Secret 24)",
    "TRACCAR_DB_PASSWORD=$(New-Secret 24)",
    "IFT_TRACCAR_READER_PASSWORD=$(New-Secret 24)",
    "IFT_INGEST_SECRET=$(New-Secret 32)",
    "IFT_JWT_SECRET=$(New-Secret 48)",
    "IFT_ADMIN_EMAIL=$AdminEmail",
    "IFT_ADMIN_PASSWORD=$(New-Secret 12)",
    "TRACCAR_ADMIN_EMAIL=gateway@intrafleettech.invalid",
    "TRACCAR_ADMIN_PASSWORD=$(New-Secret 24)"
)
# No byte-order mark: docker compose would read it as part of the first name.
[System.IO.File]::WriteAllLines($target, $lines, (New-Object System.Text.UTF8Encoding($false)))
Write-Output "Wrote deploy/.env. The first administrator's password is in it (IFT_ADMIN_PASSWORD); change it after the first login."
