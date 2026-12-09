param(
    [string]$Version = "0.1.0",
    [string]$InnoCompiler
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$Utf8 = [System.Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = $Utf8

function Invoke-Checked {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program exited with code $LASTEXITCODE" }
}

if (!$InnoCompiler) {
    $InnoCompiler = @(
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
        "$env:ProgramFiles\Inno Setup 6\ISCC.exe"
    ) | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (!$InnoCompiler) { throw 'Inno Setup 6 compiler not found. Pass -InnoCompiler with its full path.' }

$uv = (Get-Command uv -ErrorAction Stop).Source
Invoke-Checked $uv @('python','install','3.12')
$python = (& $uv python find --managed-python 3.12).Trim()
if ($LASTEXITCODE -ne 0 -or !(Test-Path $python)) { throw 'Managed Python 3.12 was not found.' }
$pythonRoot = Split-Path $python
$stage = Join-Path $env:TEMP ('ailamp-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
$null = New-Item -ItemType Directory -Path "$stage\python","$stage\desktop","$stage\app\src\main\assets","$stage\app\src\main\res\raw"
Copy-Item "$pythonRoot\*" "$stage\python" -Recurse
Copy-Item '..\..\ailamp_desktop' "$stage\desktop" -Recurse
Copy-Item '..\..\..\app\src\main\python' "$stage\app\src\main" -Recurse
$resources = "$stage\app\src\main\res"
foreach ($folder in Get-ChildItem '..\..\..\app\src\main\res' -Directory -Filter 'values*') {
    $strings = Join-Path $folder.FullName 'strings.xml'
    if (Test-Path $strings) {
        $null = New-Item -ItemType Directory -Path "$resources\$($folder.Name)" -Force
        Copy-Item $strings "$resources\$($folder.Name)"
    }
}
Copy-Item '..\..\..\app\src\main\res\raw\diagnostic_speech.wav' "$resources\raw"
Copy-Item '..\..\..\app\src\main\assets\prompt_templates' "$stage\app\src\main\assets" -Recurse
foreach ($filename in 'config_template.json', 'alamp_config_template.json', 'sessions_template.sqlite3') {
    Copy-Item "..\..\..\app\src\main\assets\$filename" "$stage\app\src\main\assets"
}

$wheel = 'nanobot_ai-0.5.0-py3-none-any.whl'
$dependencyDir = Join-Path $PSScriptRoot '.build'
$null = New-Item -ItemType Directory -Path $dependencyDir -Force
$localizedWheel = Join-Path $dependencyDir $wheel
Invoke-Checked $python @('..\..\..\scripts\package_webui_locales.py', "..\..\..\app\$wheel", $localizedWheel)
Invoke-Checked $uv @('pip','install','--python',$python,'--target',"$stage\python\Lib\site-packages",
                   'PySide6==6.11.3','sqlite-vec==0.1.9',$localizedWheel)

# PySide6 Addons supplies both backends. Only ship WebView2 on Windows.
$qt = "$stage\python\Lib\site-packages\PySide6"
Get-ChildItem -LiteralPath $qt -Recurse | Where-Object {
    $_.Name -match 'webengine|^icudtl\.dat$|^v8_context_snapshot(?:_.*)?\.bin$'
} | Sort-Object -Property { $_.FullName.Length } -Descending | ForEach-Object {
    Remove-Item -LiteralPath $_.FullName -Recurse -Force
}

$check = "$stage\desktop\_check_windows_bundle.py"
Copy-Item "$PSScriptRoot\check_bundle.py" $check
Push-Location "$stage\desktop"
try {
    Invoke-Checked "$stage\python\python.exe" @($check)
} finally {
    Pop-Location
    Remove-Item $check
}
Copy-Item "$stage\AI-Lamp.ico" "$PSScriptRoot\ai-lamp.ico" -Force
Invoke-Checked $InnoCompiler @('/Qp', "/DStageDir=$stage", "/DAppVersion=$Version", "$PSScriptRoot\AI-Lamp.iss")
Remove-Item $stage -Recurse -Force
