param(
    [Parameter(Mandatory = $true)]
    [string]$JarPath,
    [string]$Version = "0.1.0",
    [string]$OutputDir = "dist"
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$JarFullPath = (Resolve-Path $JarPath).Path

# jpackage --app-version 仅允许数字点分格式（如 0.1.0）
$AppVersion = ($Version -replace '^v', '' -replace '-.*$', '')
if ($AppVersion -notmatch '^\d+(\.\d+){0,2}$') {
    $AppVersion = "0.1.0"
}

$WorkDir = Join-Path $RepoRoot "target\standalone-work"
$InputDir = Join-Path $WorkDir "input"
$RuntimeDir = Join-Path $WorkDir "runtime"
$AppImageDest = Join-Path $WorkDir "app-image"
$OutFullDir = if ([System.IO.Path]::IsPathRooted($OutputDir)) { $OutputDir } else { Join-Path $RepoRoot $OutputDir }

if (Test-Path $WorkDir) { Remove-Item $WorkDir -Recurse -Force }
New-Item -ItemType Directory -Path $InputDir, $AppImageDest, $OutFullDir -Force | Out-Null

Copy-Item $JarFullPath (Join-Path $InputDir "restfs.jar")

$Modules = @(
    "java.base",
    "java.desktop",
    "java.instrument",
    "java.logging",
    "java.management",
    "java.naming",
    "java.net.http",
    "java.prefs",
    "java.rmi",
    "java.scripting",
    "java.security.jgss",
    "java.security.sasl",
    "java.sql",
    "java.sql.rowset",
    "java.xml",
    "jdk.charsets",
    "jdk.crypto.ec",
    "jdk.jfr",
    "jdk.management",
    "jdk.net",
    "jdk.unsupported",
    "jdk.zipfs"
) -join ","

Write-Host "Running jlink..."
& jlink `
    --add-modules $Modules `
    --strip-debug `
    --no-man-pages `
    --no-header-files `
    --compress=zip-6 `
    --output $RuntimeDir
if ($LASTEXITCODE -ne 0) { throw "jlink failed with exit code $LASTEXITCODE" }

Write-Host "Running jpackage (--type app-image)..."
& jpackage `
    --type app-image `
    --name restfs `
    --app-version $AppVersion `
    --vendor "RestFS" `
    --description "RestFS self-hosted file service" `
    --input $InputDir `
    --main-jar restfs.jar `
    --runtime-image $RuntimeDir `
    --dest $AppImageDest `
    --win-console `
    --java-options "-Drestfs.standalone=true" `
    --java-options "-Drestfs.home=`$ROOTDIR" `
    --java-options "-Dfile.encoding=UTF-8" `
    --java-options "-Djava.awt.headless=true" `
    --java-options "-XX:MaxRAMPercentage=65" `
    --java-options "-XX:+ExitOnOutOfMemoryError"
if ($LASTEXITCODE -ne 0) { throw "jpackage failed with exit code $LASTEXITCODE" }

$BundleRoot = Join-Path $AppImageDest "restfs"
New-Item -ItemType Directory -Path (Join-Path $BundleRoot "config"), (Join-Path $BundleRoot "sql") -Force | Out-Null
Copy-Item (Join-Path $PSScriptRoot "restfs.env.example") (Join-Path $BundleRoot "config\restfs.env.example")
Copy-Item (Join-Path $PSScriptRoot "README.txt") (Join-Path $BundleRoot "README.txt")
Copy-Item (Join-Path $RepoRoot "deploy\sql\mysql.sql") (Join-Path $BundleRoot "sql\mysql.sql")
Copy-Item (Join-Path $RepoRoot "LICENSE") (Join-Path $BundleRoot "LICENSE")

$ArchiveName = "restfs-$Version-windows-x64"
$StagingRoot = Join-Path $WorkDir $ArchiveName
Move-Item $BundleRoot $StagingRoot

$ZipPath = Join-Path $OutFullDir "$ArchiveName.zip"
if (Test-Path $ZipPath) { Remove-Item $ZipPath -Force }
Write-Host "Creating archive $ZipPath..."
Compress-Archive -Path $StagingRoot -DestinationPath $ZipPath -CompressionLevel Optimal

Write-Host "Done: $ZipPath"
