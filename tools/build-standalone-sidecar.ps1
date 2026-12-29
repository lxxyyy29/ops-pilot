param(
    [switch]$SkipMaven,
    [string]$OutDir = "opspilot-desktop/src-tauri/sidecar"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
Set-Location -LiteralPath $RepoRoot

function Find-Jlink {
    if ($env:JAVA_HOME) {
        $cand = Join-Path $env:JAVA_HOME "bin\jlink.exe"
        if (Test-Path -LiteralPath $cand) { return $cand }
    }
    $cmd = Get-Command jlink.exe -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $jdkCand = Get-ChildItem -Path "C:\Program Files\Java" -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName "bin\jlink.exe" } |
        Where-Object { Test-Path -LiteralPath $_ } |
        Select-Object -First 1
    if ($jdkCand) { return $jdkCand }
    throw "未找到 jlink.exe（需要 JDK 17+，请设置 JAVA_HOME）。"
}

$targetDir = if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $RepoRoot $OutDir }
$jreDir = Join-Path $targetDir "jre"
$jarOut = Join-Path $targetDir "opspilot-standalone.jar"

if (-not $SkipMaven) {
    Write-Host "[1/3] 构建免 Docker 单机版裁剪 JAR (-Pstandalone)..."
    & mvn -B -Pstandalone -pl opspilot-bootstrap -am package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven standalone 打包失败 (exit=$LASTEXITCODE)" }
}

$builtJar = Get-ChildItem -LiteralPath (Join-Path $RepoRoot "opspilot-bootstrap\target") -Filter "opspilot-bootstrap-*-standalone.jar" |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if (-not $builtJar) {
    throw "未找到 opspilot-bootstrap-*-standalone.jar，请先去掉 -SkipMaven 运行打包。"
}

New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
Copy-Item -LiteralPath $builtJar.FullName -Destination $jarOut -Force

Write-Host "[2/3] 使用 jlink 生成精简 JRE 17 sidecar..."
$jlink = Find-Jlink
if (Test-Path -LiteralPath $jreDir) {
    Remove-Item -LiteralPath $jreDir -Recurse -Force
}
$modules = "java.base,java.logging,java.naming,java.desktop,java.management,java.instrument,java.net.http,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.unsupported,jdk.httpserver,jdk.naming.dns,jdk.zipfs"
& $jlink `
    --add-modules $modules `
    --strip-debug `
    --no-man-pages `
    --no-header-files `
    --compress=2 `
    --output $jreDir
if ($LASTEXITCODE -ne 0) { throw "jlink 构建精简 JRE 失败 (exit=$LASTEXITCODE)" }

Write-Host "[3/3] 统计体积（真实测量）..."
$jarBytes = (Get-Item -LiteralPath $jarOut).Length
$jreBytes = 0L
Get-ChildItem -Path $jreDir -Recurse -File | ForEach-Object { $jreBytes += $_.Length }
$tmpZip = Join-Path ([System.IO.Path]::GetTempPath()) ("opspilot-sidecar-measure-" + [guid]::NewGuid().ToString("N") + ".zip")
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    Start-Sleep -Milliseconds 300
    [System.IO.Compression.ZipFile]::CreateFromDirectory($targetDir, $tmpZip, [System.IO.Compression.CompressionLevel]::Optimal, $false)
    $zipBytes = (Get-Item -LiteralPath $tmpZip).Length
} finally {
    if (Test-Path -LiteralPath $tmpZip) { Remove-Item -LiteralPath $tmpZip -Force }
}

$summary = [pscustomobject]@{
    JarPath = $jarOut
    JarMB   = [math]::Round($jarBytes / 1MB, 2)
    JreDir  = $jreDir
    JreMB   = [math]::Round($jreBytes / 1MB, 2)
    RawSumMB = [math]::Round(($jarBytes + $jreBytes) / 1MB, 2)
    ZipSumMB = [math]::Round($zipBytes / 1MB, 2)
}
$summary | Format-List
