#requires -Version 7.2
param([Parameter(Mandatory)][string]$OutputPath)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Security
$target = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputPath)
if ([IO.Path]::GetExtension($target) -ne '.html' -or [IO.File]::Exists($target)) { throw 'Choose a new .html file.' }
function Read-ReportPages {
    $bytes = [Security.Cryptography.ProtectedData]::Unprotect(
        [IO.File]::ReadAllBytes("$HOME\.codex\secrets\ezcall\connection-report-read.dpapi"), $null, 'CurrentUser')
    try {
        $headers = @{ Authorization = 'Bearer ' + [Convert]::ToHexString($bytes).ToLowerInvariant() }
        $base = 'https://ezcall-push.chbkn.dev/v1/reports'
        $url = $base
        $before = [long]::MaxValue
        do {
            $page = Invoke-RestMethod -Uri $url -Headers $headers -MaximumRedirection 0 -TimeoutSec 25 -MaximumRetryCount 2
            $page | ConvertTo-Json -Depth 30 -Compress
            if (!$page.next_before) { break }
            $next = [long]$page.next_before
            if ($next -le 0 -or $next -ge $before) { throw 'Unexpected report cursor.' }
            $before = $next
            $url = "$base`?before=$before"
        } while ($true)
    } catch { throw 'Unable to read complete report history.' }
    finally { [Array]::Clear($bytes, 0, $bytes.Length) }
}
$html = Read-ReportPages | node "$PSScriptRoot/report-summary.cjs"
if ($LASTEXITCODE -ne 0 -or !$html) { throw 'No complete summary was produced.' }
[IO.File]::WriteAllLines($target, [string[]]$html)
