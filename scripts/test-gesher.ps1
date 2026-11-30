<#
Runs the shipped application and a separately identified compatibility fixture on
the official Gesher 0.3.0 portable runtime. No instrumentation hook is added to
the production APK. The only shared-directory writes are generated WAV fixtures
inside a new MusicUpdaterSmoke-* directory explicitly chosen in Windows' real
folder dialog on the runtime's volume. Runtime binaries are never included in
the evidence artifact.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string] $ProductionApk,
    [Parameter(Mandatory = $true)][string] $CompatibilityApk,
    [Parameter(Mandatory = $true)][string] $EvidenceDirectory
)

# UI Automation and System.Drawing are part of Windows PowerShell's desktop CLR.
if ($PSVersionTable.PSEdition -eq 'Core') {
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $PSCommandPath `
        -ProductionApk $ProductionApk -CompatibilityApk $CompatibilityApk -EvidenceDirectory $EvidenceDirectory
    exit $LASTEXITCODE
}
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version Latest
$production = (Resolve-Path -LiteralPath $ProductionApk).Path
$compatibility = (Resolve-Path -LiteralPath $CompatibilityApk).Path
$null = New-Item -ItemType Directory -Force -Path $EvidenceDirectory
$evidence = (Resolve-Path -LiteralPath $EvidenceDirectory).Path
$scratchBase = if ($env:RUNNER_TEMP) { $env:RUNNER_TEMP } else { [IO.Path]::GetTempPath() }
$runId = [Guid]::NewGuid().ToString('N')
$scratch = Join-Path $scratchBase ("music-updater-gesher-" + $runId)
$null = New-Item -ItemType Directory -Path $scratch
$fixture = Join-Path $scratch ("MusicUpdaterSmoke-" + $runId)
# Keep this Windows folder beside GesherPortable, outside its runtime/profile.
# Gesher 0.3.0 rejected our cross-drive C: selection with a storage-root error
# while the runtime was on D:. Its ancestor validation reaches synthetic /mnt
# and treats a failed identity lookup as blocked. This run covers same-volume
# storage; it does not establish arbitrary cross-drive Windows folder support.
$null = New-Item -ItemType Directory -Force -Path $fixture
$runtime = $null
$gesherProfile = $null
$script:cliCounter = 0
$script:checks = New-Object 'System.Collections.Generic.List[string]'
$summary = [ordered]@{
    status = 'RUNNING'; runtime = 'Gesher 0.3.0 portable'; runId = $runId
    productionSha256 = (Get-FileHash -LiteralPath $production -Algorithm SHA256).Hash.ToLowerInvariant()
    compatibilitySha256 = (Get-FileHash -LiteralPath $compatibility -Algorithm SHA256).Hash.ToLowerInvariant()
    fixture = $fixture; fixtureVolume = [IO.Path]::GetPathRoot($fixture); checks = @()
    storageScope = 'Same-volume Windows folder; Gesher 0.3.0 previously rejected the cross-drive fixture before granting a tree URI.'
    limitation = 'No standard Android instrumentation runner is supported by Gesher 0.3.0.'
}
function Save-Summary {
    $summary.checks = @($script:checks.ToArray())
    $summary | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath (Join-Path $evidence 'summary.json') -Encoding UTF8
}
function Passed([string] $name) {
    $script:checks.Add($name)
    Write-Host "PASS $name"
    Save-Summary
}
function Quote-Argument([string] $value) {
    if ($value.Contains('"')) { throw 'A Windows path or CLI argument contained a quote.' }
    return '"' + $value + '"'
}
function Start-Gesher([string[]] $Arguments, [string] $Name) {
    $script:cliCounter++
    $base = Join-Path $evidence ("{0:D2}-{1}" -f $script:cliCounter, $Name)
    $all = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $runtime 'gesher-app.ps1')) + $Arguments
    $quoted = ($all | ForEach-Object { Quote-Argument $_ }) -join ' '
    $process = Start-Process -FilePath 'powershell.exe' -ArgumentList $quoted -PassThru `
        -RedirectStandardOutput ($base + '.stdout.log') -RedirectStandardError ($base + '.stderr.log')
    # Windows PowerShell must retain the native handle before an asynchronously
    # started child exits; otherwise ExitCode can remain null after WaitForExit.
    $null = $process.Handle
    return $process
}
function Invoke-Gesher([string[]] $Arguments, [string] $Name, [int] $Seconds = 180) {
    $process = Start-Gesher $Arguments $Name
    try {
        if (-not $process.WaitForExit($Seconds * 1000)) {
            try { $process.Kill() } catch { }
            throw "Gesher command timed out: $Name"
        }
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "Gesher command failed: $Name (exit $($process.ExitCode))" }
    } finally { $process.Dispose() }
}
function Read-Text([string] $Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return '' }
    $stream = $null
    $reader = $null
    try {
        # Gesher keeps its stdout/stderr log open for appending. A live reader
        # must share write/delete access with that existing handle.
        $share = [IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete
        $stream = [IO.FileStream]::new($Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, $share)
        $reader = [IO.StreamReader]::new($stream, [Text.Encoding]::UTF8, $true)
        return $reader.ReadToEnd()
    } catch [IO.FileNotFoundException] { return ''
    } catch [IO.DirectoryNotFoundException] { return ''
    } finally {
        if ($null -ne $reader) { $reader.Dispose() }
        elseif ($null -ne $stream) { $stream.Dispose() }
    }
}
function Wait-Report([string] $Stage, [int] $Seconds = 120) {
    $until = [DateTime]::UtcNow.AddSeconds($Seconds)
    $log = Join-Path $gesherProfile 'logs\com.musicupdater.app.compat.log'
    while ([DateTime]::UtcNow -lt $until) {
        $text = Read-Text $log
        foreach ($match in [regex]::Matches($text, 'MU_COMPAT (\{[^\r\n]*\})')) {
            try { $report = $match.Groups[1].Value | ConvertFrom-Json } catch { continue }
            if ($report.result -eq 'FAIL') {
                $report | ConvertTo-Json -Depth 12 | Set-Content (Join-Path $evidence 'fixture-failure.json') -Encoding UTF8
                throw "Compatibility fixture failed: $($report.error)"
            }
            if ($report.stage -eq $Stage) {
                $report | ConvertTo-Json -Depth 12 | Set-Content (Join-Path $evidence ($Stage + '.json')) -Encoding UTF8
                return $report
            }
        }
        Start-Sleep -Milliseconds 400
    }
    throw "No compatibility report '$Stage' within $Seconds seconds. See runtime logs."
}
function Wait-DurableTreeGrant([string] $TreeUri) {
    # Gesher 0.3.0 batches URI-grant persistence. Observe its committed file;
    # never inject or flush permission state on behalf of the application.
    $stateFile = Join-Path $gesherProfile 'data\system\urigrants.xml'
    $until = [DateTime]::UtcNow.AddSeconds(45)
    while ([DateTime]::UtcNow -lt $until) {
        try {
            $document = New-Object Xml.XmlDocument
            $document.XmlResolver = $null
            $document.LoadXml((Read-Text $stateFile))
            foreach ($entry in $document.SelectNodes('/uri-grants/uri-grant')) {
                if ($entry.GetAttribute('targetPkg') -eq 'com.musicupdater.app.compat' -and
                    $entry.GetAttribute('uri') -ceq $TreeUri -and
                    $entry.GetAttribute('prefix') -eq 'true' -and
                    (([int]$entry.GetAttribute('mode') -band 3) -eq 3)) {
                    Copy-Item -LiteralPath $stateFile -Destination (Join-Path $evidence 'persisted-uri-grants.xml')
                    Passed 'runtime_committed_exact_persisted_read_write_tree_grant'
                    return
                }
            }
        } catch { } # An atomic replacement or partial read is retried within the bound.
        Start-Sleep -Milliseconds 400
    }
    throw 'The runtime did not commit the exact persisted read/write tree grant within 45 seconds.'
}

Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes, System.Drawing, System.Windows.Forms
# This helper is an original, narrow wrapper around documented Win32 APIs.
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class MusicUpdaterSmokeWindow {
    [StructLayout(LayoutKind.Sequential)] public struct Rect { public int Left, Top, Right, Bottom; }
    private delegate bool WindowVisitor(IntPtr window, IntPtr state);
    [DllImport("user32.dll")] private static extern bool EnumWindows(WindowVisitor visitor, IntPtr state);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] private static extern bool IsWindowEnabled(IntPtr window);
    [DllImport("user32.dll", ExactSpelling = true)] private static extern IntPtr GetDlgItem(IntPtr dialog, int id);
    [DllImport("user32.dll", ExactSpelling = true)] private static extern int GetDlgCtrlID(IntPtr control);
    [DllImport("user32.dll", ExactSpelling = true)] private static extern IntPtr GetParent(IntPtr window);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll", ExactSpelling = true)] public static extern IntPtr GetWindow(IntPtr window, uint command);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)] private static extern int GetWindowTextW(IntPtr window, System.Text.StringBuilder text, int capacity);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)] private static extern int GetClassNameW(IntPtr window, System.Text.StringBuilder text, int capacity);
    public static IntPtr[] VisibleWindows() {
        var result = new System.Collections.Generic.List<IntPtr>();
        EnumWindows(delegate(IntPtr window, IntPtr state) { if (IsWindowVisible(window)) result.Add(window); return true; }, IntPtr.Zero);
        return result.ToArray();
    }
    public static int ProcessId(IntPtr window) { uint process; GetWindowThreadProcessId(window, out process); return (int)process; }
    public static string Title(IntPtr window) { var text = new System.Text.StringBuilder(2048); GetWindowTextW(window, text, text.Capacity); return text.ToString(); }
    public static string ClassName(IntPtr window) { var text = new System.Text.StringBuilder(256); GetClassNameW(window, text, text.Capacity); return text.ToString(); }
    public static IntPtr DialogButton(IntPtr dialog, int id) {
        if (id != 1 && id != 2) return IntPtr.Zero;
        IntPtr control = GetDlgItem(dialog, id);
        return control != IntPtr.Zero && GetParent(control) == dialog && GetDlgCtrlID(control) == id
            && ClassName(control) == "Button" ? control : IntPtr.Zero;
    }
    public static bool ButtonReady(IntPtr control) { return IsWindow(control) && IsWindowVisible(control) && IsWindowEnabled(control); }
    [DllImport("user32.dll")] public static extern bool IsWindow(IntPtr window);
    [DllImport("user32.dll")] public static extern bool GetClientRect(IntPtr window, out Rect rect);
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr window, IntPtr dc, uint flags);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr window);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool PostMessageW(IntPtr window, uint message, IntPtr w, IntPtr l);
}
'@
function Capture-Window([IntPtr] $Window, [string] $Name) {
    $rect = New-Object MusicUpdaterSmokeWindow+Rect
    if (-not [MusicUpdaterSmokeWindow]::GetClientRect($Window, [ref] $rect)) { throw 'Cannot measure the test window.' }
    $width = $rect.Right - $rect.Left
    $height = $rect.Bottom - $rect.Top
    if ($width -lt 50 -or $height -lt 50) { throw "Invalid test window size: ${width}x${height}" }
    $bitmap = New-Object Drawing.Bitmap($width, $height)
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    $dc = $graphics.GetHdc()
    try {
        # PW_RENDERFULLCONTENT includes the composited WebView2 child surface.
        if (-not [MusicUpdaterSmokeWindow]::PrintWindow($Window, $dc, 3)) { throw 'PrintWindow failed.' }
    } finally { $graphics.ReleaseHdc($dc); $graphics.Dispose() }
    try {
        $bitmap.Save((Join-Path $evidence ($Name + '.png')), [Drawing.Imaging.ImageFormat]::Png)
        $colors = New-Object 'System.Collections.Generic.HashSet[int]'
        for ($y = 0; $y -lt $height; $y += 7) {
            for ($x = 0; $x -lt $width; $x += 7) { $null = $colors.Add($bitmap.GetPixel($x, $y).ToArgb()) }
        }
        return $colors.Count
    } finally { $bitmap.Dispose() }
}
function Find-AppWindow([string] $Package, [int] $Seconds = 90) {
    $until = [DateTime]::UtcNow.AddSeconds($Seconds)
    while ([DateTime]::UtcNow -lt $until) {
        $text = Read-Text (Join-Path $gesherProfile ("logs\" + $Package + '.log'))
        $matches = [regex]::Matches($text, 'first frame drawn \(\d+ presented\), \w+, hwnd 0x([0-9a-fA-F]+)')
        for ($i = $matches.Count - 1; $i -ge 0; $i--) {
            $window = [IntPtr][Convert]::ToInt64($matches[$i].Groups[1].Value, 16)
            if ([MusicUpdaterSmokeWindow]::IsWindow($window)) { return $window }
        }
        Start-Sleep -Milliseconds 400
    }
    throw "No real app window appeared for $Package."
}
function Find-Dialog([IntPtr] $ExpectedOwner, [int] $Seconds = 40) {
    if ($ExpectedOwner -eq [IntPtr]::Zero -or -not [MusicUpdaterSmokeWindow]::IsWindow($ExpectedOwner)) {
        throw 'The expected application window is not available for picker ownership validation.'
    }
    $until = [DateTime]::UtcNow.AddSeconds($Seconds)
    $inventory = @()
    $expectedProcess = [IO.Path]::GetFullPath((Join-Path $runtime 'dalvikvm.exe'))
    while ([DateTime]::UtcNow -lt $until) {
        $inventory = @()
        # Owned modal dialogs need not be direct UIA desktop children. Enumerate
        # native HWNDs, then apply the same exact runtime identity checks.
        foreach ($handle in [MusicUpdaterSmokeWindow]::VisibleWindows()) {
            $entry = $null
            try {
                $title = [MusicUpdaterSmokeWindow]::Title($handle)
                $class = [MusicUpdaterSmokeWindow]::ClassName($handle)
                $processId = [MusicUpdaterSmokeWindow]::ProcessId($handle)
                $owner = Get-Process -Id $processId -ErrorAction Stop
                $processPath = ''
                try { $processPath = $owner.Path } catch { }
                $sameRuntimeImage = $processPath -and [string]::Equals([IO.Path]::GetFullPath($processPath), $expectedProcess, [StringComparison]::OrdinalIgnoreCase)
                $candidate = $class -eq '#32770' -or $title -eq 'Select folder'
                if (-not $candidate -and -not $sameRuntimeImage) { continue }
                $entry = [ordered]@{ handle = $handle.ToInt64(); processId = $owner.Id; processName = $owner.ProcessName; processPath = $processPath; title = $title; className = $class; sameRuntimeImage = [bool]$sameRuntimeImage }
                $inventory += $entry
                $chain = @()
                $seen = New-Object 'System.Collections.Generic.HashSet[long]'
                $null = $seen.Add($handle.ToInt64())
                $currentOwner = $handle
                $reachesApp = $false
                $completeChain = $false
                for ($depth = 0; $depth -lt 8; $depth++) {
                    $currentOwner = [MusicUpdaterSmokeWindow]::GetWindow($currentOwner, 4)
                    if ($currentOwner -eq [IntPtr]::Zero) { $completeChain = $true; break }
                    if (-not $seen.Add($currentOwner.ToInt64())) { break }
                    $chain += $currentOwner.ToInt64()
                    if ($currentOwner -eq $ExpectedOwner) { $reachesApp = $true }
                }
                $ownedByApp = $completeChain -and $reachesApp
                $entry.ownerChain = $chain
                $entry.completeOwnerChain = $completeChain
                $entry.ownedByExpectedApp = $ownedByApp
                if ($class -ne '#32770' -or $title -ne 'Select folder') { $entry.rejection = 'not_the_expected_folder_dialog'; continue }
                if (-not $completeChain) { $entry.rejection = 'cyclic_or_overlong_owner_chain'; continue }
                # A Windows broker may own the native dialog process. It is
                # accepted only when its complete owner chain reaches this
                # exact current app HWND, never merely a PID or process name.
                if (-not $sameRuntimeImage -and -not $ownedByApp) { $entry.rejection = 'unverified_dialog_owner'; continue }
                $item = [Windows.Automation.AutomationElement]::FromHandle($handle)
                $cancel = Find-Button $item 'Cancel' '2'
                $select = Find-Button $item 'Select Folder' '1'
                # The Windows common dialog's standard bottom buttons can be
                # absent from its UIA tree. Only inspect IDs on this already
                # authenticated dialog, with native parent/class/ID validation.
                $cancelNative = [MusicUpdaterSmokeWindow]::DialogButton($handle, 2)
                $selectNative = [MusicUpdaterSmokeWindow]::DialogButton($handle, 1)
                $entry.cancelFound = $null -ne $cancel -or $cancelNative -ne [IntPtr]::Zero
                $entry.selectFound = $null -ne $select -or $selectNative -ne [IntPtr]::Zero
                $entry.cancelNative = $cancelNative.ToInt64()
                $entry.selectNative = $selectNative.ToInt64()
                if ($entry.cancelFound -and $entry.selectFound) {
                    return [pscustomobject]@{ Element = $item; Handle = $handle; ExpectedOwner = $ExpectedOwner }
                }
                $entry.rejection = 'expected_dialog_controls_missing'
                $entry.buttons = @()
                foreach ($control in $item.FindAll([Windows.Automation.TreeScope]::Descendants, [Windows.Automation.Condition]::TrueCondition)) {
                    if ($control.Current.ControlType -eq [Windows.Automation.ControlType]::Button -or
                        $control.Current.ControlType -eq [Windows.Automation.ControlType]::SplitButton) {
                        $entry.buttons += @{ name = $control.Current.Name; id = $control.Current.AutomationId; type = $control.Current.ControlType.ProgrammaticName }
                    }
                }
            } catch { if ($null -ne $entry) { $entry.error = $_.Exception.Message } }
        }
        Start-Sleep -Milliseconds 400
    }
    [ordered]@{ expectedAppWindow = $ExpectedOwner.ToInt64(); windows = $inventory } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $evidence 'picker-window-inventory.json') -Encoding UTF8
    try { $null = Capture-Window $ExpectedOwner 'picker-timeout-app' } catch { }
    throw 'The real Windows folder dialog did not become available for UI Automation.'
}
function Find-Button($Root, [string] $Name, [string] $Id) {
    $type = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::Button)
    $items = $Root.FindAll([Windows.Automation.TreeScope]::Descendants, $type)
    foreach ($item in $items) {
        if ($item.Current.AutomationId -eq $Id -or $item.Current.Name -eq $Name) { return $item }
    }
    return $null
}
function Find-ButtonByNamePrefix($Root, [string] $Prefix) {
    $type = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::Button)
    foreach ($item in $Root.FindAll([Windows.Automation.TreeScope]::Descendants, $type)) {
        if ($item.Current.Name.Trim().StartsWith($Prefix, [StringComparison]::Ordinal)) { return $item }
    }
    return $null
}
function Invoke-Button($Button) {
    if ($null -eq $Button) { throw 'Expected button was absent from the owned test window.' }
    $pattern = $Button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern)
    $pattern.Invoke()
}
function Invoke-DialogButton($Dialog, [int] $Id) {
    if ($Id -ne 1 -and $Id -ne 2) { throw 'Only the owned folder dialog standard buttons are allowed.' }
    $window = [IntPtr]$Dialog.Handle
    if (-not [MusicUpdaterSmokeWindow]::IsWindow($window) -or
        -not [MusicUpdaterSmokeWindow]::IsWindow($Dialog.ExpectedOwner) -or
        [MusicUpdaterSmokeWindow]::ClassName($window) -ne '#32770' -or
        [MusicUpdaterSmokeWindow]::Title($window) -ne 'Select folder') {
        throw 'The authenticated folder dialog is no longer available.'
    }
    # Recheck identity at the point of input, not only when finding the dialog.
    $process = Get-Process -Id ([MusicUpdaterSmokeWindow]::ProcessId($window)) -ErrorAction Stop
    $expectedProcess = [IO.Path]::GetFullPath((Join-Path $runtime 'dalvikvm.exe'))
    $processPath = ''
    try { $processPath = $process.Path } catch { }
    $sameRuntime = $processPath -and [string]::Equals([IO.Path]::GetFullPath($processPath), $expectedProcess, [StringComparison]::OrdinalIgnoreCase)
    $seen = New-Object 'System.Collections.Generic.HashSet[long]'
    $null = $seen.Add($window.ToInt64())
    $current = $window; $complete = $false; $owned = $false
    for ($depth = 0; $depth -lt 8; $depth++) {
        $current = [MusicUpdaterSmokeWindow]::GetWindow($current, 4)
        if ($current -eq [IntPtr]::Zero) { $complete = $true; break }
        if (-not $seen.Add($current.ToInt64())) { break }
        if ($current -eq $Dialog.ExpectedOwner) { $owned = $true }
    }
    if (-not $complete -or (-not $sameRuntime -and -not $owned)) { throw 'The folder dialog ownership changed before input.' }
    $name = if ($Id -eq 2) { 'Cancel' } else { 'Select Folder' }
    $button = Find-Button $Dialog.Element $name ([string]$Id)
    if ($null -ne $button) { Invoke-Button $button; return }
    $control = [MusicUpdaterSmokeWindow]::DialogButton($window, $Id)
    if ($control -eq [IntPtr]::Zero -or -not [MusicUpdaterSmokeWindow]::ButtonReady($control)) {
        throw "The owned dialog button ID$Id is unavailable or disabled."
    }
    $null = [MusicUpdaterSmokeWindow]::SetForegroundWindow($window)
    if (-not [MusicUpdaterSmokeWindow]::PostMessageW($control, 0x00F5, [IntPtr]::Zero, [IntPtr]::Zero)) {
        throw "The owned dialog button ID$Id did not accept BM_CLICK."
    }
    Write-Host "Invoked validated native folder-dialog button ID$Id."
}
function Select-FixtureFolder($Dialog) {
    $window = [IntPtr]$Dialog.Handle
    $null = [MusicUpdaterSmokeWindow]::SetForegroundWindow($window)
    # The common-dialog root need not be a focusable UIA element. Keyboard
    # input is allowed only after native foreground ownership is verified.
    Start-Sleep -Milliseconds 300
    if ([MusicUpdaterSmokeWindow]::GetForegroundWindow() -ne $window) {
        throw 'The owned folder dialog could not receive keyboard focus; refusing to type into another window.'
    }
    # The address bar is a real Windows folder-dialog control. The path belongs
    # exclusively to this run and contains no SendKeys metacharacters.
    if ($fixture -match '[+^%~(){}\[\]]') { throw 'Fixture path contains unsupported keyboard metacharacters.' }
    [Windows.Forms.SendKeys]::SendWait('%d')
    [Windows.Forms.SendKeys]::SendWait($fixture)
    [Windows.Forms.SendKeys]::SendWait('{ENTER}')
    Start-Sleep -Milliseconds 900
    $null = Capture-Window $window 'windows-folder-selected'
    Invoke-DialogButton $Dialog 1
}

try {
    $zip = Join-Path $scratch 'gesher-0.3.0-portable.zip'
    Invoke-WebRequest -UseBasicParsing -Uri 'https://github.com/gesher-runtime/gesher/releases/download/v0.3.0/gesher-0.3.0-portable.zip' -OutFile $zip
    $expected = '47618291fcd4959a993f256bfe90ded431388e723b4e42a95b4db41872e3a5db'
    $actual = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $expected -or (Get-Item -LiteralPath $zip).Length -ne 144953196) { throw 'Gesher portable download identity did not match the pinned release.' }
    $summary.runtimeSha256 = $actual
    Passed 'official_runtime_archive_hash_and_size'
    Expand-Archive -LiteralPath $zip -DestinationPath $scratch
    $portable = Join-Path $scratch 'GesherPortable'
    $runtime = Join-Path $portable 'App'
    $gesherProfile = Join-Path $portable 'Data'
    $summary.runtimeVolume = [IO.Path]::GetPathRoot($runtime)
    if ($summary.fixtureVolume -ine $summary.runtimeVolume) { throw 'The Windows fixture and portable runtime must use the same volume.' }
    if (-not (Test-Path -LiteralPath (Join-Path $runtime 'gesher-app.ps1'))) { throw 'Portable runtime entrypoint is missing.' }
    $env:GESHER_PROFILE = $gesherProfile
    $env:GESHER_SHORTCUTS = '0'
    $env:GESHER_LOCALES = 'en-US'
    $env:GESHER_DISPLAY = '800x600'
    # APKs and runtime share a drive because ART classpaths use a colon separator.
    $productionLocal = Join-Path $scratch 'production.apk'
    $compatibilityLocal = Join-Path $scratch 'compatibility.apk'
    Copy-Item -LiteralPath $production -Destination $productionLocal
    Copy-Item -LiteralPath $compatibility -Destination $compatibilityLocal
    Invoke-Gesher @('install', $productionLocal) 'production-install'
    Invoke-Gesher @('launch', 'com.musicupdater.app', '--window', '--detach') 'production-launch'
    $productionWindow = Find-AppWindow 'com.musicupdater.app'
    $settingsName = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $settingsButton = $null
    $uiDeadline = [DateTime]::UtcNow.AddSeconds(45)
    while ($null -eq $settingsButton -and [DateTime]::UtcNow -lt $uiDeadline) {
        try {
            $productionElement = [Windows.Automation.AutomationElement]::FromHandle($productionWindow)
            $settingsButton = Find-Button $productionElement $settingsName '__no_matching_id__'
        } catch { }
        if ($null -eq $settingsButton) { Start-Sleep -Milliseconds 400 }
    }
    if ($null -eq $settingsButton) { throw 'The production WebView did not expose its Settings button within 45 seconds.' }
    $colors = Capture-Window $productionWindow 'production-home'
    if ($colors -lt 12) { throw 'Production window capture is blank or contains no rendered UI.' }
    Passed 'production_apk_launches_and_draws_real_windows_window'
    Invoke-Button $settingsButton
    Start-Sleep -Seconds 1
    $null = Capture-Window $productionWindow 'production-settings'
    Passed 'production_webview_accepts_settings_navigation'
    $windowsFolderName = -join ([char[]](0x5d1, 0x5d7, 0x5d9, 0x5e8, 0x5ea, 0x20, 0x5ea, 0x5d9, 0x5e7, 0x5d9, 0x5d9, 0x5d4, 0x20, 0x5d1, 0x5be, 0x57, 0x69, 0x6e, 0x64, 0x6f, 0x77, 0x73))
    $windowsFolderButton = $null
    $platformDeadline = [DateTime]::UtcNow.AddSeconds(30)
    while ($null -eq $windowsFolderButton -and [DateTime]::UtcNow -lt $platformDeadline) {
        $productionElement = [Windows.Automation.AutomationElement]::FromHandle($productionWindow)
        $windowsFolderButton = Find-ButtonByNamePrefix $productionElement $windowsFolderName
        if ($null -eq $windowsFolderButton) { Start-Sleep -Milliseconds 400 }
    }
    if ($null -eq $windowsFolderButton) { throw 'The production WebView did not receive the Gesher platform snapshot.' }
    $summary.productionWindowsFolderLabel = $windowsFolderButton.Current.Name
    $scrollItem = $null
    if ($windowsFolderButton.TryGetCurrentPattern([Windows.Automation.ScrollItemPattern]::Pattern, [ref] $scrollItem)) {
        $scrollItem.ScrollIntoView()
        Start-Sleep -Milliseconds 400
    }
    $null = Capture-Window $productionWindow 'production-windows-storage'
    Passed 'production_webview_receives_gesher_platform_snapshot'
    Invoke-Button $windowsFolderButton
    $null = Capture-Window $productionWindow 'production-picker-invoked'
    $productionDialog = Find-Dialog $productionWindow
    $null = Capture-Window ([IntPtr]$productionDialog.Handle) 'production-windows-folder-dialog'
    Invoke-DialogButton $productionDialog 2
    $cancelDeadline = [DateTime]::UtcNow.AddSeconds(10)
    while ([MusicUpdaterSmokeWindow]::IsWindow($productionDialog.Handle) -and [DateTime]::UtcNow -lt $cancelDeadline) { Start-Sleep -Milliseconds 100 }
    if ([MusicUpdaterSmokeWindow]::IsWindow($productionDialog.Handle)) { throw 'The production folder dialog did not close after Cancel.' }
    Passed 'production_folder_button_opens_real_windows_dialog'
    $null = [MusicUpdaterSmokeWindow]::PostMessageW($productionWindow, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)
    Invoke-Gesher @('shutdown') 'production-shutdown' 60

    Invoke-Gesher @('install', $compatibilityLocal) 'fixture-install'
    $firstLaunch = Start-Gesher @('launch', 'com.musicupdater.app.compat', '--activity', 'com.musicupdater.app.CompatibilityActivity', '--window', '--detach') 'fixture-stage1-launch'
    $null = Wait-Report 'awaiting_cancel'
    $fixtureWindow = Find-AppWindow 'com.musicupdater.app.compat'
    $dialog = Find-Dialog $fixtureWindow
    $null = Capture-Window ([IntPtr]$dialog.Handle) 'windows-folder-cancel'
    Invoke-DialogButton $dialog 2
    $null = Wait-Report 'awaiting_selection'
    Passed 'real_windows_folder_dialog_cancel_preserves_destination'
    $dialog = Find-Dialog $fixtureWindow
    Select-FixtureFolder $dialog
    $stage1 = Wait-Report 'stage1_pass'
    if ($stage1.manualUpdate.status -ne 'PASS' -or
        $stage1.manualUpdate.catalogRequests -ne 2 -or
        $stage1.manualUpdate.audioRequests -ne 1 -or
        $stage1.manualUpdate.audioBytesWritten -ne $stage1.manualUpdate.expectedAudioBytes -or
        -not $stage1.manualUpdate.verifiedReadback -or
        -not $stage1.manualUpdate.secondRunAvoidsDuplicate -or
        -not $stage1.manualUpdate.hostnameVerificationRetained -or
        -not $stage1.manualUpdate.interruptedStagingRecovered -or
        -not $stage1.manualUpdate.unrelatedCacheFileRetained -or
        $stage1.manualUpdate.lastAttempt -le 0 -or $stage1.manualUpdate.lastSync -le 0) {
        throw 'The real Scheduler/manual-service/TLS/download/save verification did not pass.'
    }
    $summary.stage1 = $stage1
    $fixtureWindow = Find-AppWindow 'com.musicupdater.app.compat'
    $null = Capture-Window $fixtureWindow 'fixture-stage1'
    Passed 'native_windows_tree_grant_save_collision_index_and_copy_cancel'
    Passed 'actual_manual_scheduler_tls_progress_saved_wav_and_duplicate_prevention'
    Wait-DurableTreeGrant $stage1.treeUri
    Invoke-Gesher @('shutdown') 'fixture-between-stages-shutdown' 60
    $firstLaunch.Dispose()

    $secondLaunch = Start-Gesher @('launch', 'com.musicupdater.app.compat', '--activity', 'com.musicupdater.app.CompatibilityActivity', '--ez', 'verify', 'true', '--window', '--detach') 'fixture-stage2-launch'
    $stage2 = Wait-Report 'stage2_pass'
    if ($stage2.checks -notcontains 'manual_update_timestamp_survives_runtime_restart' -or
        $stage2.manualUpdate.lastSync -ne $stage1.manualUpdate.lastSync) {
        throw 'The completed manual-update timestamp did not survive runtime restart.'
    }
    $summary.stage2 = $stage2
    $fixtureWindow = Find-AppWindow 'com.musicupdater.app.compat'
    $null = Capture-Window $fixtureWindow 'fixture-stage2'
    Passed 'persisted_tree_files_hashes_settings_and_database_after_runtime_restart'
    $secondLaunch.Dispose()
    if (@(Get-ChildItem -LiteralPath $fixture -Recurse -File).Count -ne 0) { throw 'Generated fixture files were not completely cleaned up.' }
    Passed 'only_generated_fixture_files_removed_after_verification'
    Invoke-Gesher @('status') 'final-runtime-status' 30
    $summary.status = 'PASS'
} catch {
    $summary.status = 'FAIL'
    $summary.error = $_.Exception.Message
    $_ | Out-String | Set-Content -LiteralPath (Join-Path $evidence 'failure.txt') -Encoding UTF8
    Write-Error -ErrorRecord $_ -ErrorAction Continue
} finally {
    if ($runtime -and (Test-Path -LiteralPath (Join-Path $runtime 'gesher-app.ps1'))) {
        try { Invoke-Gesher @('shutdown') 'cleanup-shutdown' 60 } catch { Write-Warning $_ }
    }
    if ($gesherProfile -and (Test-Path -LiteralPath (Join-Path $gesherProfile 'logs'))) {
        Copy-Item -LiteralPath (Join-Path $gesherProfile 'logs') -Destination (Join-Path $evidence 'runtime-logs') -Recurse -Force
    }
    if ((Test-Path -LiteralPath $fixture) -and @(Get-ChildItem -LiteralPath $fixture -Force).Count -eq 0) {
        Remove-Item -LiteralPath $fixture
    }
    Save-Summary
}
if ($summary.status -ne 'PASS') { exit 1 }
Write-Host 'PASS Gesher production launch and real Windows folder compatibility smoke'
