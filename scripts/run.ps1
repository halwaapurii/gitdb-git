param([string]$RepoRoot)

$ErrorActionPreference = 'Stop'

# Make the terminal display Java's UTF-8 output bytes correctly.
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$projectRoot = Split-Path -Parent $PSScriptRoot
Set-Location $projectRoot

$outDir = Join-Path $projectRoot "out"
if (Test-Path $outDir) {
    Remove-Item -Recurse -Force $outDir
}
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

$mainSources = Get-ChildItem -Recurse "src/main/java" -Filter *.java |
    ForEach-Object { $_.FullName }
javac -encoding UTF-8 -d $outDir $mainSources

$targetRepo = if ($RepoRoot) { $RepoRoot } else { $projectRoot }
java -cp $outDir com.gitdb.vcs.Main $targetRepo
