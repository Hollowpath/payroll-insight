# Run on the viewing Windows PC (inside ALLOWED_HTTPS_CIDR) after the hosts mapping and the demo CA trust are in place.
# NORMAL certificate verification: Invoke-WebRequest uses the Windows certificate store and the hosts file, exactly like Edge and Chrome. Nothing in this
# script weakens or bypasses that verification (a test greps for the usual bypass switches). It prints PASS or FAIL lines and exits non-zero on any FAIL. No AWS call, no secret.
#   powershell -File ops\hosted-demo\windows\smoke-system-trust.ps1 -DemoHost hr-demo.test -ExpectedIp <Elastic IP>
param(
  [Parameter(Mandatory = $true)] [string] $DemoHost,
  [Parameter(Mandatory = $true)] [string] $ExpectedIp
)
$ErrorActionPreference = 'Stop'
$fails = 0
function Ok($m) { Write-Output "PASS $m" }
function No($m) { Write-Output "FAIL $m"; $script:fails++ }
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

try { $ips = [System.Net.Dns]::GetHostAddresses($DemoHost) | ForEach-Object { $_.IPAddressToString } } catch { $ips = @() }
if ($ips -contains $ExpectedIp) { Ok "$DemoHost resolves (hosts file) to $ExpectedIp" } else { No "$DemoHost resolves to '$($ips -join ',')', expected $ExpectedIp (add the hosts line, then ipconfig /flushdns)" }

try {
  $r = Invoke-WebRequest -Uri "https://$DemoHost/" -UseBasicParsing -MaximumRedirection 0 -TimeoutSec 20
  if ([int]$r.StatusCode -eq 200) { Ok "https://$DemoHost/ answers 200 with the certificate and host name verified by the Windows store" } else { No "https://$DemoHost/ answered $($r.StatusCode)" }
} catch {
  No "https://$DemoHost/ failed: $($_.Exception.Message) (a trust error means the demo CA is not in Cert:\CurrentUser\Root; a timeout means this PC is outside the allowed CIDR)"
}

try {
  $r = Invoke-WebRequest -Uri "https://$DemoHost/api/auth/me" -UseBasicParsing -MaximumRedirection 0 -TimeoutSec 20
  No "/api/auth/me answered $($r.StatusCode) without a session, expected 401"
} catch {
  $code = $null; if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
  if ($code -eq 401) { Ok "/api/auth/me answers 401 without a session" } else { No "/api/auth/me: $($_.Exception.Message)" }
}

Write-Output "--- now open https://$DemoHost/ in Edge or Chrome: it must load with NO certificate warning and no click-through; then sign in (runbook section 6)"
if ($fails -gt 0) { exit 1 } else { exit 0 }
