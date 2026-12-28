# Перенос настроек лаунчера (версия 3.4 и новее) через adb.
#   settings.ps1 -Tv 192.168.0.10:5555 -Export box.json   сохранить настройки в файл
#   settings.ps1 -Tv 192.168.0.10:5555 -Import box.json   записать; лучше сразу после установки, до первого запуска
# В файле есть ключ Govee: никуда его не отправлять.
param([Parameter(Mandatory)][string]$Tv, [string]$Export, [string]$Import,
    [string]$Adb = "A:\AndroidToolchain\sdk\platform-tools\adb.exe")
$ErrorActionPreference = "Stop"
$utf8 = New-Object Text.UTF8Encoding $false
$cmd = "am broadcast --include-stopped-packages -n com.home.blacklauncher/.SettingsTransfer"
if ([bool]$Export -eq [bool]$Import) { throw "Нужно одно из двух: -Export или -Import" }
function Send($extra) {
    # Команду передаём через вход: длинная строка в аргументы Windows не помещается
    $answer = (($cmd + $extra) | & $adb -s $Tv shell) -join "`n"
    if ($answer -notmatch 'result=-1, data="([^"]*)"') { throw "Лаунчер не ответил или вернул ошибку: $answer" }
    $Matches[1]
}
if ($Import) {
    $all = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $Import).ProviderPath, $utf8) | ConvertFrom-Json
    # Фото отдельно: одна строка команды в Android не длиннее 128 КБ
    for ($i = 0; $i -lt "$($all.avatar)".Length; $i += 60000) {   # кратно 4, чтобы base64 не порвался
        $part = $all.avatar.Substring($i, [Math]::Min(60000, $all.avatar.Length - $i))
        $null = Send (" --es avatar $part --ez append " + ($i -gt 0).ToString().ToLower())
    }
    $json = @{ prefs = $all.prefs } | ConvertTo-Json -Depth 5 -Compress
    Send (" --es import " + [Convert]::ToBase64String($utf8.GetBytes($json)))
    return
}
$o = $utf8.GetString([Convert]::FromBase64String((Send ""))) | ConvertFrom-Json
$photo = ""
do { $part = Send " --ei photo_from $($photo.Length)"; $photo += $part } while ($part.Length -eq 60000)
if ($photo) { $o | Add-Member avatar $photo }
$path = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Export)
[IO.File]::WriteAllText($path, ($o | ConvertTo-Json -Depth 5), $utf8)
Write-Output "Сохранено: $path"
