# Run with PowerShell 7, JDK 21, Maven 3.9 and Node 22.
param([string[]]$MavenArgs = @(), [switch]$BrowserTest)
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    npm ci --no-audit --no-fund
    if ($LASTEXITCODE) { throw 'Workspace installation failed' }
    npm test
    if ($LASTEXITCODE) { throw 'SDK tests failed' }
    npm run build
    if ($LASTEXITCODE) { throw 'Console build failed' }
    mvn @MavenArgs -Pconsole verify
    if ($LASTEXITCODE) { throw 'Server verification failed' }
    if ($BrowserTest) {
        mvn @MavenArgs -pl restfs-server org.apache.maven.plugins:maven-dependency-plugin:3.8.0:build-classpath '-Dmdep.outputFile=target/classpath.txt'
        if ($LASTEXITCODE) { throw 'Test classpath failed' }
        npm run test:console
        if ($LASTEXITCODE) { throw 'Browser verification failed' }
    }
} finally { Pop-Location }
