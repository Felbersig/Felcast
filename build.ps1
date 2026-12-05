# Compile et installe Felcast.
#
# Necessite un JDK 21. Si JAVA_HOME pointe ailleurs, passer -JavaHome :
#   .\build.ps1 -JavaHome "C:\Program Files\Eclipse Adoptium\jdk-21..."
#
#   .\build.ps1              compile les deux APK
#   .\build.ps1 -Receiver    compile et installe le receveur sur le projecteur
#   .\build.ps1 -Sender      compile et installe l emetteur sur le telephone

param(
    [switch]$Receiver,
    [switch]$Sender,
    [string]$JavaHome
)

$ErrorActionPreference = "Stop"
if ($JavaHome) { $env:JAVA_HOME = $JavaHome }

Push-Location $PSScriptRoot
try {
    & .\gradlew.bat :sender:assembleDebug :receiver:assembleDebug
    if ($LASTEXITCODE -ne 0) { throw "compilation echouee" }

    $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"

    if ($Receiver) {
        Write-Host "`nInstallation du receveur..." -ForegroundColor Cyan
        & $adb install -r "receiver\build\outputs\apk\debug\receiver-debug.apk"
    }

    if ($Sender) {
        Write-Host "`nInstallation de l emetteur..." -ForegroundColor Cyan
        & $adb install -r "sender\build\outputs\apk\debug\sender-debug.apk"
    }

    Write-Host "`nAPK produits :" -ForegroundColor Green
    Get-ChildItem -Path "sender\build\outputs\apk\debug\*.apk", "receiver\build\outputs\apk\debug\*.apk" |
        ForEach-Object { "  {0}  ({1:N1} Mo)" -f $_.FullName, ($_.Length / 1MB) }
}
finally {
    Pop-Location
}
