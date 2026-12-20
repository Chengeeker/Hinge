# Uses Windows PowerShell's built-in UI Automation assemblies on a fresh hosted VM.
$ErrorActionPreference = 'Stop'
$profileDir = Join-Path $env:LOCALAPPDATA 'Hinge'
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    (Test-Path -LiteralPath $profileDir) -or (Get-Process -Name Hinge -ErrorAction SilentlyContinue)) {
    throw 'This test requires a clean, GitHub-hosted Windows runner.'
}
$exe = (Resolve-Path "$env:RUNNER_TEMP\portable\Hinge.exe").Path
$evidence = (New-Item -ItemType Directory -Path 'build/windows-transfer-ui' -Force).FullName
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,System.Drawing,System.Windows.Forms
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class TestWindow {
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
}
'@
[void][TestWindow]::SetProcessDPIAware()

# Seed only the app's regular files. Let startup rebuild the three pending rows.
[void](New-Item -ItemType Directory -Path $profileDir)
$queue = Join-Path $profileDir 'pending-file-sends.json'
$history = Join-Path $profileDir 'transfer-history.json'
$files = @('A','B','C' | ForEach-Object {
    $path = Join-Path $env:RUNNER_TEMP "$_.txt"
    [IO.File]::WriteAllText($path, "sample-$_")
    $path
})
$batch = @{
    Id = [guid]::NewGuid().ToString('N')
    DeviceId = [guid]::NewGuid().ToString()
    CreatedAtUtc = [DateTimeOffset]::UtcNow.ToString('o')
    FilePaths = $files
}
$waiting = @{
    id = 'uploaded'
    deviceId = $batch.DeviceId
    deviceName = '测试手机'
    direction = 'Send'
    state = 'AwaitingPickup'
    fileName = 'Uploaded.txt'
    createdAtUtc = [DateTimeOffset]::UtcNow.AddMinutes(-1).ToString('o')
}
[IO.File]::WriteAllText($queue, (ConvertTo-Json -InputObject @($batch) -Depth 4))
[IO.File]::WriteAllText($history, (ConvertTo-Json -InputObject @($waiting) -Depth 4))

$buttons = [Windows.Automation.PropertyCondition]::new(
    [Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::Button)
function Find-TransferButton([string]$pattern) {
    for ($i = 0; $i -lt 45; $i++) {
        if ($app.HasExited) { throw "App exited: $($app.ExitCode)" }
        $all = $window.FindAll([Windows.Automation.TreeScope]::Descendants, $buttons)
        $found = @($all | Where-Object { $_.Current.Name -match $pattern })
        if ($found.Count -eq 1) { return $found[0] }
        Start-Sleep -Milliseconds 200
    }
    throw "Expected one $pattern. Buttons: $(($all | ForEach-Object { $_.Current.Name }) -join ', ')"
}

function Invoke-TransferButton([string]$pattern) {
    $item = Find-TransferButton $pattern
    if (!$item.Current.IsEnabled -or $item.Current.ProcessId -ne $app.Id) { throw "Inactive or wrong process: $pattern" }
    Write-Output "Invoking $($item.Current.Name)"
    $item.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
    Start-Sleep -Milliseconds 600
}

function Save-TransferView([string]$name) {
    [void][TestWindow]::SetForegroundWindow($handle)
    Start-Sleep -Milliseconds 450
    if ([TestWindow]::GetForegroundWindow() -ne $handle) { throw 'Unexpected foreground window' }
    $bounds = $window.Current.BoundingRectangle
    $rect = [Drawing.Rectangle]::Intersect([Windows.Forms.Screen]::PrimaryScreen.Bounds,
        [Drawing.Rectangle]::new($bounds.X, $bounds.Y, $bounds.Width, $bounds.Height))
    $bitmap = [Drawing.Bitmap]::new($rect.Width, $rect.Height)
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    try {
        $graphics.CopyFromScreen($rect.Location, [Drawing.Point]::Empty, $rect.Size)
        if ([TestWindow]::GetForegroundWindow() -ne $handle) { throw 'Focus changed during capture' }
        $bitmap.Save("$evidence\$name.png", [Drawing.Imaging.ImageFormat]::Png)
    } finally {
        $graphics.Dispose()
        $bitmap.Dispose()
    }
}

function Assert-PreservedTransfers([bool]$cleaned) {
    $pending = [object[]](Get-Content -Raw -Encoding UTF8 -LiteralPath $queue | ConvertFrom-Json)
    $rows = [object[]](Get-Content -Raw -Encoding UTF8 -LiteralPath $history | ConvertFrom-Json)
    if ($pending.Count -ne 1 -or $pending[0].Id -ne $batch.Id -or
        ($pending[0].FilePaths -join '|') -ne (@($files[0],$files[2]) -join '|')) { throw 'Wrong files queued' }
    $cancelled = @($rows | Where-Object { $_.state -eq 'Cancelled' -and $_.fileName -eq 'B.txt' })
    $retained = @($rows | Where-Object { $_.id -eq 'uploaded' -and $_.state -eq 'AwaitingPickup' })
    if ($cancelled.Count -ne [int](!$cleaned) -or $retained.Count -ne 1 -or
        $rows.Count -ne (3 + $cancelled.Count) -or @($rows | Where-Object state -eq WaitingAccept).Count -ne 2) {
        throw 'Unexpected history or receipt state'
    }
    foreach ($path in $files) {
        if ([IO.File]::ReadAllText($path) -ne "sample-$([IO.Path]::GetFileNameWithoutExtension($path))") {
            throw 'An original file changed'
        }
    }
}

function Find-HingeControl([string]$id) {
    $condition = [Windows.Automation.PropertyCondition]::new(
        [Windows.Automation.AutomationElement]::AutomationIdProperty, $id)
    for ($i = 0; $i -lt 35; $i++) {
        $item = $window.FindFirst([Windows.Automation.TreeScope]::Descendants, $condition)
        if ($item -and $item.Current.ProcessId -eq $app.Id) { return $item }
        Start-Sleep -Milliseconds 200
    }
    throw "Missing Hinge control $id"
}

function Test-AppInformation {
    foreach ($key in 'checkUpdates','licenses','privacy','about') {
        $condition = [Windows.Automation.PropertyCondition]::new(
            [Windows.Automation.AutomationElement]::AutomationIdProperty, "Navigation.$key")
        if ($window.FindFirst([Windows.Automation.TreeScope]::Descendants, $condition)) {
            throw "Duplicate sidebar destination: $key"
        }
    }
    $last = Find-HingeControl 'SettingsPage.AboutButton'
    # Off-screen controls are invokable via UI Automation. Exercise the real
    # settings scroll surface too, so a clipped last group can't pass the test.
    $node = $last
    $scroll = $null
    while ($node -and $node.Current.ProcessId -eq $app.Id) {
        if ($node.TryGetCurrentPattern([Windows.Automation.ScrollPattern]::Pattern, [ref]$scroll) -and
            $scroll.Current.VerticallyScrollable) { break }
        $node = [Windows.Automation.TreeWalker]::RawViewWalker.GetParent($node)
        $scroll = $null
    }
    if ($scroll) { $scroll.SetScrollPercent([Windows.Automation.ScrollPattern]::NoScroll, 100) }
    Start-Sleep -Milliseconds 600
    $top = Find-HingeControl 'SettingsPage.CheckUpdatesButton'
    if ($last.Current.IsOffscreen -or $top.Current.IsOffscreen -or
        $last.Current.BoundingRectangle.Bottom -gt $window.Current.BoundingRectangle.Bottom) {
        throw 'Application information cannot be reached by scrolling Settings'
    }
    Save-TransferView 'app-information'
    foreach ($entry in @(
        @{ Id = 'About'; Label = '关于应用'; Back = 'AboutPage.BackToSettingsButton' },
        @{ Id = 'Licenses'; Label = '开放源代码许可'; Back = 'AppDocumentPage.BackToSettingsButton' },
        @{ Id = 'Privacy'; Label = '隐私政策'; Back = 'AppDocumentPage.BackToSettingsButton' },
        @{ Id = 'CheckUpdates'; Label = '检查更新'; Back = 'UpdateDialog.Close' }
    )) {
        $button = Find-HingeControl "SettingsPage.$($entry.Id)Button"
        if ($button.Current.Name -ne $entry.Label -or !$button.Current.IsEnabled) { throw "Bad entry $($entry.Id)" }
        $button.SetFocus()
        $button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
        $back = Find-HingeControl $entry.Back
        if ($entry.Id -in 'Licenses','Privacy') {
            $body = Find-HingeControl 'AppDocumentPage.Paragraphs'
            $listItem = [Windows.Automation.PropertyCondition]::new(
                [Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::ListItem)
            for ($i = 0; $i -lt 30; $i++) {
                $first = $body.FindFirst([Windows.Automation.TreeScope]::Descendants, $listItem)
                if ($first) { break }
                Start-Sleep -Milliseconds 150
            }
            if (!$first -or $first.Current.Name -match '读取失败') { throw "Unreadable document $($entry.Id)" }
            if ($entry.Id -eq 'Licenses') { [void](Find-HingeControl 'AppDocumentPage.Component') }
        }
        Save-TransferView "settings-$($entry.Id)"
        $back.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
        Start-Sleep -Milliseconds 500
        [void](Find-HingeControl 'SettingsPage.TransferSettingsButton')
    }
    Assert-PreservedTransfers $true
    Write-Output 'Verified Settings entries, About, offline notices and privacy, update dialog, return navigation and retained transfers.'
}

function Test-PairingSettings {
    $settings = Find-HingeControl 'Navigation.settings'
    $pattern = $null
    if ($settings.TryGetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern, [ref]$pattern)) {
        $pattern.Select()
    } else {
        $settings.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
    }
    Test-AppInformation
    Invoke-TransferButton '^传输与连接设置$'
    $box = Find-HingeControl 'TransferSettingsPage.PairingCodeTextBox'
    $save = Find-HingeControl 'TransferSettingsPage.SavePairingCodeButton'
    $key = 'HKEY_CURRENT_USER\Software\Hinge'
    if (!$box.Current.IsPassword -or $save.Current.Name -ne '开启' -or $save.Current.IsEnabled -or
        [Microsoft.Win32.Registry]::GetValue($key, 'PairingCode', '')) { throw 'Pairing should start disabled' }
    Save-TransferView 'pairing-off'

    # Send only a dummy value to this app's own masked field on the disposable runner.
    $box.SetFocus()
    foreach ($digits in @('13579','2')) {
        Start-Sleep -Milliseconds 300
        if ([TestWindow]::GetForegroundWindow() -ne $handle -or !$box.Current.HasKeyboardFocus) {
            throw 'Lost focus before pairing input'
        }
        [Windows.Forms.SendKeys]::SendWait($digits)
        Start-Sleep -Milliseconds 300
        if ($save.Current.IsEnabled -ne ($digits.Length -eq 1)) { throw 'Incorrect six digit validation' }
    }
    $save.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
    $clear = Find-HingeControl 'TransferSettingsPage.ClearPairingCodeButton'
    if ($save.Current.Name -ne '更改' -or $save.Current.IsEnabled -or !$clear.Current.IsEnabled -or
        [Microsoft.Win32.Registry]::GetValue($key, 'PairingCode', '') -ne '135792') {
        throw 'Pairing was not applied or identical input can be resubmitted'
    }
    Save-TransferView 'pairing-on'
    Invoke-TransferButton '^关闭配对码$'
    if ($save.Current.Name -ne '开启' -or $save.Current.IsEnabled -or
        [Microsoft.Win32.Registry]::GetValue($key, 'PairingCode', '')) { throw 'Pairing was not disabled' }
    Save-TransferView 'pairing-disabled'
    Assert-PreservedTransfers $true
    Write-Output 'Verified optional pairing, masking, six digits, unchanged code, explicit removal and retained transfers.'
}

$app = Start-Process -FilePath $exe -WorkingDirectory (Split-Path $exe) -WindowStyle Hidden -PassThru
try {
    for ($i = 0; $i -lt 100; $i++) {
        $app.Refresh()
        if ($app.HasExited -or $app.MainWindowHandle -ne [IntPtr]::Zero) { break }
        Start-Sleep -Milliseconds 250
    }
    $handle = $app.MainWindowHandle
    if (!$handle.ToInt64()) { throw 'No WinUI window appeared' }
    $window = [Windows.Automation.AutomationElement]::FromHandle($handle)
    if ($window.Current.ProcessId -ne $app.Id) { throw 'Unexpected UI Automation process' }
    $window.GetCurrentPattern([Windows.Automation.WindowPattern]::Pattern).SetWindowVisualState(
        [Windows.Automation.WindowVisualState]::Maximized)
    [void](Find-TransferButton '^取消剩余 3 项')
    Save-TransferView 'queue'
    Invoke-TransferButton '^重新搜索$'
    [void](Find-TransferButton '^重新搜索$')
    Invoke-TransferButton '^按 IP 查找$'
    Invoke-TransferButton '^查找$'
    $validation = [Windows.Automation.PropertyCondition]::new(
        [Windows.Automation.AutomationElement]::NameProperty, '请输入手机的局域网 IPv4 地址，例如 192.168.1.105。')
    if (!$window.FindFirst([Windows.Automation.TreeScope]::Descendants, $validation)) {
        throw 'Invalid address closed the dialog or did not explain how to fix it'
    }
    Save-TransferView 'find-by-ip'
    Invoke-TransferButton '^取消$'
    Invoke-TransferButton '^展开，'
    [void](Find-TransferButton '^取消排队，.*B\.txt$')
    Save-TransferView 'expanded'
    Invoke-TransferButton '^取消排队，.*B\.txt$'
    [void](Find-TransferButton '^取消剩余 2 项')
    Assert-PreservedTransfers $false
    Save-TransferView 'cancel-one'
    Invoke-TransferButton '^取消剩余 2 项'
    [void](Find-TransferButton '^取消剩余 2 项$')
    Save-TransferView 'cancel-confirm'
    Invoke-TransferButton '^保留任务$'
    Assert-PreservedTransfers $false
    Invoke-TransferButton '^清理已结束$'
    [void](Find-TransferButton '^清理 1 条$')
    Save-TransferView 'clear-confirm'
    Invoke-TransferButton '^清理 1 条$'
    Assert-PreservedTransfers $true
    if ((Find-TransferButton '^清理已结束$').Current.IsEnabled) { throw 'Still offering to clear protected records' }
    Save-TransferView 'protected'
    Test-PairingSettings
    Write-Output 'Verified phone discovery controls, per-file cancellation, batch confirmation, history cleanup, queued files and pending receipt.'
} finally {
    if (!$app.HasExited) { $app.Kill() }
}
