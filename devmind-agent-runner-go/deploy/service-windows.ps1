[CmdletBinding()]
param(
    [Parameter(Mandatory, Position = 0)]
    [ValidateSet('install', 'render', 'start', 'stop', 'restart', 'status', 'logs', 'uninstall')]
    [string]$Command,

    [ValidatePattern('^[A-Za-z0-9_.-]+$')]
    [string]$Name = 'devmind-agent-runner-go',

    [System.Management.Automation.PSCredential]$Credential
)

$ErrorActionPreference = 'Stop'
$Runner = Join-Path $PSScriptRoot 'devmind-agent-runner-go.exe'
$Config = Join-Path $PSScriptRoot 'runner.json'
$Log = Join-Path $PSScriptRoot 'logs\runner.log'
$BinaryPath = '"{0}" -service "{1}" -config "{2}" -log-file "{3}"' -f $Runner, $Name, $Config, $Log

function Invoke-ServiceControl {
    & "$env:SystemRoot\System32\sc.exe" @args
    if ($LASTEXITCODE -ne 0) { throw "Service Control Manager command failed with code $LASTEXITCODE" }
}

function Get-RunnerService {
    $entry = Get-CimInstance Win32_Service -Filter "Name='$Name'"
    if (!$entry -or $entry.PathName -ne $BinaryPath) {
        throw "Service $Name does not belong to this runner directory"
    }
    Get-Service -Name $Name
}

switch ($Command) {
    'render' { $BinaryPath }
    'install' {
        if (!$Credential) {
            throw 'Supply -Credential for the Windows account that will run Claude'
        }
        if (Get-Service -Name $Name -ErrorAction SilentlyContinue) {
            throw "Service $Name already exists"
        }
        # Validate with the installer account. The service account also needs access to these paths.
        $savedToken = $env:DEVMIND_RUNNER_TOKEN
        try {
            Remove-Item Env:DEVMIND_RUNNER_TOKEN -ErrorAction SilentlyContinue
            & $Runner -config $Config -check-config
            if ($LASTEXITCODE -ne 0) { throw 'Invalid runner configuration' }
        } finally {
            $env:DEVMIND_RUNNER_TOKEN = $savedToken
        }
        New-Service -Name $Name -DisplayName "DevMind Go Agent Runner ($Name)" -BinaryPathName $BinaryPath `
            -Credential $Credential -StartupType Automatic | Out-Null
        try {
            Invoke-ServiceControl failure $Name 'reset=' 86400 'actions=' 'restart/5000/restart/5000/restart/5000'
            Invoke-ServiceControl failureflag $Name 1
        } catch {
            Invoke-ServiceControl delete $Name
            throw
        }
        Get-RunnerService | Start-Service
    }
    'start' { Get-RunnerService | Start-Service }
    'stop' { Get-RunnerService | Stop-Service }
    'restart' { Get-RunnerService | Restart-Service }
    'status' { Get-RunnerService }
    'logs' { Get-RunnerService | Out-Null; Get-Content -LiteralPath $Log -Tail 50 -Wait }
    'uninstall' {
        $service = Get-RunnerService
        $service | Stop-Service
        $service.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
        Invoke-ServiceControl delete $Name
    }
}
