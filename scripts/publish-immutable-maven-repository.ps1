#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$StagedRepository,
    [Parameter(Mandatory = $true)]
    [string]$RepositoryRoot,
    [string]$Branch = 'maven',
    [switch]$Push
)

$ErrorActionPreference = 'Stop'
$staged = [System.IO.Path]::GetFullPath($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($StagedRepository))
$sourceRepository = [System.IO.Path]::GetFullPath($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($RepositoryRoot))
if (-not (Test-Path -LiteralPath $staged -PathType Container)) {
    throw "Staged Maven repository does not exist: $staged"
}
if (-not (Test-Path -LiteralPath (Join-Path $sourceRepository '.git'))) {
    throw "RepositoryRoot is not a Git checkout: $sourceRepository"
}
$stagedFiles = @(Get-ChildItem -LiteralPath $staged -Recurse -File)
if ($stagedFiles.Count -eq 0) {
    throw "Staged Maven repository contains no files: $staged"
}

function Compare-MavenVersion([string]$Left, [string]$Right) {
    if ($Left -eq $Right) { return 0 }
    $rx = '^(?<maj>\d+)\.(?<min>\d+)\.(?<pat>\d+)(?:-(?<pre>.+))?$'
    $lm = [regex]::Match($Left, $rx)
    $rm = [regex]::Match($Right, $rx)
    if ($lm.Success -and $rm.Success) {
        foreach ($part in @('maj', 'min', 'pat')) {
            $cmp = [int]$lm.Groups[$part].Value - [int]$rm.Groups[$part].Value
            if ($cmp -ne 0) { return $cmp }
        }
        $lPre = $lm.Groups['pre'].Value
        $rPre = $rm.Groups['pre'].Value
        if ([string]::IsNullOrEmpty($lPre) -and [string]::IsNullOrEmpty($rPre)) { return 0 }
        if ([string]::IsNullOrEmpty($lPre)) { return 1 }
        if ([string]::IsNullOrEmpty($rPre)) { return -1 }
        return [System.StringComparer]::Ordinal.Compare($lPre, $rPre)
    }
    return [System.StringComparer]::Ordinal.Compare($Left, $Right)
}

function Write-MavenChecksums([string]$FilePath) {
    $bytes = [System.IO.File]::ReadAllBytes($FilePath)
    $algos = [ordered]@{
        md5 = [System.Security.Cryptography.MD5]::Create()
        sha1 = [System.Security.Cryptography.SHA1]::Create()
        sha256 = [System.Security.Cryptography.SHA256]::Create()
        sha512 = [System.Security.Cryptography.SHA512]::Create()
    }
    foreach ($ext in $algos.Keys) {
        $algo = $algos[$ext]
        try {
            $hex = [System.BitConverter]::ToString($algo.ComputeHash($bytes)).Replace('-', '').ToLowerInvariant()
            [System.IO.File]::WriteAllText("$FilePath.$ext", $hex, [System.Text.UTF8Encoding]::new($false))
        } finally {
            $algo.Dispose()
        }
    }
}

function Merge-MavenMetadataXml([string]$ExistingPath, [string]$IncomingPath, [string]$TargetPath) {
    [xml]$existingXml = Get-Content -Raw -LiteralPath $ExistingPath -Encoding UTF8
    [xml]$incomingXml = Get-Content -Raw -LiteralPath $IncomingPath -Encoding UTF8

    $groupId = if ($incomingXml.metadata.groupId) { $incomingXml.metadata.groupId } else { $existingXml.metadata.groupId }
    $artifactId = if ($incomingXml.metadata.artifactId) { $incomingXml.metadata.artifactId } else { $existingXml.metadata.artifactId }

    $versionSet = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($doc in @($existingXml, $incomingXml)) {
        if ($doc.metadata.versioning -and $doc.metadata.versioning.versions) {
            foreach ($node in @($doc.metadata.versioning.versions.version)) {
                if (-not [string]::IsNullOrWhiteSpace($node)) {
                    [void]$versionSet.Add($node.Trim())
                }
            }
        }
        foreach ($field in @('latest', 'release')) {
            $val = $doc.metadata.versioning.$field
            if (-not [string]::IsNullOrWhiteSpace($val)) {
                [void]$versionSet.Add($val.Trim())
            }
        }
    }

    $sortedVersions = [System.Collections.Generic.List[string]]::new($versionSet)
    $sortedVersions.Sort([System.Comparison[string]]{ param($a, $b) Compare-MavenVersion $a $b })

    $highestVersion = if ($sortedVersions.Count -gt 0) { $sortedVersions[$sortedVersions.Count - 1] } else { $null }
    $stableVersions = @($sortedVersions | Where-Object { $_ -notmatch '-' })
    $highestRelease = if ($stableVersions.Count -gt 0) { $stableVersions[$stableVersions.Count - 1] } else { $highestVersion }

    $timestamps = @(
        $existingXml.metadata.versioning.lastUpdated,
        $incomingXml.metadata.versioning.lastUpdated
    ) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Sort-Object
    $lastUpdated = if ($timestamps.Count -gt 0) { $timestamps[$timestamps.Count - 1].Trim() } else { [DateTime]::UtcNow.ToString('yyyyMMddHHmmss') }

    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add('<?xml version="1.0" encoding="UTF-8"?>')
    $lines.Add('<metadata>')
    if ($groupId) { $lines.Add("  <groupId>$([System.Security.SecurityElement]::Escape($groupId))</groupId>") }
    if ($artifactId) { $lines.Add("  <artifactId>$([System.Security.SecurityElement]::Escape($artifactId))</artifactId>") }
    $lines.Add('  <versioning>')
    if ($highestVersion) { $lines.Add("    <latest>$([System.Security.SecurityElement]::Escape($highestVersion))</latest>") }
    if ($highestRelease) { $lines.Add("    <release>$([System.Security.SecurityElement]::Escape($highestRelease))</release>") }
    $lines.Add('    <versions>')
    foreach ($v in $sortedVersions) {
        $lines.Add("      <version>$([System.Security.SecurityElement]::Escape($v))</version>")
    }
    $lines.Add('    </versions>')
    $lines.Add("    <lastUpdated>$([System.Security.SecurityElement]::Escape($lastUpdated))</lastUpdated>")
    $lines.Add('  </versioning>')
    $lines.Add('</metadata>')
    [System.IO.File]::WriteAllText($TargetPath, ($lines -join "`n") + "`n", [System.Text.UTF8Encoding]::new($false))
    Write-MavenChecksums -FilePath $TargetPath
}

$temporary = Join-Path ([System.IO.Path]::GetTempPath()) "ares-maven-publish-$([guid]::NewGuid())"
$savedGitConfigEnv = @{
    GIT_CONFIG_COUNT = $env:GIT_CONFIG_COUNT
    GIT_CONFIG_KEY_0 = $env:GIT_CONFIG_KEY_0
    GIT_CONFIG_VALUE_0 = $env:GIT_CONFIG_VALUE_0
}
try {
    $upstream = (git -C $sourceRepository remote get-url origin).Trim()
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($upstream)) {
        throw 'RepositoryRoot has no origin remote.'
    }
    git clone --no-checkout --quiet $sourceRepository $temporary
    if ($LASTEXITCODE -ne 0) { throw 'Unable to create the isolated Maven publication clone.' }
    git -C $temporary config core.autocrlf false
    if ($LASTEXITCODE -ne 0) { throw 'Unable to configure core.autocrlf in Maven publication clone.' }
    git -C $temporary remote set-url origin $upstream
    if ($LASTEXITCODE -ne 0) { throw 'Unable to configure origin remote in Maven publication clone.' }

    # Pass any persisted GitHub auth header via transient process environment rather than writing it to .git/config.
    $githubExtraHeader = (git -C $sourceRepository config --get http.https://github.com/.extraheader 2>$null)
    if ($LASTEXITCODE -eq 0 -and -not [string]::IsNullOrWhiteSpace($githubExtraHeader)) {
        $env:GIT_CONFIG_COUNT = '1'
        $env:GIT_CONFIG_KEY_0 = 'http.https://github.com/.extraheader'
        $env:GIT_CONFIG_VALUE_0 = $githubExtraHeader
    }

    $remoteRef = (git -C $temporary ls-remote --heads origin $Branch)
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to query remote branch '$Branch' on origin; refusing to assume an orphan publication branch."
    }
    if (-not [string]::IsNullOrWhiteSpace(($remoteRef -join ''))) {
        git -C $temporary fetch --quiet origin $Branch
        if ($LASTEXITCODE -ne 0) {
            throw "Unable to fetch existing remote branch '$Branch' from origin."
        }
        git -C $temporary checkout --quiet -B $Branch "origin/$Branch"
        if ($LASTEXITCODE -ne 0) {
            throw "Unable to check out existing remote branch '$Branch'."
        }
    } else {
        git -C $temporary checkout --quiet --orphan $Branch
        if ($LASTEXITCODE -ne 0) {
            throw "Unable to create orphan branch '$Branch'."
        }
        git -C $temporary rm -r --cached --ignore-unmatch . | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Unable to clear index for orphan branch '$Branch'."
        }
        $resolvedTemporary = [System.IO.Path]::GetFullPath($temporary)
        $resolvedSystemTemp = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
        if (-not $resolvedTemporary.StartsWith($resolvedSystemTemp, [System.StringComparison]::OrdinalIgnoreCase)) {
            throw 'Refusing to clear an orphan-branch worktree outside the system temporary directory.'
        }
        Get-ChildItem -LiteralPath $temporary -Force |
            Where-Object Name -ne '.git' |
            Remove-Item -Recurse -Force
    }

    $conflicts = [System.Collections.Generic.List[string]]::new()
    $mergedMetadataFiles = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)

    # First pass: handle maven-metadata.xml merges so their regenerated checksums take precedence over staged checksums.
    $stagedFiles | Where-Object { $_.Name -eq 'maven-metadata.xml' } | ForEach-Object {
        $relative = [System.IO.Path]::GetRelativePath($staged, $_.FullName)
        $target = Join-Path $temporary $relative
        if (Test-Path -LiteralPath $target) {
            Merge-MavenMetadataXml -ExistingPath $target -IncomingPath $_.FullName -TargetPath $target
            [void]$mergedMetadataFiles.Add($relative.Replace('\', '/'))
        } else {
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
            Copy-Item -LiteralPath $_.FullName -Destination $target
            Write-MavenChecksums -FilePath $target
            [void]$mergedMetadataFiles.Add($relative.Replace('\', '/'))
        }
    }

    # Second pass: copy immutable version artifacts and non-merged metadata companions.
    $stagedFiles | ForEach-Object {
        $relative = [System.IO.Path]::GetRelativePath($staged, $_.FullName)
        $normRel = $relative.Replace('\', '/')
        $fileName = [System.IO.Path]::GetFileName($relative)
        if ($fileName -eq 'maven-metadata.xml') { return }
        if ($fileName -match '^maven-metadata\.xml\.(md5|sha1|sha256|sha512)$') {
            $parentMetadata = $normRel -replace '\.(md5|sha1|sha256|sha512)$', ''
            if ($mergedMetadataFiles.Contains($parentMetadata)) { return }
        }
        $target = Join-Path $temporary $relative
        if (Test-Path -LiteralPath $target) {
            $incoming = (Get-FileHash -Algorithm SHA256 -LiteralPath $_.FullName).Hash
            $existing = (Get-FileHash -Algorithm SHA256 -LiteralPath $target).Hash
            if ($incoming -ne $existing) { $conflicts.Add($normRel) }
        } else {
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
            Copy-Item -LiteralPath $_.FullName -Destination $target
        }
    }
    if ($conflicts.Count -gt 0) {
        throw "Immutable Maven content differs from the published branch:`n$($conflicts -join "`n")"
    }

    git -C $temporary add --all
    if ($LASTEXITCODE -ne 0) { throw 'Unable to stage Maven artifacts for commit.' }
    $changes = git -C $temporary status --porcelain
    if ($LASTEXITCODE -ne 0) { throw 'Unable to inspect staged Maven repository status.' }
    if (-not $changes) {
        Write-Host "Maven branch already contains every staged byte." -ForegroundColor Green
        return
    }
    git -C $temporary -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' commit --quiet -m 'release: publish immutable ARES Maven artifacts'
    if ($LASTEXITCODE -ne 0) { throw 'Unable to commit the staged Maven artifacts.' }
    if ($Push) {
        git -C $temporary push origin "HEAD:refs/heads/$Branch"
        if ($LASTEXITCODE -ne 0) { throw "Unable to publish the $Branch branch." }
    } else {
        $changeCount = @($changes).Count
        Write-Host "Dry run passed; immutable Maven content would add or update $changeCount files." -ForegroundColor Green
    }
} finally {
    foreach ($key in $savedGitConfigEnv.Keys) {
        if ($null -eq $savedGitConfigEnv[$key]) {
            Remove-Item "Env:$key" -ErrorAction SilentlyContinue
        } else {
            Set-Item "Env:$key" $savedGitConfigEnv[$key]
        }
    }
    $resolved = [System.IO.Path]::GetFullPath($temporary)
    $tempRoot = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
    if ($resolved.StartsWith($tempRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $resolved -Recurse -Force -ErrorAction SilentlyContinue
    }
}
