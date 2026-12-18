[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$root = Split-Path -Parent $PSScriptRoot
& python (Join-Path $PSScriptRoot 'verify_agent_guidance.py')
if ($LASTEXITCODE -ne 0) { throw 'Shared agent guidance verification failed.' }
& python (Join-Path $PSScriptRoot 'verify_kotlin_toolchain.py')
if ($LASTEXITCODE -ne 0) { throw 'Kotlin compiler cohort verification failed.' }
& (Join-Path $PSScriptRoot 'verify-doc-links.ps1')
if ($LASTEXITCODE -ne 0) { throw 'Markdown link verification failed.' }
& python (Join-Path $PSScriptRoot 'generate_codebase_ledger.py') --verify
if ($LASTEXITCODE -ne 0) { throw 'Codebase maintainability ledger verification failed.' }
$manifest = Join-Path $root 'release/ares-versions.properties'
if (-not (Test-Path -LiteralPath $manifest)) { throw 'Canonical release manifest is missing.' }
$release = ConvertFrom-StringData (Get-Content -Raw -LiteralPath $manifest)
foreach ($required in @('aresVersion', 'studioVersion', 'ftcStarterVersion', 'frcStarterVersion', 'xrpStarterVersion', 'lightbotExampleVersion', 'biobuzzExampleVersion', 'githubMavenRepository')) {
    if ([string]::IsNullOrWhiteSpace($release[$required])) { throw "Release manifest is missing $required." }
}
foreach ($vKey in @('aresVersion', 'studioVersion', 'ftcStarterVersion', 'frcStarterVersion', 'xrpStarterVersion', 'lightbotExampleVersion', 'biobuzzExampleVersion')) {
    if ($release[$vKey] -notmatch '^\d+\.\d+\.\d+$') {
        throw "Property $vKey in release/ares-versions.properties must be a valid semver: $($release[$vKey])"
    }
}
$aresSourceTreePath = Join-Path $root 'release/ares-source-tree.txt'
if (-not (Test-Path -LiteralPath $aresSourceTreePath -PathType Leaf)) {
    throw 'Canonical ARES source-tree identity is missing.'
}
$expectedAresTree = (Get-Content -Raw -LiteralPath $aresSourceTreePath).Trim()
if ($expectedAresTree -notmatch '^[0-9a-f]{40}$') {
    throw 'release/ares-source-tree.txt must contain one lowercase 40-character Git tree ID.'
}
$actualAresTree = (& git -C $root rev-parse 'HEAD:ARESLib-Kotlin').Trim()
if ($LASTEXITCODE -ne 0) { throw 'Unable to resolve the current ARESLib source tree.' }
if ($actualAresTree -ne $expectedAresTree) {
    throw "ARESLib source tree is $actualAresTree, but release/ares-source-tree.txt records $expectedAresTree. Bump aresVersion and update the source-tree identity together."
}
foreach ($retiredHash in @('ftcStarterSha256', 'frcStarterSha256', 'xrpStarterSha256', 'lightbotExampleSha256', 'biobuzzExampleSha256')) {
    if ($release.ContainsKey($retiredHash)) {
        throw "$retiredHash must remain outside the standalone dependency manifest."
    }
}

$starterArtifactsPath = Join-Path $root 'release/starter-artifacts.properties'
if (-not (Test-Path -LiteralPath $starterArtifactsPath)) { throw 'Starter artifact manifest is missing.' }
$starterArtifacts = ConvertFrom-StringData (Get-Content -Raw -LiteralPath $starterArtifactsPath)
$allowedArtifactKeys = @(
    'ftcStarterSha256', 'frcStarterSha256', 'xrpStarterSha256',
    'lightbotExampleSha256', 'biobuzzExampleSha256'
)
foreach ($key in $starterArtifacts.Keys) {
    if ($key -notin $allowedArtifactKeys) {
        throw "Unexpected key '$key' in release/starter-artifacts.properties."
    }
}
foreach ($league in @('ftc', 'frc', 'xrp')) {
    $hashKey = "${league}StarterSha256"
    $expectedHash = $starterArtifacts[$hashKey]
    if ($expectedHash -notmatch '^[0-9a-fA-F]{64}$') {
        throw "Starter artifact manifest has no valid $hashKey."
    }
    $versionKey = "${league}StarterVersion"
    $displayLeague = $league.ToUpperInvariant()
    $archive = Join-Path $root "ARES-Analytics/app/src/main/resources/project-templates/ARES-$displayLeague-Starter-$($release[$versionKey]).zip"
    if (-not (Test-Path -LiteralPath $archive)) { throw "Bundled starter archive is missing: $archive" }
    $actualHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $archive).Hash
    if ($actualHash -ne $expectedHash) {
        throw "Bundled $displayLeague starter archive hash is $actualHash, expected $expectedHash."
    }
}
foreach ($example in @('Lightbot', 'BIOBUZZ')) {
    $prefix = $example.ToLowerInvariant() + 'Example'
    $expectedHash = $starterArtifacts["${prefix}Sha256"]
    if ($expectedHash -notmatch '^[0-9a-fA-F]{64}$') {
        throw "Starter artifact manifest has no valid ${prefix}Sha256."
    }
    $archive = Join-Path $root "ARES-Analytics/app/src/main/resources/project-templates/ARES-$example-Example-$($release["${prefix}Version"]).zip"
    if (-not (Test-Path -LiteralPath $archive)) { throw "Bundled $example example archive is missing: $archive" }
    $actualHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $archive).Hash
    if ($actualHash -ne $expectedHash) {
        throw "Bundled $example example archive hash is $actualHash, expected $expectedHash."
    }
}

$aresMicroPyproject = Join-Path $root 'ARESLib-Kotlin/ares-micro/pyproject.toml'
if (-not (Test-Path -LiteralPath $aresMicroPyproject -PathType Leaf)) {
    throw 'ARESLib-Kotlin/ares-micro/pyproject.toml is missing.'
}
$pyprojectContent = Get-Content -Raw -LiteralPath $aresMicroPyproject
if ($pyprojectContent -notmatch '(?m)^\s*version\s*=\s*"([^"]+)"') {
    throw 'ARESLib-Kotlin/ares-micro/pyproject.toml must declare a package version.'
}
$aresMicroVersion = $matches[1].Trim()
if ($aresMicroVersion -ne $release['aresVersion']) {
    throw "ARESLib-Kotlin/ares-micro/pyproject.toml version ($aresMicroVersion) does not match aresVersion ($($release['aresVersion']))."
}

$componentProperties = @(
    'ARESLib-Kotlin/gradle.properties',
    'ARES-FTC/gradle.properties',
    'ARES-FRC/gradle.properties',
    'ARES-FTC-Starter/gradle.properties',
    'ARES-FRC-Starter/gradle.properties',
    'ARES-Analytics/gradle.properties'
)
foreach ($path in $componentProperties) {
    $content = Get-Content -Raw -LiteralPath (Join-Path $root $path)
    if ($content -match '(?m)^aresVersion\s*=') { throw "$path duplicates the canonical ARES version." }
}

# Pin Gradle wrapper distribution checksums across all six Gradle products.
foreach ($wrapperPath in @(
    'ARESLib-Kotlin/gradle/wrapper/gradle-wrapper.properties',
    'ARES-FTC/gradle/wrapper/gradle-wrapper.properties',
    'ARES-FTC-Starter/gradle/wrapper/gradle-wrapper.properties',
    'ARES-FRC/gradle/wrapper/gradle-wrapper.properties',
    'ARES-FRC-Starter/gradle/wrapper/gradle-wrapper.properties',
    'ARES-Analytics/gradle/wrapper/gradle-wrapper.properties'
)) {
    $fullWrapperPath = Join-Path $root $wrapperPath
    if (-not (Test-Path -LiteralPath $fullWrapperPath -PathType Leaf)) {
        throw "Gradle wrapper properties file is missing: $wrapperPath"
    }
    $wrapperContent = Get-Content -Raw -LiteralPath $fullWrapperPath
    if ($wrapperContent -notmatch '(?m)^distributionSha256Sum=[0-9a-fA-F]{64}\s*$') {
        throw "$wrapperPath must pin distributionSha256Sum to a 64-character SHA-256 digest."
    }
}

# Inventory source once. Git excludes ignored local exports/caches while retaining
# tracked files even when an ignore rule matches them, plus new untracked source.
# NUL delimiters preserve spaces and Unicode names without Git's quoted-path format.
$sourcePathOutput = @(& git -C $root ls-files --cached --others --exclude-standard -z)
if ($LASTEXITCODE -ne 0) { throw 'Unable to enumerate monorepo source files.' }
$sourcePaths = ($sourcePathOutput -join "`n").Split(
    [char[]]@([char]0), [System.StringSplitOptions]::RemoveEmptyEntries)
$seenSourcePaths = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
$buildFiles = [System.Collections.Generic.List[System.IO.FileInfo]]::new()
$productionSources = [System.Collections.Generic.List[System.IO.FileInfo]]::new()
$frcProductSources = [System.Collections.Generic.List[System.IO.FileInfo]]::new()
foreach ($relativePath in $sourcePaths) {
    if (-not $seenSourcePaths.Add($relativePath)) { continue }
    $isBuild = $relativePath -match '\.gradle(?:\.kts)?$' -and
        $relativePath -notmatch '(^|/)(build|\.gradle)/'
    $isProduction = $relativePath -match '(^|/)src/main/.*\.(kt|java)$' -and
        $relativePath -notmatch '(^|/)build/'
    $isFrc = $relativePath -match '^ARES-FRC/src/.*\.(kt|java)$' -or
        $relativePath -match '^ARES-FRC-Starter/src/main/.*\.(kt|java)$'
    if (-not ($isBuild -or $isProduction -or $isFrc)) { continue }
    $path = Join-Path $root $relativePath
    # An unstaged deletion still appears in the Git index. Check existing worktree bytes.
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { continue }
    $file = Get-Item -LiteralPath $path -Force
    if ($isBuild) { $buildFiles.Add($file) }
    if ($isProduction) { $productionSources.Add($file) }
    if ($isFrc) { $frcProductSources.Add($file) }
}
foreach ($buildFile in $buildFiles) {
    $content = Get-Content -Raw -Encoding UTF8 -LiteralPath $buildFile.FullName
    if ($content -match '\bmavenLocal\s*\(') {
        throw "Ambient mavenLocal() is forbidden: $($buildFile.FullName)"
    }
}

$validationEntrypoints = @(
    (Join-Path $root 'build.ps1'),
    (Join-Path $root 'setup.ps1'),
    (Join-Path $root 'setup.sh'),
    (Join-Path $root 'verify-autos.ps1'),
    (Join-Path $root 'verify-autos.sh')
) + @(
    Get-ChildItem -LiteralPath (Join-Path $root 'scripts') -File |
        Where-Object {
            ($_.Extension -in @('.ps1', '.sh', '.py')) -and
                $_.Name -ne 'verify-monorepo-policy.ps1'
        } |
        Select-Object -ExpandProperty FullName
) + @(
    Get-ChildItem -LiteralPath (Join-Path $root 'ARES-Analytics/scripts') -File |
        Where-Object { $_.Extension -in @('.ps1', '.sh', '.py') } |
        Select-Object -ExpandProperty FullName
) + @(
    Get-ChildItem -LiteralPath (Join-Path $root '.github/workflows') -File |
        Where-Object { $_.Extension -eq '.yml' -or $_.Extension -eq '.yaml' } |
        Select-Object -ExpandProperty FullName
)
foreach ($entrypoint in $validationEntrypoints) {
    if (-not (Test-Path -LiteralPath $entrypoint -PathType Leaf)) {
        throw "Expected validation or setup entrypoint is missing: $entrypoint"
    }
    $content = Get-Content -Raw -LiteralPath $entrypoint
    if ($content -match 'publishToMavenLocal') {
        throw "Ambient Maven Local publication is forbidden in validation entrypoints: $entrypoint"
    }
}

# Required checks run on the reviewed pull-request or merge-queue tree. Re-running the same suites
# after that tree lands on main wastes runner time and cannot strengthen the already sealed candidate.
$reviewGateWorkflows = @(
    '.github/workflows/analytics-validation.yml',
    '.github/workflows/build-distributions.yml',
    '.github/workflows/codeql.yml',
    '.github/workflows/monorepo-ci.yml',
    '.github/workflows/verify-autos.yml'
)
foreach ($relativePath in $reviewGateWorkflows) {
    $content = Get-Content -Raw -LiteralPath (Join-Path $root $relativePath)
    if ($content -notmatch '(?m)^\s{2}pull_request:\s*$' -or $content -notmatch '(?m)^\s{2}merge_group:\s*$') {
        throw "$relativePath must validate both pull-request and merge-queue trees."
    }
    if ($content -match '(?ms)^\s{2}push:\s*\r?\n\s{4}branches:\s*\[main\]') {
        throw "$relativePath must not rerun reviewed checks after merge to main."
    }
}

foreach ($component in @('ARESLib-Kotlin', 'ARES-FTC', 'ARES-FRC', 'ARES-FTC-Starter', 'ARES-FRC-Starter', 'ARES-XRP-Starter', 'ARES-Analytics')) {
    if (Test-Path -LiteralPath (Join-Path $root "$component/.git")) {
        throw "$component is still a nested Git repository; source must be owned by the monorepo."
    }
}
$localLauncher = Get-Content -Raw -LiteralPath (Join-Path $root 'ARES-Analytics/scripts/run-local-ares.ps1')
if ($localLauncher -notmatch 'release[\\/]ares-versions\.properties' -or $localLauncher -match 'ARESLib.*gradle\.properties') {
    throw 'The local Studio launcher must derive its candidate base version from the canonical release manifest.'
}

# Pre-rollout source cleanup is intentionally breaking. Keep retired implementation files and the
# old FRC product namespace from returning as accidental compatibility layers.
$retiredProductionTypes = @(
    'ActionLogEnvelope', 'ActionReplaySession', 'AresRobotBuilder', 'ARESController',
    'ControlBarrierFunction', 'DiagnosticRingBuffer', 'FtcMecanumPathFollower',
    'GoBildaMotor', 'GridCostmapInflator', 'LocalTelemetry', 'LogArchivePackager',
    'LQRController', 'NT4BufferPool', 'PathChainer', 'PathOptimizationService',
    'PathSafetyEvaluator', 'ReplayPublisher', 'RobotInputsFrame', 'SensoryReplayRunner',
    'SwerveConstants', 'SwerveRobotDouble', 'TrajectoryGenerator', 'VisionHardware',
    'VisionMeasurementBuffer'
)

# Large files are not automatically bad, but crossing four figures makes review ownership and
# regression isolation materially harder. ARES-owned production files must be decomposed before
# they exceed this boundary. Upstream FTC controller sources and generated bindings are excluded.
$maxAresOwnedSourceLines = 1000
$oversizedAresSources = $productionSources |
    Where-Object {
        $_.FullName -notmatch '[\\/]FtcRobotController[\\/]' -and
            $_.FullName -notmatch '[\\/]generated[\\/]'
    } |
    ForEach-Object {
        $lineCount = 0
        foreach ($line in [System.IO.File]::ReadLines($_.FullName)) { $lineCount++ }
        if ($lineCount -gt $maxAresOwnedSourceLines) {
            [PSCustomObject]@{
                Path = $_.FullName.Substring($root.Length + 1)
                Lines = $lineCount
            }
        }
    }
if ($oversizedAresSources) {
    $summary = $oversizedAresSources |
        Sort-Object Lines -Descending |
        ForEach-Object { "$($_.Path) ($($_.Lines) lines)" }
    throw "ARES-owned production files exceed $maxAresOwnedSourceLines lines: $($summary -join ', ')"
}
foreach ($retiredType in $retiredProductionTypes) {
    $matches = $productionSources | Where-Object { $_.BaseName -eq $retiredType }
    if ($matches) {
        throw "Retired production type $retiredType returned: $($matches.FullName -join ', ')"
    }
}

foreach ($source in $frcProductSources) {
    if ((Get-Content -Raw -Encoding UTF8 -LiteralPath $source.FullName) -match '(?m)^\s*package\s+com\.areslib(?:\.|\s|;|$)') {
        throw "ARES-FRC product source returned to the retired library namespace: $($source.FullName)"
    }
}

# Operational agent guidance and tester skills are executable contracts. Keep machine-specific paths,
# retired branch names, and the former product title out of the files agents actually follow. Dated
# cycle logs and branding/migration documents intentionally remain historical evidence and are not
# scanned here.
$currentGuidance = @(
    'AGENTS.md',
    'GEMINI.md',
    'docs/agents/README.md',
    'docs/agents/WORKSPACE_GUIDE.md',
    '.agents/rules/ares-workspace.md',
    'ARESLib-Kotlin/GEMINI.md',
    'ARES-FTC-Starter/AGENTS.md',
    'ARES-FRC-Starter/AGENTS.md',
    '.agents/skills/compose-desktop-tester/SKILL.md',
    '.agents/skills/compose-desktop-tester/references/startup-recovery.md',
    '.agents/skills/compose-desktop-tester/scripts/capture_app.ps1',
    '.agents/skills/compose-desktop-tester/scripts/inspect_app_window.ps1',
    '.agents/skills/compose-desktop-tester/scripts/interact_app.ps1',
    'ARES-Analytics/docs/admin/GOOGLE_CLOUD_OAUTH.md',
    'ARES-Analytics/docs/VALIDATION.md'
)
$machineLocalPathPattern = '(?:[A-Za-z]:[/\\]Users[/\\][^/\\\s"''`]+|/home/[^/\s"''`]+)'
foreach ($relativePath in $currentGuidance) {
    $path = Join-Path $root $relativePath
    if (-not (Test-Path -LiteralPath $path)) { throw "Current guidance file is missing: $relativePath" }
    $content = Get-Content -Raw -LiteralPath $path
    if ($content -match $machineLocalPathPattern) {
        throw "Current guidance contains a developer-specific workspace path: $relativePath"
    }
}
$operationalScripts = @(
    'build.ps1',
    'setup.ps1',
    'setup.sh',
    'verify-autos.ps1',
    'verify-autos.sh'
) + @(
    Get-ChildItem -LiteralPath (Join-Path $root 'scripts') -File |
        Where-Object {
            ($_.Extension -in @('.ps1', '.sh', '.py')) -and
                ($_.Name -notin @('verify-monorepo-policy.ps1', 'verify_agent_guidance.py'))
        } |
        ForEach-Object { "scripts/$($_.Name)" }
) + @(
    Get-ChildItem -LiteralPath (Join-Path $root 'ARES-Analytics/scripts') -File |
        Where-Object { $_.Extension -in @('.ps1', '.sh', '.py') } |
        ForEach-Object { "ARES-Analytics/scripts/$($_.Name)" }
)
foreach ($relativePath in $operationalScripts) {
    $path = Join-Path $root $relativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { continue }
    $content = Get-Content -Raw -LiteralPath $path
    if ($content -match $machineLocalPathPattern) {
        throw "Operational script contains a developer-specific workspace path: $relativePath"
    }
}

$rootGuide = Get-Content -Raw -LiteralPath (Join-Path $root 'AGENTS.md')
if ($rootGuide -match 'clone all four subprojects' -or $rootGuide -match 'commit directly to `master`') {
    throw 'AGENTS.md describes the pre-monorepo checkout or branch workflow.'
}
if ($rootGuide -match 'visible `ARES Analytics` window') {
    throw 'AGENTS.md uses the retired desktop window title in active launch guidance.'
}

$testerFiles = $currentGuidance | Where-Object { $_ -like '.agents/skills/compose-desktop-tester/*' }
foreach ($relativePath in $testerFiles) {
    $content = Get-Content -Raw -LiteralPath (Join-Path $root $relativePath)
    if ($content -match 'WindowTitle\s+(=|\")?\s*\"ARES Analytics\"') {
        throw "Compose tester uses the retired window title: $relativePath"
    }
}

$geminiGuide = Get-Content -Raw -LiteralPath (Join-Path $root 'ARESLib-Kotlin/GEMINI.md')
if ($geminiGuide -match 'all four repositories' -or $geminiGuide -match 'ARESLib-Kotlin/maven') {
    throw 'ARESLib-Kotlin/GEMINI.md contains a pre-monorepo product count or Maven endpoint.'
}

$oauthGuide = Get-Content -Raw -LiteralPath (Join-Path $root 'ARES-Analytics/docs/admin/GOOGLE_CLOUD_OAUTH.md')
$validationGuide = Get-Content -Raw -LiteralPath (Join-Path $root 'ARES-Analytics/docs/VALIDATION.md')
if ($oauthGuide -match 'from `master`' -or $validationGuide -match 'pushes to `master`') {
    throw 'Current Studio operations documentation names the retired default branch.'
}

$ftcDsl = 'org/firstinspires/ftc/teamcode/dsl'
foreach ($adapter in @('FtcGeneratedProjectRuntime.kt', 'AresAutoDSL.kt', 'AresTeleOpDSL.kt')) {
    if (-not (Test-Path -LiteralPath (Join-Path $root "templates/ftc/runtime/src/main/kotlin/$ftcDsl/$adapter"))) {
        throw "Missing shared FTC runtime adapter: $adapter"
    }
    foreach ($consumer in @('ARES-FTC', 'ARES-FTC-Starter', 'ARES-FTC/biobuzz')) {
        if (Test-Path -LiteralPath (Join-Path $root "$consumer/TeamCode/src/main/java/$ftcDsl/$adapter")) {
            throw "Duplicate FTC runtime adapter in $consumer/TeamCode: $adapter"
        }
    }
}
foreach ($copiedRuntime in @(
    'ARES-FRC/src/main/kotlin/com/areslib/frc/generatedruntime/FrcGeneratedControlsRuntime.kt',
    'ARES-FRC-Starter/src/main/kotlin/com/areslib/frc/generatedruntime/FrcGeneratedControlsRuntime.kt'
)) {
    if (Test-Path -LiteralPath (Join-Path $root $copiedRuntime)) {
        throw "Generated platform runtime implementation is copied into a consumer: $copiedRuntime"
    }
}

Write-Host "Monorepo policy verified: ARES $($release.aresVersion), Studio $($release.studioVersion)." -ForegroundColor Green
