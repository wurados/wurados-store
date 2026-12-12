param([switch]$Offline, [switch]$Test)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-Location (Split-Path $PSScriptRoot -Parent)
$projectRoot = (Get-Location).Path
$sharedTools = Join-Path (Split-Path $projectRoot -Parent) '.tools'
if (!$env:JAVA_HOME -and (Test-Path "$sharedTools/jdk17.0.21_1/bin/java.exe")) {
    $env:JAVA_HOME = (Resolve-Path "$sharedTools/jdk17.0.21_1").Path
}
if (!$env:ANDROID_HOME -and (Test-Path .local/sdk)) { $env:ANDROID_HOME = (Resolve-Path .local/sdk).Path }
$local = (New-Item -ItemType Directory -Force .local).FullName
if (!$env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME = Join-Path $local 'gradle-home' }
if (!$env:ANDROID_USER_HOME) { $env:ANDROID_USER_HOME = (New-Item -ItemType Directory -Force .local/android-user).FullName }
$gradle = if (Test-Path .local/gradle-8.11.1/bin/gradle.bat) {
    (Resolve-Path .local/gradle-8.11.1/bin/gradle.bat).Path
} elseif (Test-Path gradlew.bat) { (Resolve-Path gradlew.bat).Path } else { 'gradle' }
if (!$env:ANDROID_KEYSTORE) {
    $dir = (New-Item -ItemType Directory -Force .local/keys).FullName
    $keystore = Join-Path $dir 'store.p12'
    $password = Join-Path $dir 'store.key'
    $keytool = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/keytool.exe' } else { 'keytool' }
    if ((Test-Path $keystore) -ne (Test-Path $password)) { throw 'Signing files are incomplete. Restore the original key pair before building.' }
    if (!(Test-Path $keystore)) {
        [IO.File]::WriteAllText($password, [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)))
        & $keytool -genkeypair -alias wurados-store -storetype PKCS12 -keystore $keystore -storepass:file $password -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=WuradOS Store'
    }
    $env:ANDROID_KEYSTORE = $keystore
    $env:ANDROID_STORE_PASSWORD = [IO.File]::ReadAllText($password)
    $env:ANDROID_KEY_ALIAS = 'wurados-store'
    $env:ANDROID_KEY_PASSWORD = $env:ANDROID_STORE_PASSWORD
}
$argsList = @(':app:assembleRelease','--console=plain')
if ($Offline) { $argsList += '--offline' }
if ($Test) { $argsList += ':app:testReleaseUnitTest' }
& $gradle @argsList
New-Item -ItemType Directory -Force dist | Out-Null
Copy-Item app/build/outputs/apk/release/app-release.apk dist/WuradOS-Store.apk -Force
