param(
    [string]$Project = '',
    [string]$Studio = $env:ANDROID_STUDIO_HOME,
    [switch]$Build, [switch]$Check, [switch]$Smoke
)
$ErrorActionPreference='Stop'
function Get-SolarArtifact([string]$Location, [string]$RepositoryPath, [string]$Digest) {
    if ((Test-Path -LiteralPath $Location) -and (Get-FileHash -LiteralPath $Location).Hash -eq $Digest) {return}
    $tmp = "$Location.$([guid]::NewGuid().ToString('N')).part"
    foreach ($repository in 'https://repo.maven.apache.org/maven2','https://repo1.maven.org/maven2','https://maven-central.storage-download.googleapis.com/maven2') {
        try {
            Invoke-WebRequest "$repository/$RepositoryPath" -UseBasicParsing -OutFile $tmp -TimeoutSec 240
            if ((Get-FileHash -LiteralPath $tmp).Hash -ne $Digest) {throw 'Checksum mismatch'}
            Move-Item -LiteralPath $tmp -Destination $Location -Force
            return
        } catch { Write-Warning $_.Exception.Message }
        finally { if(Test-Path -LiteralPath $tmp) {Remove-Item -LiteralPath $tmp} }
    }
    throw "Failed to fetch $RepositoryPath"
}
if (!$Studio) { $Studio = @("D:\AndroidStudio", "$env:ProgramFiles\Android\Android Studio") | Where-Object {Test-Path "$_\plugins\Kotlin\kotlinc\lib\compose-compiler-plugin.jar"} | Select-Object -First 1 }
if (!$Studio) { throw 'Set ANDROID_STUDIO_HOME or pass -Studio with the Android Studio 2026.2 installation directory.' }
$root=Split-Path $PSScriptRoot
$java="$Studio\jbr\bin\java.exe"
$lib="$Studio\lib"
$kot="$Studio\plugins\Kotlin\kotlinc"
$out="$PSScriptRoot\build"
[void][IO.Directory]::CreateDirectory($out)
$jar="$out\Solar.jar"
$version='0.41.0-262.10968.63'
$jewel="$out\jewel-int-ui-standalone-$version.jar"
Get-SolarArtifact $jewel "org/jetbrains/jewel/jewel-int-ui-standalone/$version/jewel-int-ui-standalone-$version.jar" '590EE8D840B16340EF599AEC81806C23F8621C6B7D0041F8DCDB3089ABB542E9'
$deps=@('intellij.libraries.jbr','intellij.platform.jewel.foundation','intellij.platform.jewel.ui',
    'intellij.libraries.jediterm.ui','intellij.libraries.jediterm.core','intellij.libraries.pty4j',
    'intellij.platform.jewel.markdown.core','intellij.platform.jewel.markdown.extensions.gfmTables',
    'intellij.platform.jewel.markdown.extensions.gfmStrikethrough',
    'intellij.libraries.compose.foundation.desktop','intellij.libraries.compose.runtime.desktop',
    'intellij.libraries.skiko','intellij.libraries.kotlinx.coroutines.core','intellij.libraries.kotlinx.collections.immutable',
    'intellij.libraries.gson','intellij.libraries.kotlinx.serialization.core','intellij.libraries.kotlinx.serialization.json',
    'intellij.platform.core.ui','intellij.platform.feedback','annotations','util-8','util','intellij.platform.icons.impl.intellij','intellij.platform.util.ui')
$cp=($deps | ForEach-Object {"$lib\$_.jar"}) -join ';'
foreach ($file in $cp.Split(';')) {
    if (!(Test-Path -LiteralPath $file)) {throw "Missing $file. Select Android Studio AI-262.10968.63 using -Studio."}
}
$cp="$kot\lib\kotlin-stdlib.jar;$jewel;$cp"
$sources = @(Get-ChildItem "$PSScriptRoot\src" -Recurse -Filter *.kt)
if ($Build -or !(Test-Path $jar) -or ($sources | Where-Object {$_.LastWriteTimeUtc -gt (Get-Item $jar).LastWriteTimeUtc})) {
    & $java '-Xmx2g' "-Dkotlin.home=$kot" -cp "$kot\lib\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 21 "-Xplugin=$kot\lib\compose-compiler-plugin.jar" -cp $cp -d "$out\compiled.jar" @($sources.FullName)
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
    Move-Item -LiteralPath "$out\compiled.jar" -Destination $jar -Force
}
if ($Build -and !$Check -and !$Smoke) {exit 0}
if (!$Project) { $Project=$root }
$swing = "$out\kotlinx-coroutines-swing-1.10.2.jar"
Get-SolarArtifact $swing 'org/jetbrains/kotlinx/kotlinx-coroutines-swing/1.10.2/kotlinx-coroutines-swing-1.10.2.jar' '02BDB85F20EC08004429ABF6887E8D0E40F3AB637D7462F817F0F8ABBE7D1EB5'
$argList=@("-Dsolar.icons=$lib\intellij.platform.ide.jar","-Dsolar.home=$root","-Dskiko.library.path=$lib\skiko-awt-runtime-all","-Djava.library.path=$lib\skiko-awt-runtime-all","--enable-native-access=ALL-UNNAMED",'-cp',"$jar;$cp;$swing",'solar.MainKt',(Resolve-Path -LiteralPath $Project).Path)
$argList=@("-Djna.boot.library.path=$lib\jna\amd64","-Dpty4j.preferred.native.folder=$lib\pty4j")+$argList
if ($Check) { $argList+='--check' }
if ($Smoke) {
    if ($env:SOLAR_CAPTURE -eq '1' -or $env:SOLAR_CAPTURE_MENUS -eq '1' -or $env:SOLAR_CAPTURE_DOCS -eq '1') {
        [void][IO.Directory]::CreateDirectory((Join-Path $root 'build_input'))
    }
    $argList+='--smoke'
}
& $java @argList
exit $LASTEXITCODE
