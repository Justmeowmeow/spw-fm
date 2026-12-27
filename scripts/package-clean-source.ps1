param(
    [string]$OutputDir = ".tmp/dist"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$buildGradle = Join-Path $repoRoot "build.gradle.kts"
$gradleText = Get-Content -LiteralPath $buildGradle -Raw -Encoding UTF8
if ($gradleText -notmatch 'val\s+pluginVersion\s*=\s*"([^"]+)"') {
    throw "Could not extract pluginVersion from build.gradle.kts"
}
$version = $Matches[1]

$outDirFull = if ([System.IO.Path]::IsPathRooted($OutputDir)) {
    $OutputDir
} else {
    Join-Path $repoRoot $OutputDir
}
New-Item -ItemType Directory -Force -Path $outDirFull | Out-Null

$zipPath = Join-Path $outDirFull "spw-fm-source-$version.zip"
if (Test-Path -LiteralPath $zipPath) {
    $recycleScript = Join-Path $HOME ".gemini\config\scripts\move-to-recycle-bin.ps1"
    if (Test-Path -LiteralPath $recycleScript) {
        & powershell -NoProfile -ExecutionPolicy Bypass -File $recycleScript $zipPath
    } else {
        throw "Existing archive at $zipPath cannot be overwritten safely without recycle script."
    }
}

$excludedTopNames = @(
    ".tmp", ".agents", ".git", ".gradle", ".kotlin", ".idea",
    "build", "out", "local.properties",
    "AGENTS.md", "ARCHITECTURE.md", "CHANGELOG.md", "docs"
)

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$zip = [System.IO.Compression.ZipFile]::Open($zipPath, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    $items = Get-ChildItem -LiteralPath $repoRoot -Recurse -Force -File
    $count = 0
    foreach ($item in $items) {
        $rel = $item.FullName.Substring($repoRoot.Length).TrimStart('\', '/')
        $normRel = $rel -replace '\\', '/'
        $segments = $normRel -split '/'
        $skip = $false
        foreach ($seg in $segments) {
            if ($excludedTopNames -contains $seg) {
                $skip = $true
                break
            }
        }
        if ($skip) { continue }
        $entryName = "spw-fm-$version/$normRel"
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip,
            $item.FullName,
            $entryName,
            [System.IO.Compression.CompressionLevel]::Optimal
        ) | Out-Null
        $count++
    }
} finally {
    $zip.Dispose()
}

# Verify zero excluded paths leaked into archive
$checkZip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
$leaks = New-Object System.Collections.Generic.List[string]
try {
    foreach ($entry in $checkZip.Entries) {
        $parts = $entry.FullName -split '/'
        # parts[0] is spw-fm-<version>
        for ($i = 1; $i -lt $parts.Length; $i++) {
            if ($excludedTopNames -contains $parts[$i]) {
                $leaks.Add($entry.FullName)
                break
            }
        }
    }
} finally {
    $checkZip.Dispose()
}

if ($leaks.Count -gt 0) {
    throw "Excluded files leaked into source archive: $($leaks -join ', ')"
}

$sizeBytes = (Get-Item -LiteralPath $zipPath).Length
Write-Host "Clean source archive created: $zipPath ($count files, $sizeBytes bytes, leaks=0)"
