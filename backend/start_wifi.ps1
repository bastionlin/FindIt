$ErrorActionPreference = "Stop"

$backend = Split-Path -Parent $MyInvocation.MyCommand.Path
$python = Join-Path $backend ".venv\Scripts\python.exe"
$envFile = Join-Path $backend ".env"
$exampleFile = Join-Path $backend ".env.example"

if (-not (Test-Path -LiteralPath $python)) {
    throw "FindIt's Python environment is missing. Follow the Windows setup steps in README.md first."
}
if (-not (Test-Path -LiteralPath $envFile)) {
    Copy-Item -LiteralPath $exampleFile -Destination $envFile
}

$basePython = $python
try {
    $resolvedBase = (& $python -c "import sys; print(sys._base_executable)" 2>$null | Out-String).Trim()
    if ($resolvedBase -and (Test-Path -LiteralPath $resolvedBase)) {
        $basePython = $resolvedBase
    }
} catch {
    $basePython = $python
}

$lines = [System.Collections.Generic.List[string]]::new()
foreach ($line in [System.IO.File]::ReadAllLines($envFile)) {
    $lines.Add($line)
}

$accessCode = ""
for ($index = 0; $index -lt $lines.Count; $index++) {
    $match = [regex]::Match($lines[$index], '^\s*FINDIT_ACCESS_CODE\s*=(.*)$')
    if ($match.Success) {
        $accessCode = $match.Groups[1].Value.Trim().Trim('"').Trim("'")
        if ($accessCode) { break }
    }
}

if (-not $accessCode) {
    $bytes = [byte[]]::new(32)
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    $accessCode = [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')

    $updated = $false
    for ($index = 0; $index -lt $lines.Count; $index++) {
        if ([regex]::IsMatch($lines[$index], '^\s*FINDIT_ACCESS_CODE\s*=')) {
            $lines[$index] = "FINDIT_ACCESS_CODE=$accessCode"
            $updated = $true
        }
    }
    if (-not $updated) { $lines.Add("FINDIT_ACCESS_CODE=$accessCode") }
    [System.IO.File]::WriteAllLines($envFile, $lines, [System.Text.UTF8Encoding]::new($false))
}

$port = 8765
for ($index = 0; $index -lt $lines.Count; $index++) {
    $portMatch = [regex]::Match($lines[$index], '^\s*FINDIT_PORT\s*=\s*(\d+)\s*$')
    if ($portMatch.Success) {
        $parsedPort = [int]$portMatch.Groups[1].Value
        if ($parsedPort -ge 1 -and $parsedPort -le 65535) { $port = $parsedPort }
        break
    }
}

$env:FINDIT_ACCESS_CODE = $accessCode
$env:FINDIT_ADVERTISE = "1"
$env:FINDIT_PORT = "$port"

$lanUrls = @()
$providerLabel = "local"
try {
    $info = & $python -c "import sys; sys.path.insert(0, r'$backend'); import server; print(server.active_provider()); print('\n'.join(server.local_lan_ips()))" 2>$null
    $infoLines = @($info)
    if ($infoLines.Count -gt 0 -and "$($infoLines[0])".Trim()) {
        $providerLabel = "$($infoLines[0])".Trim()
    }
    for ($i = 1; $i -lt $infoLines.Count; $i++) {
        $trimmed = "$($infoLines[$i])".Trim()
        if ($trimmed) { $lanUrls += "http://${trimmed}:$port" }
    }
} catch {
    # Fallback to manual IP lookup if Python probe fails.
}

function Test-RuleMatchesProgram($ruleName, $expectedProgram) {
    $rule = Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue
    if (-not $rule) { return $false }
    $appFilter = Get-NetFirewallApplicationFilter -AssociatedNetFirewallRule $rule -ErrorAction SilentlyContinue
    if (-not $appFilter) { return $false }
    return ($appFilter.Program -contains $expectedProgram)
}

$ruleTcp = "FindIt Vision TCP $port (Private LAN)"
$ruleUdp = "FindIt Discovery UDP 8766 (Private LAN)"
$adminRole = [Security.Principal.WindowsBuiltInRole]::Administrator
$principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
$ruleCommands = @"
Remove-NetFirewallRule -DisplayName '$ruleTcp' -ErrorAction SilentlyContinue
Remove-NetFirewallRule -DisplayName '$ruleUdp' -ErrorAction SilentlyContinue
New-NetFirewallRule -DisplayName '$ruleTcp' -Direction Inbound -Action Allow -Protocol TCP -LocalPort $port -Profile Private -RemoteAddress LocalSubnet -Program '$basePython' -ErrorAction Stop | Out-Null
New-NetFirewallRule -DisplayName '$ruleUdp' -Direction Inbound -Action Allow -Protocol UDP -LocalPort 8766 -Profile Private -RemoteAddress LocalSubnet -Program '$basePython' -ErrorAction Stop | Out-Null
"@

try {
    $tcpOk = Test-RuleMatchesProgram $ruleTcp $basePython
    $udpOk = Test-RuleMatchesProgram $ruleUdp $basePython
    if (-not $tcpOk -or -not $udpOk) {
        if ($principal.IsInRole($adminRole)) {
            Invoke-Expression $ruleCommands
        } else {
            Write-Host "Windows will ask once for permission to add FindIt rules limited to this PC's Private network."
            $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($ruleCommands))
            Start-Process -FilePath (Join-Path $PSHOME "powershell.exe") -Verb RunAs -WindowStyle Hidden -Wait -ArgumentList @("-NoProfile", "-EncodedCommand", $encoded)
        }
    }
} catch {
    Write-Warning "The firewall rules could not be added. If the phone cannot connect, allow TCP $port and UDP 8766 on a Private network."
}

try {
    $publicProfiles = Get-NetConnectionProfile | Where-Object { $_.NetworkCategory -eq "Public" }
    if ($publicProfiles) {
        Write-Warning "Windows currently marks a connected network as Public. The FindIt firewall rules only allow Private networks."
        Write-Host "For a trusted home network, change its profile to Private in Windows Settings > Network & internet."
    }
} catch {
    # Network profile inspection is optional; the server can still start.
}

Write-Host ""
Write-Host "FindIt Wi-Fi server (provider: $providerLabel)"
if ($lanUrls.Count -gt 0) {
    Write-Host "Server URL(s): $($lanUrls -join ', ')"
} else {
    Write-Host "Server URL: http://<your-pc-lan-ip>:$port"
}
Write-Host "Access code: $accessCode"
Write-Host "On the phone, open FindIt Settings > Find computer on Wi-Fi (or enter a Server URL above),"
Write-Host "enter the access code above, then tap Check connection and Save."
Write-Host "Keep this window open while using the app."
Write-Host ""

Push-Location $backend
try {
    & $python -m uvicorn server:app --host 0.0.0.0 --port $port
} finally {
    Pop-Location
}
