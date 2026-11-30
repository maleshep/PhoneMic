# Publish a new app version:  .\release.ps1 1.1.0
# GitHub Actions builds and signs it; the phone app picks it up the next time it opens.
param([Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version)

Set-Location $PSScriptRoot
if (git status --porcelain) { Write-Error "Commit your changes first."; exit 1 }
git push origin HEAD
if ($LASTEXITCODE -ne 0) { exit 1 }
git tag "v$Version"
if ($LASTEXITCODE -ne 0) { exit 1 }
git push origin "v$Version"
if ($LASTEXITCODE -ne 0) { exit 1 }
Write-Host "Release v$Version is building. Follow it with: gh run watch"
