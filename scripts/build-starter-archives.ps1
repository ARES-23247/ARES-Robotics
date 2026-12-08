#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$OutputDirectory
)

$ErrorActionPreference = 'Stop'
$workspaceRoot = Split-Path -Parent $PSScriptRoot
$releasePropertiesPath = Join-Path $workspaceRoot 'release/ares-versions.properties'
$releaseProperties = [ordered]@{}
Get-Content -LiteralPath $releasePropertiesPath | ForEach-Object {
    if ($_ -match '^\s*([^#=][^=]*)=(.*)$') {
        $releaseProperties[$matches[1].Trim()] = $matches[2].Trim()
    }
}

$versions = @{
    'ARES-FTC-Starter' = $releaseProperties['ftcStarterVersion']
    'ARES-FRC-Starter' = $releaseProperties['frcStarterVersion']
    'ARES-XRP-Starter' = $releaseProperties['xrpStarterVersion']
    'ARES-Lightbot-Example' = $releaseProperties['lightbotExampleVersion']
    'ARES-BIOBUZZ-Example' = $releaseProperties['biobuzzExampleVersion']
}
if ($versions.Values | Where-Object { -not $_ -or $_ -notmatch '^\d+\.\d+\.\d+$' }) {
    throw 'Project-template archive versions must be explicit MAJOR.MINOR.PATCH values.'
}

$outputPath = [System.IO.Path]::GetFullPath($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory))
New-Item -ItemType Directory -Force -Path $outputPath | Out-Null
$temporaryRoot = Join-Path ([System.IO.Path]::GetTempPath()) "ares-starter-archives-$([guid]::NewGuid())"
$mirrorRoot = Join-Path $temporaryRoot 'mirrors'
$fixedTimestamp = [DateTimeOffset]::new(2000, 1, 1, 0, 0, 0, [TimeSpan]::Zero)
$strictUtf8 = [System.Text.UTF8Encoding]::new($false, $true)

function Write-CanonicalEntryContent([string]$Path, [System.IO.Stream]$Output) {
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    $isUtf8Text = $true
    try {
        [void]$strictUtf8.GetString($bytes)
    } catch [System.Text.DecoderFallbackException] {
        $isUtf8Text = $false
    }
    if ($bytes -contains 0) {
        $isUtf8Text = $false
    }

    if (-not $isUtf8Text) {
        $Output.Write($bytes, 0, $bytes.Length)
        return
    }

    # A Windows checkout may materialize CRLF or mixed endings depending on
    # core.autocrlf and nested attributes. The release archive deliberately
    # uses one canonical LF representation instead of machine-specific bytes.
    $canonical = [System.IO.MemoryStream]::new($bytes.Length)
    try {
        for ($index = 0; $index -lt $bytes.Length; $index++) {
            if ($bytes[$index] -eq 13 -and $index + 1 -lt $bytes.Length -and $bytes[$index + 1] -eq 10) {
                continue
            }
            $canonical.WriteByte($bytes[$index])
        }
        $canonical.Position = 0
        $canonical.CopyTo($Output)
    } finally {
        $canonical.Dispose()
    }
}

function Set-ZipUnixCreatorSystem([string]$ArchivePath) {
    # .NET ZipArchive on Windows stamps version_made_by host OS = 0 (MS-DOS), causing
    # macOS/Linux unzip to ignore Unix mode bits in ExternalAttributes (+x on gradlew/ares).
    # Patch the upper byte of version_made_by in every Central Directory File Header to 3 (Unix).
    $bytes = [System.IO.File]::ReadAllBytes($ArchivePath)
    if ($bytes.Length -lt 22) { throw "Invalid ZIP archive (too short): $ArchivePath" }
    $eocd = -1
    $minOffset = [Math]::Max(0, $bytes.Length - 65557)
    for ($i = $bytes.Length - 22; $i -ge $minOffset; $i--) {
        if ($bytes[$i] -eq 0x50 -and $bytes[$i + 1] -eq 0x4B -and $bytes[$i + 2] -eq 0x05 -and $bytes[$i + 3] -eq 0x06) {
            $eocd = $i
            break
        }
    }
    if ($eocd -lt 0) { throw "ZIP End-Of-Central-Directory record not found: $ArchivePath" }
    $entryCount = [BitConverter]::ToUInt16($bytes, $eocd + 10)
    $cdOffset = [int][BitConverter]::ToUInt32($bytes, $eocd + 16)
    $pos = $cdOffset
    for ($entryIndex = 0; $entryIndex -lt $entryCount; $entryIndex++) {
        if ($pos + 46 -gt $eocd -or
            $bytes[$pos] -ne 0x50 -or $bytes[$pos + 1] -ne 0x4B -or
            $bytes[$pos + 2] -ne 0x01 -or $bytes[$pos + 3] -ne 0x02) {
            throw "Corrupt ZIP Central Directory header at offset $pos in $ArchivePath"
        }
        $bytes[$pos + 5] = 3 # Unix (POSIX) creator system
        $nameLen = [BitConverter]::ToUInt16($bytes, $pos + 28)
        $extraLen = [BitConverter]::ToUInt16($bytes, $pos + 30)
        $commentLen = [BitConverter]::ToUInt16($bytes, $pos + 32)
        $pos += 46 + $nameLen + $extraLen + $commentLen
    }
    [System.IO.File]::WriteAllBytes($ArchivePath, $bytes)
}

try {
    & (Join-Path $PSScriptRoot 'export-starter-mirrors.ps1') -OutputRoot $mirrorRoot

    Add-Type -AssemblyName System.IO.Compression
    foreach ($templateName in $versions.Keys | Sort-Object) {
        $version = $versions[$templateName]
        $source = Join-Path $mirrorRoot $templateName
        $archive = Join-Path $outputPath "$templateName-$version.zip"
        if (Test-Path -LiteralPath $archive) {
            throw "Refusing to replace existing project-template archive: $archive"
        }

        $fileStream = [System.IO.File]::Open(
            $archive,
            [System.IO.FileMode]::CreateNew,
            [System.IO.FileAccess]::ReadWrite,
            [System.IO.FileShare]::None
        )
        try {
            $zip = [System.IO.Compression.ZipArchive]::new(
                $fileStream,
                [System.IO.Compression.ZipArchiveMode]::Create,
                $false
            )
            try {
                Get-ChildItem -LiteralPath $source -Recurse -File -Force |
                    Where-Object Name -ne '.ares-starter-mirror.json' |
                    Sort-Object { [System.IO.Path]::GetRelativePath($source, $_.FullName).Replace('\', '/') } |
                    ForEach-Object {
                        $relative = [System.IO.Path]::GetRelativePath($source, $_.FullName).Replace('\', '/')
                        $entryName = "$templateName-$version/$relative"
                        # NoCompression is intentional. Deflate output is allowed to vary between
                        # .NET runtime/zlib implementations even when file order and timestamps are
                        # fixed, which made the release SHA machine-dependent. Stored ZIP entries
                        # make the complete archive byte-for-byte reproducible across supported
                        # Windows build agents.
                        $entry = $zip.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::NoCompression)
                        $entry.LastWriteTime = $fixedTimestamp
                        $isExecutable = $_.Name -eq 'gradlew' -or $_.Name -eq 'ares' -or $_.Extension -eq '.sh'
                        $unixMode = if ($isExecutable) { 0x81ED } else { 0x81A4 } # 100755 / 100644
                        $entry.ExternalAttributes = $unixMode -shl 16
                        $output = $entry.Open()
                        try {
                            Write-CanonicalEntryContent -Path $_.FullName -Output $output
                        } finally {
                            $output.Dispose()
                        }
                    }
            } finally {
                $zip.Dispose()
            }
        } finally {
            $fileStream.Dispose()
        }
        Set-ZipUnixCreatorSystem -ArchivePath $archive
        $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $archive).Hash.ToLowerInvariant()
        Write-Host "$templateName $version $hash" -ForegroundColor Green
    }
} finally {
    $resolvedTemp = [System.IO.Path]::GetFullPath($temporaryRoot)
    $systemTemp = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
    if ($resolvedTemp.StartsWith($systemTemp, [System.StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $resolvedTemp -Recurse -Force -ErrorAction SilentlyContinue
    }
}
