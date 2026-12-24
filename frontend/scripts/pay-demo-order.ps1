param(
    [Parameter(Mandatory)][Guid] $OrderId,
    [Parameter(Mandatory)][ValidateRange(0.01, 9999999999.99)][decimal] $Amount,
    [uri] $BackendUrl = $env:TOMATO_BACKEND_URL
)

$ErrorActionPreference = 'Stop'
if (-not $BackendUrl) { $BackendUrl = 'http://127.0.0.1:8080' }
if ($BackendUrl.Scheme -notin @('http', 'https') -or $BackendUrl.Host -notin @('localhost', '127.0.0.1') -or
    $BackendUrl.UserInfo -or $BackendUrl.AbsolutePath -ne '/' -or $BackendUrl.Query -or $BackendUrl.Fragment) {
    throw 'Use the origin of a local demo backend.'
}
if (-not $env:TOMATO_PAYMENT_WEBHOOK_SECRET) {
    throw 'Set TOMATO_PAYMENT_WEBHOOK_SECRET in the local operator shell.'
}

Add-Type -AssemblyName System.Net.Http
$utf8 = [System.Text.Encoding]::UTF8
$money = $Amount.ToString('0.00', [System.Globalization.CultureInfo]::InvariantCulture)
$body = '{"id":"phase10-' + [Guid]::NewGuid() + '","type":"payment.succeeded","data":{"order_id":"' + $OrderId + '","amount":' + $money + '}}'
$timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$hmac = [System.Security.Cryptography.HMACSHA256]::new($utf8.GetBytes($env:TOMATO_PAYMENT_WEBHOOK_SECRET))
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.AllowAutoRedirect = $false
$handler.UseProxy = $false
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds(10)
$content = [System.Net.Http.ByteArrayContent]::new($utf8.GetBytes($body))
$content.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::new('application/json')
try {
    $digest = $hmac.ComputeHash($utf8.GetBytes("$timestamp.$body"))
    $hex = [BitConverter]::ToString($digest).Replace('-', '').ToLowerInvariant()
    $client.DefaultRequestHeaders.Add('X-Signature', "t=$timestamp,v1=$hex")
    $response = $client.PostAsync([uri]::new($BackendUrl, '/api/payments/webhook'), $content).GetAwaiter().GetResult()
    try {
        $status = [int] $response.StatusCode
        if (-not $response.IsSuccessStatusCode) { throw "Demo payment rejected (HTTP $status)." }
        "Demo payment acknowledged (HTTP $status)."
    } finally { $response.Dispose() }
} finally {
    $content.Dispose()
    $client.Dispose()
    $hmac.Dispose()
}
