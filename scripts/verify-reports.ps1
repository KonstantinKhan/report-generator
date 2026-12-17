param(
    [string]$BaseUrl = 'http://127.0.0.1:18082',
    [string]$OutputDirectory = 'output/live-check',
    [string]$ExpectedServerOutputDirectory
)
$ErrorActionPreference = 'Stop'
$BaseUrl = $BaseUrl.TrimEnd('/')
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$OutputDirectory = (Resolve-Path -LiteralPath $OutputDirectory).Path
if ((Invoke-RestMethod "$BaseUrl/health" -TimeoutSec 10) -ne 'OK') { throw 'Report server is not ready' }
$jobs = @(
    @{ Route = 'purchased-items'; VersionId = 5693; Svg = $true },
    @{ Route = 'purchased-items'; VersionId = 7101; Svg = $true },
    @{ Route = 'specification-lists'; VersionId = 4757; Svg = $false },
    @{ Route = 'specification-lists'; VersionId = 7081; Svg = $false }
)
$manifest = foreach ($job in $jobs) {
    $suffix = if ($job.Svg) { '?format=both' } else { '' }
    $response = Invoke-RestMethod -Method Post "$BaseUrl/$($job.Route)/$($job.VersionId)$suffix" -TimeoutSec 180
    if (-not $response.id) { throw 'Report response has no id' }
    if ($ExpectedServerOutputDirectory) {
        $expected = [IO.Path]::GetFullPath($ExpectedServerOutputDirectory).TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
        $actual = [IO.Path]::GetFullPath($response.path)
        if (-not $actual.StartsWith($expected, [StringComparison]::OrdinalIgnoreCase)) {
            throw "Unexpected server output directory for $($job.Route): a different server may own this port"
        }
    }
    $stem = "$($job.Route)-$($job.VersionId)"
    $pdf = Join-Path $OutputDirectory "$stem.pdf"
    Invoke-WebRequest "$BaseUrl/reports/$($response.id)" -OutFile $pdf -TimeoutSec 60
    $stream = [IO.File]::OpenRead($pdf)
    try {
        $header = [byte[]]::new(5)
        if ($stream.Read($header, 0, 5) -ne 5 -or [Text.Encoding]::ASCII.GetString($header) -ne '%PDF-') {
            throw "Invalid PDF: $stem"
        }
    } finally { $stream.Dispose() }
    $svgCount = 0
    if ($job.Svg) {
        $svgCount = @($response.svgPaths).Count
        if ($svgCount -lt 1) { throw "No SVG pages: $stem" }
        for ($page = 1; $page -le $svgCount; $page++) {
            $svg = Join-Path $OutputDirectory "$stem-$page.svg"
            Invoke-WebRequest "$BaseUrl/reports/$($response.id)/pages/$page.svg" -OutFile $svg -TimeoutSec 60
            $content = Get-Content -LiteralPath $svg -Raw
            if ($content -notmatch '<svg' -or $content -notmatch 'data:font/ttf;base64,') {
                throw "SVG is missing markup or embedded fonts: $stem page $page"
            }
        }
    }
    Write-Host "$stem : PDF OK, SVG pages $svgCount"
    [pscustomobject]@{
        route = $job.Route; versionId = $job.VersionId; file = "$stem.pdf"
        sha256 = (Get-FileHash -LiteralPath $pdf -Algorithm SHA256).Hash
        svgPages = $svgCount
    }
}
[pscustomobject]@{ checkedAt = [DateTimeOffset]::Now.ToString('o'); reports = @($manifest) } |
    ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $OutputDirectory 'manifest.json') -Encoding utf8
