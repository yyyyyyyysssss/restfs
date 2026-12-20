# Local development only. Supply RESTFS_APP_SECRET via the process environment.
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_-]{1,64}$')][string]$AppId,
    [ValidateRange(1,3600)][int]$Seconds = 600
)
$ErrorActionPreference = 'Stop'

function ConvertTo-Base64Url([byte[]]$Bytes) {
    return [Convert]::ToBase64String($Bytes).TrimEnd('=').Replace('+','-').Replace('/','_')
}

function ConvertTo-TokenSegment([hashtable]$Value) {
    $json = ConvertTo-Json -InputObject $Value -Compress
    return ConvertTo-Base64Url ([Text.Encoding]::UTF8.GetBytes($json))
}

$secret = $env:RESTFS_APP_SECRET
if ($secret -notmatch '^[A-Za-z0-9_-]{43}$') { throw 'Set RESTFS_APP_SECRET first' }
$key = [Convert]::FromBase64String($secret.Replace('-','+').Replace('_','/') + '=')
$now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$header = ConvertTo-TokenSegment @{ alg='HS256'; typ='JWT'; kid=$AppId }
$body = ConvertTo-TokenSegment @{ iss=$AppId; aud='restfs-api'; type='APP'; iat=$now; exp=($now + $Seconds) }
$mac = [Security.Cryptography.HMACSHA256]::new($key)
try {
    $signature = ConvertTo-Base64Url ($mac.ComputeHash([Text.Encoding]::ASCII.GetBytes("$header.$body")))
    "$header.$body.$signature"
} finally {
    $mac.Dispose()
}
