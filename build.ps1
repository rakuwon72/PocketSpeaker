param(
    [string]$AndroidSdk = (Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk'),
    [string]$Java = 'C:\Program Files\Android\Android Studio\jbr',
    [string]$Output = (Join-Path $PSScriptRoot 'dist'),
    [string]$SigningKey = (Join-Path $env:USERPROFILE '.android\pocket-speaker-dev.p12')
)

$ErrorActionPreference = 'Stop'

function Invoke-BuildTool {
    param([string]$Tool, [Parameter(ValueFromRemainingArguments = $true)][string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Build command failed ($LASTEXITCODE): $Tool" }
}

$android = Join-Path $PSScriptRoot 'android'
$sdkTools = Join-Path $AndroidSdk 'build-tools\36.0.0'
$androidJar = Join-Path $AndroidSdk 'platforms\android-36\android.jar'
$javaBin = Join-Path $Java 'bin'
$javaExe = Join-Path $javaBin 'java.exe'
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$aapt = Join-Path $sdkTools 'aapt2.exe'
$signer = Join-Path $sdkTools 'lib\apksigner.jar'
$d8 = Join-Path $sdkTools 'lib\d8.jar'
$zipalign = Join-Path $sdkTools 'zipalign.exe'

$outputDir = New-Item -ItemType Directory -Force -Path $Output
$stage = New-Item -ItemType Directory -Path (Join-Path $outputDir.FullName ('build-' + [guid]::NewGuid().ToString('N')))
try {
    $winExe = Join-Path $outputDir.FullName 'PocketSpeaker.exe'
    $cs = Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'windows') -Filter '*.cs' | Select-Object -ExpandProperty FullName
    Invoke-BuildTool $csc /nologo /target:winexe /platform:anycpu /optimize+ /unsafe+ /codepage:65001 "/out:$winExe" /reference:System.Windows.Forms.dll /reference:System.Drawing.dll @cs

    $resources = Join-Path $stage.FullName 'resources.zip'
    $unsigned = Join-Path $stage.FullName 'PocketSpeaker-unsigned.apk'
    $aligned = Join-Path $stage.FullName 'PocketSpeaker-aligned.apk'
    $classes = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'classes')).FullName
    $dex = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'dex')).FullName
    $generated = (New-Item -ItemType Directory -Path (Join-Path $stage.FullName 'generated')).FullName
    Invoke-BuildTool $aapt compile '--dir' (Join-Path $android 'res') '-o' $resources
    Invoke-BuildTool $aapt link '-I' $androidJar '--manifest' (Join-Path $android 'AndroidManifest.xml') '--java' $generated '-o' $unsigned $resources
    $sources = Get-ChildItem -LiteralPath (Join-Path $android 'src'),$generated -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName
    Invoke-BuildTool (Join-Path $javaBin 'javac.exe') '--release' '8' '-encoding' 'UTF-8' '-classpath' $androidJar '-d' $classes @sources
    $compiled = Get-ChildItem -LiteralPath $classes -Recurse -Filter '*.class' | Select-Object -ExpandProperty FullName
    Invoke-BuildTool $javaExe '-cp' $d8 'com.android.tools.r8.D8' '--lib' $androidJar '--min-api' '26' '--output' $dex @compiled

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::Open($unsigned, [System.IO.Compression.ZipArchiveMode]::Update)
    try {
        foreach ($file in (Get-ChildItem -LiteralPath $dex -Filter '*.dex')) {
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $file.FullName, $file.Name) | Out-Null
        }
    } finally { $archive.Dispose() }
    Invoke-BuildTool $zipalign '-f' '4' $unsigned $aligned

    if (-not (Test-Path -LiteralPath $SigningKey)) {
        New-Item -ItemType Directory -Force -Path ([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($SigningKey))) | Out-Null
        Invoke-BuildTool (Join-Path $javaBin 'keytool.exe') '-genkeypair' '-keystore' $SigningKey '-storetype' 'PKCS12' '-storepass' 'android' '-alias' 'pocket-speaker-dev' '-keyalg' 'RSA' '-keysize' '2048' '-validity' '10000' '-dname' 'CN=Pocket Speaker Development'
    }
    $apk = Join-Path $outputDir.FullName 'PocketSpeaker.apk'
    Invoke-BuildTool $javaExe '-jar' $signer 'sign' '--ks' $SigningKey '--ks-pass' 'pass:android' '--ks-key-alias' 'pocket-speaker-dev' '--v4-signing-enabled' 'false' '--out' $apk $aligned
    Invoke-BuildTool $javaExe '-jar' $signer 'verify' '--verbose' $apk
    Write-Output $winExe, $apk
} finally {
    $verifiedStage = [IO.Path]::GetFullPath($stage.FullName)
    $verifiedOutput = [IO.Path]::GetFullPath($outputDir.FullName).TrimEnd('\') + '\'
    if ($verifiedStage.StartsWith($verifiedOutput, [StringComparison]::OrdinalIgnoreCase) -and
        [IO.Path]::GetFileName($verifiedStage) -match '^build-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $verifiedStage -Recurse -Force
    }
}
