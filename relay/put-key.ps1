# Spidergram: uploads the Firebase service-account key to the push relay (secret SA_KEY) and deletes
# the downloaded file. Run it yourself after "Generate new private key" in the Firebase console:
# the key never has to be opened, pasted or shown to anyone.
$ErrorActionPreference = 'Stop'
$downloads = Join-Path $env:USERPROFILE 'Downloads'
$key = Get-ChildItem $downloads -Filter 'spidergram-fd327-firebase-adminsdk-*.json' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $key) {
    Write-Host "Ключ не найден в $downloads. Скачай его в Firebase: Настройки проекта -> Service accounts -> Generate new private key."
    exit 1
}
$node = Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages\OpenJS.NodeJS.LTS_*\node-v24*\node.exe" -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($node) { $env:PATH = "$($node.DirectoryName);$env:PATH" }
$env:WRANGLER_SEND_METRICS = 'false'
Push-Location $PSScriptRoot
try {
    cmd /c "npx wrangler secret put SA_KEY < `"$($key.FullName)`""
    if ($LASTEXITCODE -ne 0) { throw "wrangler вернул код $LASTEXITCODE" }
} finally {
    Pop-Location
}
Remove-Item -LiteralPath $key.FullName -Force
Write-Host 'Готово: ключ загружен в пересыльщик, файл из Загрузок удалён.'
