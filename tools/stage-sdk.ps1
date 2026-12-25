# Local staging only. Run from the repository root with JDK 21, Gradle 8.10.2, Maven 3.9 and Node 22.
param([string[]]$MavenArgs = @(), [switch]$SkipBuild)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$version = (Get-Content (Join-Path $root 'restfs-sdk-kotlin/gradle.properties') -Raw | ConvertFrom-StringData).version
$groupPath = 'io/github/yyyyyyyysssss'
$js = Get-Content (Join-Path $root 'restfs-sdk-js/package.json') -Raw | ConvertFrom-Json
if ($js.version -ne $version) { throw 'SDK versions differ' }
$stage = Join-Path $root "target/stage/$version"
$package = $js.name.TrimStart('@').Replace('/', '-') + "-$version.tgz"
$artifact = "restfs-sdk-kotlin-jvm-$version"
function Invoke-CheckedCommand([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Executable exited with $LASTEXITCODE" }
}
Push-Location $root
try {
    New-Item -ItemType Directory -Force -Path $stage | Out-Null
    if (!$SkipBuild) {
        Invoke-CheckedCommand mvn ($MavenArgs + @('verify'))
        Invoke-CheckedCommand npm @('ci','--no-audit','--no-fund')
        Invoke-CheckedCommand npm @('test')
    }
    Invoke-CheckedCommand mvn ($MavenArgs + @('-pl','restfs-server',
        'org.apache.maven.plugins:maven-dependency-plugin:3.8.0:build-classpath','-Dmdep.outputFile=target/classpath.txt'))
    $tasks = @('publishJvmPublicationToStageRepository','integrationClasspath')
    if (!$SkipBuild) { $tasks += 'jvmTest' }
    Invoke-CheckedCommand gradle (@('-p','restfs-sdk-kotlin') + $tasks)
    Push-Location restfs-sdk-js
    try {
        Invoke-CheckedCommand npm @('pack','--pack-destination',$stage)
        Invoke-CheckedCommand npm @('publish','--dry-run','--ignore-scripts','--access','public','--registry=https://registry.npmjs.org')
    } finally { Pop-Location }
    $consumer = Join-Path $root ("target/sdk-consumer-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $consumer | Out-Null
    Push-Location $consumer
    try {
        Set-Content -Path package.json -Value '{"private":true,"type":"module"}' -Encoding ascii
        Invoke-CheckedCommand npm @('install','--prefer-offline','--no-fund','--no-audit','--ignore-scripts','--registry=https://registry.npmjs.org',
            "$stage/$package")
        Invoke-CheckedCommand node @('--input-type=module','-e',"import '$($js.name)'; import '$($js.name)/node'")
        Copy-Item "$root/examples/javascript/browser.ts" .
        Invoke-CheckedCommand node @("$root/node_modules/typescript/bin/tsc",'--noEmit','--strict',
            '--module','NodeNext','--target','ES2022','browser.ts')
    } finally { Pop-Location }
    $sdkJar = "$stage/maven/$groupPath/restfs-sdk-kotlin-jvm/$version/$artifact.jar"
    $deps = Get-Content restfs-sdk-kotlin/build/classpath.txt -Raw
    Invoke-CheckedCommand javac @('--release','17','-cp',"$sdkJar$([IO.Path]::PathSeparator)$deps",
        '-d',$consumer,'examples/java/Upload.java')
    $oldJar = $env:SDK_JAR
    $oldDist = $env:SDK_JS_DIST
    $env:SDK_JS_DIST = "$consumer/node_modules/$($js.name)/dist"
    $env:SDK_JAR = $sdkJar
    try { Invoke-CheckedCommand node @('tools/sdk-integration.mjs') }
    finally { $env:SDK_JAR = $oldJar; $env:SDK_JS_DIST = $oldDist }
    Get-ChildItem -Path $stage -Recurse -File -Include '*.jar','*.tgz','*.pom' |
        Get-FileHash -Algorithm SHA256 | ForEach-Object { "$($_.Hash)  $([IO.Path]::GetRelativePath($stage,$_.Path))" } |
        Set-Content (Join-Path $stage 'SHA256SUMS') -Encoding ascii
} finally { Pop-Location }
