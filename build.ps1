# Сборка APK лаунчера без Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Инструменты лежат в A:\AndroidToolchain. Сборка идёт через ASCII-ссылку, потому что
# часть инструментов Android не любит кириллицу в путях.
# Без launcher.keystore получается неподписанный APK: новый ключ сам не создаётся, иначе
# обновить установленный лаунчер было бы нельзя. -TestKey — подписать отладочным ключом для эмулятора.
# -Usb — сборка для флешки: внутри ещё ByeByeDPI и фильтр рекламы VK из usb\apps (мастер «Настроить всё» ставит их сам).
param([switch]$TestKey, [switch]$Usb)
$ErrorActionPreference = "Stop"

$link = Join-Path $env:TEMP "tvlauncher-build-link"
if (-not (Test-Path $link)) {
    New-Item -ItemType Junction -Path $link -Target $PSScriptRoot | Out-Null
}
$proj  = $link
$tools = "A:\AndroidToolchain"
$bt    = "$tools\sdk\build-tools\34.0.0"
$jar   = "$tools\sdk\platforms\android-34\android.jar"
$out   = "$proj\build"

$javac = Get-ChildItem "$tools\jdk" -Recurse -Depth 3 -Filter javac.exe | Select-Object -First 1
if (-not $javac) { throw "JDK не найден в $tools\jdk" }
$env:JAVA_HOME = Split-Path (Split-Path $javac.FullName)
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force "$out\classes", "$out\dex" | Out-Null

& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$out\res.zip"
if ($LASTEXITCODE) { throw "aapt2 compile" }
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $jar --manifest "$proj\AndroidManifest.xml" "$out\res.zip"
if ($LASTEXITCODE) { throw "aapt2 link" }

$sources = Get-ChildItem "$proj\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 --release 8 -nowarn -classpath $jar -d "$out\classes" @sources
if ($LASTEXITCODE) { throw "javac" }

$classes = Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --release --min-api 26 --lib $jar --output "$out\dex" @classes
if ($LASTEXITCODE) { throw "d8" }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\base.apk", "Update")
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", "classes.dex") | Out-Null
if ($Usb) {
    foreach ($apk in "byedpi.apk", "vkfilter.apk") {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$proj\usb\apps\$apk", "assets/apps/$apk", "NoCompression") | Out-Null
    }
}
$zip.Dispose()

& "$bt\zipalign.exe" -p -f 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "zipalign" }

$ks = "$proj\launcher.keystore"
$name = "launcher.apk"; $pass = "file:$ks.pass"   # пароль — в launcher.keystore.pass рядом с ключом
if ($TestKey) { $ks = "$env:USERPROFILE\.android\debug.keystore"; $name = "launcher-test.apk"; $pass = "pass:android" }
if ($Usb) { $name = $name -replace "launcher", "launcher-usb" }
if (-not (Test-Path $ks)) {
    Copy-Item "$out\aligned.apk" "$out\launcher-unsigned.apk"
    Write-Output "OK, без подписи (нет launcher.keystore): $PSScriptRoot\build\launcher-unsigned.apk"
    return
}
& "$bt\apksigner.bat" sign --ks $ks --ks-pass $pass --out "$out\$name" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "apksigner" }

Write-Output "OK: $PSScriptRoot\build\$name"
