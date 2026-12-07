#requires -Version 7.0
[CmdletBinding()]
param(
    [string] $SdkRoot = $env:ANDROID_HOME,
    [string] $JavaHome = $env:JAVA_HOME,
    [switch] $CheckOnly
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

function Invoke-Tool {
    param([string] $Executable, [string[]] $Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Executable) exited with code $LASTEXITCODE."
    }
}

function Find-JdkTool {
    param([string] $Name)
    if ($JavaHome) { return Join-Path $JavaHome "bin/$Name.exe" }
    return (Get-Command "$Name.exe" -ErrorAction Stop).Source
}

$buildRoot = Join-Path $PSScriptRoot 'build'
if (-not $SdkRoot) { $SdkRoot = Join-Path $buildRoot 'sdk' }
$SdkRoot = (Resolve-Path -LiteralPath $SdkRoot).Path
$toolsRoot = Join-Path $SdkRoot 'build-tools/35.0.1'
$androidJar = Join-Path $SdkRoot 'platforms/android-35/android.jar'
$aapt = Join-Path $toolsRoot 'aapt2.exe'
$aligner = Join-Path $toolsRoot 'zipalign.exe'
$signer = Join-Path $toolsRoot 'lib/apksigner.jar'
$java = Find-JdkTool 'java'
$javac = Find-JdkTool 'javac'
$keytool = Find-JdkTool 'keytool'
$required = @($androidJar, $aapt, $java, $javac, $keytool)
if (-not $CheckOnly) {
    $required += $aligner, $signer
}
foreach ($tool in $required) {
    if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Required file was not found: $tool" }
}
$compilerVersion = Invoke-Tool $javac @('-version')
if ($compilerVersion -notmatch '^javac (\d+)' -or [int] $Matches[1] -lt 17) {
    throw "Use JDK 17 or later. Found: $compilerVersion"
}

$source = Join-Path $PSScriptRoot 'app/src/main'
$workRoot = Join-Path $buildRoot 'work'
$work = Join-Path $workRoot ([Guid]::NewGuid().ToString('N'))
$signing = Join-Path $buildRoot 'signing'
$outputDir = Join-Path $buildRoot 'outputs/apk'
$tests = Join-Path $work 'test-classes'
$cache = Join-Path $buildRoot 'maven'
New-Item -ItemType Directory -Force -Path $tests, $cache | Out-Null
if (-not $CheckOnly) { New-Item -ItemType Directory -Force -Path $signing, $outputDir | Out-Null }

$dependencies = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'maven-dependencies.json') -Raw | ConvertFrom-Json
$runtimeJars = @()
$testJars = @()
foreach ($dependency in $dependencies) {
    $name = Split-Path -Leaf $dependency.path
    $cached = Join-Path $cache $name
    $file = $cached
    if (-not (Test-Path -LiteralPath $cached -PathType Leaf)) {
        $file = Join-Path $work $name
        Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/$($dependency.path)" -OutFile $file -TimeoutSec 60 -MaximumRedirection 0
    }
    if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $dependency.sha256) { throw "Incorrect dependency hash: $name" }
    if ($file -ne $cached) { Move-Item -LiteralPath $file -Destination $cached }
    if ($dependency.testOnly) { $testJars += $cached } else { $runtimeJars += $cached }
}
$separator = [IO.Path]::PathSeparator
$javaSource = Join-Path $source 'java/io/ccgui/mobile/preview'
$testSources = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'app/src/test/java/io/ccgui/mobile/preview') -Filter '*Test.java' -File)
$jvmSources = @('RemoteAddress.java', 'RemoteFrames.java', 'RemoteClient.java', 'AssistantText.java', 'ComposerOptions.java', 'ComposerCache.java', 'Conversation.java', 'ConversationTimeline.java', 'MarkdownContent.java',
    'HistoryEdge.java', 'HistoryScroll.java', 'HistoryCache.java', 'EncryptedBytes.java', 'SessionDirectory.java', 'SessionNavigation.java', 'WorkspaceFolds.java', 'StartupProfile.java', 'ConnectionFlow.java') |
    ForEach-Object { Join-Path $javaSource $_ }
$jvmClassPath = ($runtimeJars + $testJars) -join $separator
Invoke-Tool $javac (@('--release', '8', '-Xlint:-options', '-encoding', 'UTF-8', '-classpath', $jvmClassPath, '-d', $tests) + $jvmSources + $testSources.FullName)
foreach ($test in $testSources) {
    $parameters = @()
    if ($test.BaseName -eq 'RemotePairingTest') {
        $mockCertificate = Join-Path $work 'mock-relay.p12'
        Invoke-Tool $keytool @('-genkeypair', '-keystore', $mockCertificate, '-storetype', 'PKCS12', '-storepass', 'android',
            '-alias', 'loopback', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '7', '-dname', 'CN=localhost',
            '-ext', 'SAN=dns:localhost,ip:127.0.0.1')
        $parameters += $mockCertificate
    }
    if ($test.BaseName -eq 'HistoryCacheTest') { $parameters += $work }
    Invoke-Tool $java (@('-cp', (@($tests, $jvmClassPath) -join $separator), "io.ccgui.mobile.preview.$($test.BaseName)") + $parameters)
}

$gradleVersion = '8.9'
$gradleSha256 = 'd725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab'
$distribution = Join-Path $buildRoot 'gradle-distribution'
$archive = Join-Path $distribution "gradle-$gradleVersion-bin.zip"
$launcher = Join-Path $distribution "gradle-$gradleVersion/lib/gradle-launcher-$gradleVersion.jar"
if (-not (Test-Path -LiteralPath $archive -PathType Leaf)) {
    New-Item -ItemType Directory -Force -Path $distribution | Out-Null
    $download = Join-Path $work "gradle-$gradleVersion-bin.zip"
    Invoke-WebRequest -Uri "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip" -OutFile $download -TimeoutSec 300
    if ((Get-FileHash -LiteralPath $download -Algorithm SHA256).Hash -ne $gradleSha256) { throw 'Incorrect Gradle distribution hash.' }
    Move-Item -LiteralPath $download -Destination $archive
}
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $gradleSha256) { throw 'Incorrect Gradle distribution hash.' }
if (-not (Test-Path -LiteralPath $launcher -PathType Leaf)) {
    [IO.Compression.ZipFile]::ExtractToDirectory($archive, $distribution)
}

$gradleTask = if ($CheckOnly) { ':app:compileReleaseJavaWithJavac' } else { ':app:assembleRelease' }
$previousJavaHome = $env:JAVA_HOME
$previousAndroidHome = $env:ANDROID_HOME
$previousSdkRoot = $env:ANDROID_SDK_ROOT
try {
    $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $java)
    $env:ANDROID_HOME = $SdkRoot
    $env:ANDROID_SDK_ROOT = $SdkRoot
    Invoke-Tool $java @('-cp', $launcher, 'org.gradle.launcher.GradleMain', '--no-daemon', '--console', 'plain',
        '--gradle-user-home', (Join-Path $buildRoot 'gradle-home'), '--project-cache-dir', (Join-Path $buildRoot 'gradle-cache'),
        '--project-dir', $PSScriptRoot, $gradleTask)
} finally {
    $env:JAVA_HOME = $previousJavaHome
    $env:ANDROID_HOME = $previousAndroidHome
    $env:ANDROID_SDK_ROOT = $previousSdkRoot
}
if ($CheckOnly) {
    Write-Output 'JVM checks and Android resource/Java compilation passed. No APK generated.'
    return
}
$unsigned = Join-Path $buildRoot 'gradle-app/outputs/apk/release/app-release-unsigned.apk'
$aligned = Join-Path $work 'aligned.apk'
$staged = Join-Path $work 'signed.apk'
Invoke-Tool $aligner @('-f', '4', $unsigned, $aligned)

$previewKey = Join-Path $signing 'preview.p12'
if (-not (Test-Path -LiteralPath $previewKey -PathType Leaf)) {
    Invoke-Tool $keytool @('-genkeypair', '-keystore', $previewKey, '-storetype', 'PKCS12', '-storepass', 'android',
        '-alias', 'ccgui-preview', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-dname', 'CN=CC GUI Android Preview')
}
Invoke-Tool $java @('-jar', $signer, 'sign', '--ks', $previewKey, '--ks-pass', 'pass:android', '--ks-key-alias', 'ccgui-preview',
    '--v4-signing-enabled', 'false', '--out', $staged, $aligned)
Invoke-Tool $aligner @('-c', '4', $staged)
Invoke-Tool $java @('-jar', $signer, 'verify', '--verbose', '--print-certs', $staged)
$badging = Invoke-Tool $aapt @('dump', 'badging', $staged)
$badging | Write-Output
$package = $badging | Select-String "^package: name='io\.ccgui\.mobile\.preview'.*versionName='(\d+\.\d+\.\d+)'"
if (-not $package) { throw 'Unexpected APK package or version.' }
$version = $package.Matches[0].Groups[1].Value

$output = Join-Path $outputDir "CC-GUI-Mobile-$version-preview.apk"
Copy-Item -LiteralPath $staged -Destination $output -Force
$apk = Get-Item -LiteralPath $output
$hash = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash
Write-Output "APK: $($apk.FullName) ($($apk.Length) bytes)"
Write-Output "SHA-256: $hash"
