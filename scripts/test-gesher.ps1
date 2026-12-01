<#
Runs the shipped application and a separately identified compatibility fixture on
the official Gesher 0.3.5 portable runtime. No instrumentation hook is added to
the production APK. The only shared-directory writes are generated WAV fixtures
inside a new MusicUpdaterSmoke-* directory explicitly chosen in Windows' real
folder dialog on the runtime's volume. Runtime binaries are never included in
the evidence artifact.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string] $ProductionApk,
    [Parameter(Mandatory = $true)][string] $CompatibilityApk,
    [Parameter(Mandatory = $true)][string] $EvidenceDirectory,
    [Parameter(Mandatory = $true)][string] $ProductionVerification
)

# UI Automation and System.Drawing are part of Windows PowerShell's desktop CLR.
if ($PSVersionTable.PSEdition -eq 'Core') {
    $forward = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath,
        '-ProductionApk', $ProductionApk, '-CompatibilityApk', $CompatibilityApk, '-EvidenceDirectory', $EvidenceDirectory)
    if ($ProductionVerification) { $forward += @('-ProductionVerification', $ProductionVerification) }
    & powershell.exe @forward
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
$originalWebViewArgs = $env:GESHER_WEBVIEW_ARGS
$script:inspectionPort = 0
$script:cliCounter = 0
$script:checks = New-Object 'System.Collections.Generic.List[string]'
$summary = [ordered]@{
    status = 'RUNNING'; runtime = 'Gesher 0.3.5 portable'; runId = $runId
    productionSha256 = (Get-FileHash -LiteralPath $production -Algorithm SHA256).Hash.ToLowerInvariant()
    productionMode = 'unclassified-local'; productionSize = (Get-Item -LiteralPath $production).Length
    compatibilitySha256 = (Get-FileHash -LiteralPath $compatibility -Algorithm SHA256).Hash.ToLowerInvariant()
    fixture = $fixture; fixtureVolume = [IO.Path]::GetPathRoot($fixture); checks = @()
    storageScope = 'Same-volume Windows folder; Gesher 0.3.0 previously rejected the cross-drive fixture before granting a tree URI.'
    signaturePolicyScope = 'Pinned Gesher 0.3.5 verifies APK integrity and update signer continuity. Both clean installation and upgrade from the previous permanent-signed release are exercised without changing runtime verification policy.'
    limitation = 'No standard Android instrumentation runner is supported by Gesher 0.3.5.'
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
function Read-ProductionDom([string] $Expression) {
    # The official runtime passes GESHER_WEBVIEW_ARGS to WebView2. This
    # temporary loopback endpoint reads the real shipped page; UI Automation
    # still performs every navigation, focus and keyboard interaction.
    if ($script:inspectionPort -le 0) { throw 'The owned WebView inspection endpoint is not configured.' }
    # Windows PowerShell emits a JSON array as one pipeline object. Assign it
    # directly so the following variable pipeline enumerates its page entries.
    $targets = Invoke-RestMethod -UseBasicParsing -Uri "http://127.0.0.1:$($script:inspectionPort)/json/list" -TimeoutSec 5
    $owned = @($targets | Where-Object { $_.type -eq 'page' -and $_.url -eq 'https://music-updater.local/index.html' })
    if ($owned.Count -ne 1) { throw 'Expected exactly one owned production WebView for DOM inspection.' }
    $address = [Uri]$owned[0].webSocketDebuggerUrl
    if ($address.Scheme -ne 'ws' -or $address.Host -ne '127.0.0.1' -or $address.Port -ne $script:inspectionPort) {
        throw 'The production inspection connection did not stay on its owned loopback port.'
    }
    $cancel = [Threading.CancellationTokenSource]::new()
    $cancel.CancelAfter(12000)
    $socket = [Net.WebSockets.ClientWebSocket]::new()
    try {
        $null = $socket.ConnectAsync($address, $cancel.Token).GetAwaiter().GetResult()
        $request = @{ id = 1; method = 'Runtime.evaluate'; params = @{ expression = $Expression; returnByValue = $true; awaitPromise = $true } } |
            ConvertTo-Json -Compress -Depth 8
        $bytes = [Text.Encoding]::UTF8.GetBytes($request)
        $null = $socket.SendAsync([ArraySegment[byte]]::new($bytes), [Net.WebSockets.WebSocketMessageType]::Text, $true, $cancel.Token).GetAwaiter().GetResult()
        $buffer = New-Object byte[] 16384
        while (-not $cancel.IsCancellationRequested) {
            $message = [IO.MemoryStream]::new()
            try {
                do {
                    $received = $socket.ReceiveAsync([ArraySegment[byte]]::new($buffer), $cancel.Token).GetAwaiter().GetResult()
                    if ($received.MessageType -eq [Net.WebSockets.WebSocketMessageType]::Close) { throw 'The production inspection socket closed before its response.' }
                    $message.Write($buffer, 0, $received.Count)
                    if ($message.Length -gt 1048576) { throw 'The bounded production DOM response was unexpectedly large.' }
                } while (-not $received.EndOfMessage)
                $reply = [Text.Encoding]::UTF8.GetString($message.ToArray()) | ConvertFrom-Json
            } finally { $message.Dispose() }
            if (-not $reply.PSObject.Properties['id'] -or $reply.id -ne 1) { continue }
            if ($reply.PSObject.Properties['error'] -or $reply.result.PSObject.Properties['exceptionDetails']) {
                throw 'The actual production WebView rejected its read-only appearance inspection.'
            }
            if (-not $reply.result.result.PSObject.Properties['value']) { throw 'The production DOM inspection returned no value.' }
            return $reply.result.result.value
        }
        throw 'The production DOM inspection timed out.'
    } finally { $socket.Dispose(); $cancel.Dispose() }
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
    [StructLayout(LayoutKind.Sequential)] private struct Point { public int X, Y; }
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
    [DllImport("user32.dll")] private static extern bool GetWindowRect(IntPtr window, out Rect rect);
    [DllImport("user32.dll")] private static extern bool ClientToScreen(IntPtr window, ref Point point);
    [DllImport("user32.dll")] private static extern bool SetWindowPos(IntPtr window, IntPtr after, int x, int y, int width, int height, uint flags);
    public static Rect ClientScreenBounds(IntPtr window) {
        Rect rect; Point origin = new Point();
        if (!GetClientRect(window, out rect) || !ClientToScreen(window, ref origin)) throw new InvalidOperationException("Cannot locate the owned client area.");
        rect.Left += origin.X; rect.Right += origin.X; rect.Top += origin.Y; rect.Bottom += origin.Y;
        return rect;
    }
    public static bool ResizeClient(IntPtr window, int width, int height) {
        Rect outer, client;
        if (!GetWindowRect(window, out outer) || !GetClientRect(window, out client)) return false;
        return SetWindowPos(window, IntPtr.Zero, 0, 0,
            width + outer.Right - outer.Left - client.Right + client.Left,
            height + outer.Bottom - outer.Top - client.Bottom + client.Top,
            0x0002 | 0x0004 | 0x0010); // SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE
    }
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
    $pattern = $null
    if ($Button.TryGetCurrentPattern([Windows.Automation.InvokePattern]::Pattern, [ref] $pattern)) {
        $pattern.Invoke()
        return
    }
    # Chromium exposes real aria-pressed buttons through TogglePattern. The
    # selected Search mode and activity chips therefore have no InvokePattern.
    # Exercise their advertised action without bypassing the actual UI.
    $pattern = $null
    if ($Button.Current.ControlType -eq [Windows.Automation.ControlType]::Button -and
        $Button.Current.IsKeyboardFocusable -and
        $Button.TryGetCurrentPattern([Windows.Automation.TogglePattern]::Pattern, [ref] $pattern)) {
        $pattern.Toggle()
        return
    }
    throw "The owned button exposes neither an invokable action nor a keyboard-focusable toggle: $($Button.Current.Name)"
}
function Wait-ProductionNavigation([IntPtr] $Window, [int] $ExpectedProcess, [int] $Width, [int] $Height) {
    $labels = @(
        (-join ([char[]](0x05e8, 0x05d0, 0x05e9, 0x05d9))),
        (-join ([char[]](0x05d7, 0x05d9, 0x05e4, 0x05d5, 0x05e9))),
        (-join ([char[]](0x05e1, 0x05e4, 0x05e8, 0x05d9, 0x05d9, 0x05d4))),
        (-join ([char[]](0x05d9, 0x05d5, 0x05de, 0x05df))),
        (-join ([char[]](0x05de, 0x05e7, 0x05d5, 0x05e8, 0x05d5, 0x05ea))),
        (-join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea)))
    )
    $until = [DateTime]::UtcNow.AddSeconds(25)
    $stable = 0
    $lastIssue = 'The resized WebView has not exposed its navigation.'
    while ([DateTime]::UtcNow -lt $until) {
        try {
            if (-not [MusicUpdaterSmokeWindow]::IsWindow($Window) -or
                [MusicUpdaterSmokeWindow]::ProcessId($Window) -ne $ExpectedProcess -or
                [MusicUpdaterSmokeWindow]::VisibleWindows() -notcontains $Window) {
                throw 'The expected owned top-level production window is not visible.'
            }
            $client = [MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
            if ($client.Right - $client.Left -ne $Width -or $client.Bottom - $client.Top -ne $Height) {
                throw 'The requested production client size is not stable.'
            }
            # Reacquire UIA nodes on every poll. A configuration transition can
            # replace the WebView tree; a fixed delay admitted a blank surface
            # in run 46412242666 immediately after its ActivityRelaunchItem.
            $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
            $navigation = @()
            foreach ($label in $labels) {
                $button = Find-Button $root $label '__no_matching_id__'
                if ($null -eq $button -or $button.Current.IsOffscreen) {
                    throw 'One of the six real navigation controls is not visible yet.'
                }
                $bounds = $button.Current.BoundingRectangle
                if ($bounds.Width -lt 43 -or $bounds.Height -lt 43 -or
                    $bounds.Left -lt $client.Left - 1 -or $bounds.Right -gt $client.Right + 1 -or
                    $bounds.Top -lt $client.Top - 1 -or $bounds.Bottom -gt $client.Bottom + 1 -or
                    -not $button.Current.IsKeyboardFocusable) {
                    throw 'A production navigation control is clipped, too small, or not keyboard-focusable.'
                }
                $navigation += Describe-MenuElement $button
            }
            $stable++
            if ($stable -ge 2) {
                [ordered]@{ window = $Window.ToInt64(); process = $ExpectedProcess; clientWidth = $Width; clientHeight = $Height; navigation = $navigation } |
                    ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $evidence "production-resize-$Width.json") -Encoding UTF8
                Passed "production_resize_${Width}px_owned_window_and_six_visible_navigation_targets_ready"
                return
            }
        } catch {
            $stable = 0
            $lastIssue = $_.Exception.Message
        }
        Start-Sleep -Milliseconds 200
    }
    throw "The production UI did not become ready after resize to ${Width}x${Height}: $lastIssue"
}
function Find-SelectTrigger([IntPtr] $Window) {
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    $condition = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::ComboBox)
    $label = -join ([char[]](0x05ea, 0x05e6, 0x05d5, 0x05d2, 0x05d4))
    foreach ($element in $root.FindAll([Windows.Automation.TreeScope]::Descendants, $condition)) {
        if ($element.Current.AutomationId -eq 'theme-trigger' -or $element.Current.Name.StartsWith($label, [StringComparison]::Ordinal)) {
            return $element
        }
    }
    return $null
}
function Wait-SelectTrigger([IntPtr] $Window) {
    $until = [DateTime]::UtcNow.AddSeconds(12)
    while ([DateTime]::UtcNow -lt $until) {
        $element = Find-SelectTrigger $Window
        if ($null -ne $element) { return $element }
        Start-Sleep -Milliseconds 200
    }
    throw 'The actual production UI did not expose the theme combobox.'
}
function Read-AriaProperty($Element, [int] $Id) {
    # Documented native UIA IDs: AriaRole=30101, AriaProperties=30102.
    # Legacy managed UIAutomation may omit these string identifiers; in that
    # case the required ControlType/ExpandCollapse/SelectionItem mappings below
    # still verify the real browser accessibility semantics.
    # https://learn.microsoft.com/windows/win32/winauto/uiauto-automation-element-propids
    $property = [Windows.Automation.AutomationProperty]::LookupById($Id)
    if ($null -eq $property) { return '' }
    $value = $Element.GetCurrentPropertyValue($property, $true)
    if ($value -eq [Windows.Automation.AutomationElement]::NotSupported) { return '' }
    return [string]$value
}
function Describe-MenuElement($Element) {
    $bounds = $Element.Current.BoundingRectangle
    return [ordered]@{
        id = $Element.Current.AutomationId; name = $Element.Current.Name
        type = $Element.Current.ControlType.ProgrammaticName
        ariaRole = Read-AriaProperty $Element 30101
        ariaProperties = Read-AriaProperty $Element 30102
        offscreen = $Element.Current.IsOffscreen
        bounds = @{ left = $bounds.Left; top = $bounds.Top; right = $bounds.Right; bottom = $bounds.Bottom; width = $bounds.Width; height = $bounds.Height }
    }
}
function Get-SelectMenu([IntPtr] $Window) {
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    $condition = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::List)
    $label = -join ([char[]](0x05ea, 0x05e6, 0x05d5, 0x05d2, 0x05d4))
    foreach ($element in $root.FindAll([Windows.Automation.TreeScope]::Descendants, $condition)) {
        if (($element.Current.AutomationId -eq 'theme-menu' -or $element.Current.Name -eq $label) -and -not $element.Current.IsOffscreen) {
            return $element
        }
    }
    return $null
}
function Focus-Select([IntPtr] $Window, $Trigger) {
    $scroll = $null
    if ($Trigger.TryGetCurrentPattern([Windows.Automation.ScrollItemPattern]::Pattern, [ref] $scroll)) { $scroll.ScrollIntoView() }
    $null = [MusicUpdaterSmokeWindow]::SetForegroundWindow($Window)
    $Trigger.SetFocus()
    Start-Sleep -Milliseconds 150
    if ([MusicUpdaterSmokeWindow]::GetForegroundWindow() -ne $Window) {
        throw 'The owned production window is not foreground; refusing to send menu keys elsewhere.'
    }
}
function Send-SelectKeys([IntPtr] $Window, [string] $Keys) {
    if ([MusicUpdaterSmokeWindow]::GetForegroundWindow() -ne $Window) {
        throw 'Production window lost foreground ownership before keyboard input.'
    }
    [Windows.Forms.SendKeys]::SendWait($Keys)
    Start-Sleep -Milliseconds 180
}
function Open-SelectMenu([IntPtr] $Window) {
    $trigger = Wait-SelectTrigger $Window
    Focus-Select $Window $trigger
    $expand = $trigger.GetCurrentPattern([Windows.Automation.ExpandCollapsePattern]::Pattern)
    if ($expand.Current.ExpandCollapseState -ne [Windows.Automation.ExpandCollapseState]::Expanded) { $expand.Expand() }
    $until = [DateTime]::UtcNow.AddSeconds(5)
    while ([DateTime]::UtcNow -lt $until) {
        $menu = Get-SelectMenu $Window
        if ($null -ne $menu) { return $trigger }
        Start-Sleep -Milliseconds 150
    }
    throw 'The theme combobox did not open a real in-page listbox.'
}
function Assert-SelectClosed([IntPtr] $Window, [string] $Label) {
    $until = [DateTime]::UtcNow.AddSeconds(5)
    while ([DateTime]::UtcNow -lt $until) {
        $trigger = Wait-SelectTrigger $Window
        $expand = $trigger.GetCurrentPattern([Windows.Automation.ExpandCollapsePattern]::Pattern)
        if ($expand.Current.ExpandCollapseState -eq [Windows.Automation.ExpandCollapseState]::Collapsed -and
            $trigger.Current.Name.Contains($Label) -and $null -eq (Get-SelectMenu $Window)) { return }
        Start-Sleep -Milliseconds 150
    }
    throw 'Keyboard selection or Escape did not retain the expected value and close the theme menu.'
}
function Open-SettingsSubpage([IntPtr] $Window, [string] $Page) {
    if ($Page -notin @('appearance','quotas','filter','dates','storage')) { throw "Unknown settings page $Page" }
    $until = [DateTime]::UtcNow.AddSeconds(10)
    do {
        $state = Read-ProductionDom "(()=>{const p=document.querySelector('[data-settings-page=$Page]'),b=document.querySelector('[data-settings-open=$Page]');return {visible:!!p&&p.getClientRects().length>0,menu:b&&b.getClientRects().length>0,back:document.getElementById('settings-back').getClientRects().length>0,label:b.querySelector('strong').textContent};})()"
        if ($state.visible) { return }
        $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
        if ($state.menu) {
            $button = Find-ButtonByNamePrefix $root $state.label
            if ($null -ne $button) { Invoke-Button $button }
        } elseif ($state.back) {
            Invoke-Button (Show-ProductionControl $Window 'settings-back')
        }
        Start-Sleep -Milliseconds 200
    } while ([DateTime]::UtcNow -lt $until)
    throw "The installed app did not open its $Page settings."
}
function Open-ProductionSettings([IntPtr] $Window) {
    $label = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $until = [DateTime]::UtcNow.AddSeconds(45)
    while ([DateTime]::UtcNow -lt $until) {
        $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
        $button = Find-Button $root $label '__no_matching_id__'
        if ($null -ne $button) {
            Invoke-Button $button
            Open-SettingsSubpage $Window appearance
            $null = Wait-SelectTrigger $Window
            return
        }
        Start-Sleep -Milliseconds 250
    }
    throw 'The production app did not expose Settings for the upgrade check.'
}
function Assert-InstalledProduction([string] $ExpectedHash) {
    $installedRoot = Join-Path $gesherProfile 'data\app'
    $packages = @(Get-ChildItem -LiteralPath $installedRoot -Directory | Where-Object { $_.Name -cmatch '^com\.musicupdater\.app-[0-9]+$' })
    if ($packages.Count -ne 1) { throw 'Expected exactly one installed production package.' }
    $apk = Join-Path $packages[0].FullName 'base.apk'
    if ((Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant() -cne $ExpectedHash) {
        throw 'Gesher installed different APK bytes than the verified production release.'
    }
}
function Test-ProductionUpgrade($Verified, [string] $CurrentApk) {
    if (-not $Verified.PSObject.Properties['previousRelease']) {
        throw 'The production verification report must identify the verified previous release for the upgrade check.'
    }
    $previous = $Verified.previousRelease
    if ($previous.packageName -cne 'com.musicupdater.app' -or
        $previous.signerCertificateSha256 -cne $Verified.signerCertificateSha256 -or
        $previous.debuggable -ne $false -or $previous.versionCode -ge $Verified.versionCode) {
        throw 'The previous release must have the same permanent signer, package, and a lower versionCode.'
    }
    $checkout = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
    $previousApk = [IO.Path]::GetFullPath((Join-Path $checkout $previous.apkPath))
    if (-not $previousApk.StartsWith($checkout.TrimEnd('\') + '\', [StringComparison]::OrdinalIgnoreCase) -or
        (Get-FileHash -LiteralPath $previousApk -Algorithm SHA256).Hash.ToLowerInvariant() -cne $previous.apkSha256) {
        throw 'The previous committed APK does not match its verified path and hash.'
    }
    $previousLocal = Join-Path $scratch 'previous-production.apk'
    Copy-Item -LiteralPath $previousApk -Destination $previousLocal
    $primaryProfile = $gesherProfile
    # Use a second disposable profile. The clean-install smoke profile and all
    # actual user profiles remain untouched; no package data is injected.
    $gesherProfile = Join-Path $scratch 'UpgradeProfile'
    $null = New-Item -ItemType Directory -Path $gesherProfile
    $env:GESHER_PROFILE = $gesherProfile
    $light = -join ([char[]](0x05d1, 0x05d4, 0x05d9, 0x05e8, 0x05d4))
    try {
        Invoke-Gesher @('install', $previousLocal) 'upgrade-previous-install'
        Assert-InstalledProduction $previous.apkSha256
        Invoke-Gesher @('launch', 'com.musicupdater.app', '--window', '--detach') 'upgrade-previous-launch'
        $window = Find-AppWindow 'com.musicupdater.app'
        Open-ProductionSettings $window
        $null = Open-SelectMenu $window
        Send-SelectKeys $window '{END}{ENTER}'
        Assert-SelectClosed $window $light
        # 1.0.14 commits the selected theme automatically. Wait for the actual
        # persisted preference before shutting down the previous release.
        # Observe the real app's durable settings. Do not create a fixture file
        # inside its private storage or grant any new runtime capability.
        $settingsFile = $null
        $until = [DateTime]::UtcNow.AddSeconds(15)
        while ($null -eq $settingsFile -and [DateTime]::UtcNow -lt $until) {
            foreach ($candidate in (Get-ChildItem -LiteralPath (Join-Path $gesherProfile 'data') -Filter 'settings.xml' -Recurse -File)) {
                if ($candidate.FullName -notmatch '[\\/]com\.musicupdater\.app[\\/]shared_prefs[\\/]settings\.xml$') { continue }
                try {
                    $document = New-Object Xml.XmlDocument
                    $document.XmlResolver = $null
                    $document.LoadXml((Read-Text $candidate.FullName))
                    $json = $document.SelectSingleNode('/map/string[@name="json"]')
                    if ($null -ne $json -and ($json.InnerText | ConvertFrom-Json).theme -ceq 'light') { $settingsFile = $candidate; break }
                } catch { }
            }
            if ($null -eq $settingsFile) { Start-Sleep -Milliseconds 200 }
        }
        if ($null -eq $settingsFile) { throw 'The previous release did not persist the UI-selected light theme.' }
        Invoke-Gesher @('shutdown') 'upgrade-previous-shutdown' 60
        $packageData = $settingsFile.Directory.Parent.FullName
        $before = @()
        foreach ($name in @('shared_prefs', 'databases')) {
            $directory = Join-Path $packageData $name
            if (Test-Path -LiteralPath $directory) {
                foreach ($file in (Get-ChildItem -LiteralPath $directory -Recurse -File)) {
                    $before += [ordered]@{ path = $file.FullName; relative = $file.FullName.Substring($packageData.Length + 1); sha256 = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
                }
            }
        }
        if ($before.Count -eq 0) { throw 'The previous release produced no durable settings to check.' }
        Invoke-Gesher @('install', $CurrentApk) 'upgrade-current-install'
        Assert-InstalledProduction $Verified.apkSha256
        foreach ($file in $before) {
            if (-not (Test-Path -LiteralPath $file.path) -or
                (Get-FileHash -LiteralPath $file.path -Algorithm SHA256).Hash.ToLowerInvariant() -cne $file.sha256) {
                throw 'Installing the same-signer release changed or removed existing app settings/database bytes.'
            }
        }
        $summary.upgrade = [ordered]@{
            previousVersion = $previous.versionName; currentVersion = $Verified.versionName
            previousSha256 = $previous.apkSha256; currentSha256 = $Verified.apkSha256
            signerCertificateSha256 = $Verified.signerCertificateSha256
            preservedFiles = @($before | ForEach-Object { [ordered]@{ path = $_.relative; sha256 = $_.sha256 } })
            noUninstall = $true
        }
        Passed 'permanent_signed_release_updates_previous_release_without_uninstall_or_data_loss'
        Invoke-Gesher @('launch', 'com.musicupdater.app', '--window', '--detach') 'upgrade-current-launch'
        $window = Find-AppWindow 'com.musicupdater.app'
        Open-ProductionSettings $window
        Assert-SelectClosed $window $light
        $null = Capture-Window $window 'production-upgrade-preserved-theme'
        Passed 'updated_production_app_reads_the_previous_ui_selected_theme'
    } finally {
        try { Invoke-Gesher @('shutdown') 'upgrade-cleanup-shutdown' 60 } catch { Write-Warning $_ }
        try {
            if (Test-Path -LiteralPath (Join-Path $gesherProfile 'logs')) {
                Copy-Item -LiteralPath (Join-Path $gesherProfile 'logs') -Destination (Join-Path $evidence 'upgrade-runtime-logs') -Recurse -Force
            }
        } finally {
            $gesherProfile = $primaryProfile
            $env:GESHER_PROFILE = $primaryProfile
        }
    }
}
function Check-ThemeMenu([IntPtr] $Window, [string] $Theme, [int] $Width, [string[]] $Labels, [int] $Selected) {
    $trigger = Wait-SelectTrigger $Window
    $menu = Get-SelectMenu $Window
    if ($null -eq $menu) { throw 'Expected open theme listbox is missing.' }
    if (-not $trigger.Current.IsKeyboardFocusable) { throw 'The theme combobox is not exposed as keyboard-focusable.' }
    $expand = $trigger.GetCurrentPattern([Windows.Automation.ExpandCollapsePattern]::Pattern)
    if ($expand.Current.ExpandCollapseState -ne [Windows.Automation.ExpandCollapseState]::Expanded) { throw 'The combobox accessibility state was not expanded.' }
    $entry = [ordered]@{ theme = $Theme; clientWidth = $Width; trigger = Describe-MenuElement $trigger; menu = Describe-MenuElement $menu; options = @() }
    if ($entry.trigger.ariaRole -and $entry.trigger.ariaRole -notmatch '(^|\s)combobox($|\s)') { throw 'The theme trigger exposes an unexpected ARIA role.' }
    if ($entry.menu.ariaRole -and $entry.menu.ariaRole -notmatch '(^|\s)listbox($|\s)') { throw 'The theme menu exposes an unexpected ARIA role.' }
    $condition = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::ControlTypeProperty, [Windows.Automation.ControlType]::ListItem)
    $options = $menu.FindAll([Windows.Automation.TreeScope]::Descendants, $condition)
    if ($options.Count -ne 3) { throw "The theme menu must expose exactly three accessible options, found $($options.Count)." }
    $direction = Read-ProductionDom "(function(){var e=document.getElementById('theme-menu'),o=Array.from(e.querySelectorAll('[role=option]'));return {menu:getComputedStyle(e).direction,options:o.map(function(n){return getComputedStyle(n).direction;})};})()"
    if ($direction.menu -ne 'rtl' -or @($direction.options).Count -ne 3 -or @($direction.options | Where-Object { $_ -ne 'rtl' }).Count -ne 0) {
        throw 'The actual theme selection menu and its choices must retain RTL direction.'
    }
    $entry.direction = $direction
    $client = [MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $entry.client = @{ left = $client.Left; top = $client.Top; width = $client.Right - $client.Left; height = $client.Bottom - $client.Top }
    $elements = @($menu)
    for ($i = 0; $i -lt 3; $i++) {
        $option = $options[$i]
        if ($option.Current.Name.Trim() -cne $Labels[$i]) { throw "Theme option $i has an unexpected accessible label." }
        $selection = $option.GetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern)
        if ($selection.Current.IsSelected -ne ($i -eq $Selected)) { throw "Theme option $i has an incorrect accessible selection state." }
        $description = Describe-MenuElement $option
        $description.selected = $selection.Current.IsSelected
        if ($description.ariaRole -and $description.ariaRole -notmatch '(^|\s)option($|\s)') { throw 'A theme choice exposes an unexpected ARIA role.' }
        $entry.options += $description; $elements += $option
    }
    foreach ($element in $elements) {
        $bounds = $element.Current.BoundingRectangle
        if ($element.Current.IsOffscreen -or $bounds.Width -lt 1 -or $bounds.Height -lt 1 -or
            $bounds.Left -lt $client.Left - 1 -or $bounds.Top -lt $client.Top - 1 -or
            $bounds.Right -gt $client.Right + 1 -or $bounds.Bottom -gt $client.Bottom + 1) {
            throw 'An opened theme option or menu extends outside the actual application client area.'
        }
    }
    $name = "production-menu-$Width-$Theme"
    $null = Capture-Window $Window $name
    $bitmap = [Drawing.Bitmap]::FromFile((Join-Path $evidence ($name + '.png')))
    try {
        $expected = switch ($Theme) { 'light' { @(255, 255, 255) } 'dim' { @(46, 57, 75) } default { @(21, 28, 38) } }
        $bounds = $menu.Current.BoundingRectangle
        $left = [Math]::Max(0, [int][Math]::Ceiling($bounds.Left - $client.Left + 4))
        $top = [Math]::Max(0, [int][Math]::Ceiling($bounds.Top - $client.Top + 4))
        $right = [Math]::Min($bitmap.Width, [int][Math]::Floor($bounds.Right - $client.Left - 4))
        $bottom = [Math]::Min($bitmap.Height, [int][Math]::Floor($bounds.Bottom - $client.Top - 4))
        $matchingPixels = 0; $samples = 0
        for ($y = $top; $y -lt $bottom; $y += 3) {
            for ($x = $left; $x -lt $right; $x += 3) {
                $pixel = $bitmap.GetPixel($x, $y); $samples++
                if ([Math]::Abs($pixel.R - $expected[0]) -le 8 -and
                    [Math]::Abs($pixel.G - $expected[1]) -le 8 -and
                    [Math]::Abs($pixel.B - $expected[2]) -le 8) { $matchingPixels++ }
            }
        }
        if ($samples -lt 30 -or $matchingPixels / [double]$samples -lt 0.30) { throw 'The captured real menu does not match its selected theme background.' }
        $entry.backgroundPixelRatio = [Math]::Round($matchingPixels / [double]$samples, 4)
        $entry.backgroundRGB = $expected
    } finally { $bitmap.Dispose() }
    $entry | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $evidence ($name + '.json')) -Encoding UTF8
    Passed "production_theme_${Theme}_${Width}px_real_options_roles_selection_bounds_and_pixels"
}
function Wait-ProductionElement([IntPtr] $Window, [string] $Id, [DateTime] $Deadline = [DateTime]::MinValue) {
    $condition = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::AutomationIdProperty, $Id)
    $until = if ($Deadline -eq [DateTime]::MinValue) { [DateTime]::UtcNow.AddSeconds(8) } else { $Deadline }
    while ([DateTime]::UtcNow -lt $until) {
        $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
        $element = $root.FindFirst([Windows.Automation.TreeScope]::Descendants, $condition)
        if ($null -ne $element -and -not $element.Current.IsOffscreen) { return $element }
        Start-Sleep -Milliseconds 150
    }
    throw "The real production search form did not expose visible control $Id."
}
function Assert-ProductionHorizontalBounds([IntPtr] $Window, $Element) {
    $client = [MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $bounds = $Element.Current.BoundingRectangle
    if ($Element.Current.IsOffscreen -or $bounds.Width -lt 1 -or $bounds.Height -lt 1 -or
        $bounds.Left -lt $client.Left - 1 -or $bounds.Right -gt $client.Right + 1) {
        throw 'A real search control is hidden or extends outside the production window horizontally.'
    }
}
function Show-ProductionControl([IntPtr] $Window, [string] $Id) {
    $condition = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::AutomationIdProperty, $Id)
    # Switching screens updates WebView2's accessibility tree asynchronously.
    # Re-acquire the initially offscreen control before scrolling it, sharing
    # the existing eight-second visibility budget with the final ready check.
    $until = [DateTime]::UtcNow.AddSeconds(8)
    while ([DateTime]::UtcNow -lt $until) {
        $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
        $control = $root.FindFirst([Windows.Automation.TreeScope]::Descendants, $condition)
        if ($null -ne $control) {
            Focus-Select $Window $control
            return Wait-ProductionElement $Window $Id $until
        }
        Start-Sleep -Milliseconds 150
    }
    throw "The production control $Id did not enter the accessibility tree within its readiness budget."
}
function Test-ProductionAppearance([IntPtr] $Window, [int] $Width) {
    $homeLabel = -join ([char[]](0x05e8, 0x05d0, 0x05e9, 0x05d9))
    $libraryLabel = -join ([char[]](0x05e1, 0x05e4, 0x05e8, 0x05d9, 0x05d9, 0x05d4))
    $settingsLabel = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $homeLabel '__no_matching_id__')
    Start-Sleep -Milliseconds 200
    $appearance = Read-ProductionDom @'
(async function(){
  await document.fonts.ready;
  await new Promise(function(resolve){requestAnimationFrame(function(){requestAnimationFrame(resolve);});});
  function family(selector){var e=document.querySelector(selector);return e?getComputedStyle(e).fontFamily:'';}
  function loaded(name){return Array.from(document.fonts).some(function(f){return f.family.replace(/["']/g,'')===name&&f.status==='loaded';});}
  var list=document.getElementById('catalog-list');
  return {fonts:{hebrew:document.fonts.check('16px "Gveret Levin"','\u05de\u05e2\u05d3\u05db\u05df')&&loaded('Gveret Levin'),
    yellowtail:document.fonts.check('31px "Yellowtail"','music')&&loaded('Yellowtail'),
    headerHebrew:family('.brand-word .brand-hebrew'),headerLatin:family('.brand-word .brand-latin'),
    footerHebrew:family('.footer-wordmark .brand-hebrew'),footerLatin:family('.footer-wordmark .brand-latin')},
    homeCatalog:!!list&&!!list.closest('#screen-home')&&!document.getElementById('screen-home').hidden,
    libraryHasCatalog:!!document.querySelector('#screen-library #catalog-list'),
    filters:['catalog-filter-all','catalog-filter-new','catalog-filter-downloaded'].every(function(id){return !!document.getElementById(id);}),
    catalogCount:document.getElementById('catalog-count').textContent,viewportWidth:innerWidth};
})()
'@
    if (-not $appearance.fonts.hebrew -or -not $appearance.fonts.yellowtail -or
        $appearance.fonts.headerHebrew -notmatch 'Gveret Levin' -or $appearance.fonts.footerHebrew -notmatch 'Gveret Levin' -or
        $appearance.fonts.headerLatin -notmatch 'Yellowtail' -or $appearance.fonts.footerLatin -notmatch 'Yellowtail') {
        throw 'The actual production header/footer did not load and apply both packaged brand fonts.'
    }
    if (-not $appearance.homeCatalog -or $appearance.libraryHasCatalog -or -not $appearance.filters) {
        throw 'The actual Home catalog/status chips and saved-file Library do not match the requested split.'
    }
    $null = Capture-Window $Window "production-home-layout-$Width"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $libraryLabel '__no_matching_id__')
    Start-Sleep -Milliseconds 200
    $library = Read-ProductionDom "({visible:!document.getElementById('screen-library').hidden,hasSavedList:!!document.querySelector('#screen-library #library-list'),hasCatalog:!!document.querySelector('#screen-library #catalog-list')})"
    if (-not $library.visible -or -not $library.hasSavedList -or $library.hasCatalog) { throw 'The real Library must retain its saved-file list without the Home catalog.' }
    $null = Capture-Window $Window "production-library-$Width"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $settingsLabel '__no_matching_id__')
    Open-SettingsSubpage $Window quotas
    $null = Show-ProductionControl $Window 'dailyLimitMb'
    $quota = Read-ProductionDom @'
(function(){
  function bounds(e){var r=e.getBoundingClientRect();return {left:r.left,right:r.right,width:r.width,top:r.top,bottom:r.bottom};}
  var box=document.querySelector('.quota-unit-input'),unit=box.querySelector('.quota-unit'),parts=unit.querySelectorAll('bdi'),input=document.getElementById('dailyLimitMb');
  var mb=bounds(parts[0]),day=bounds(parts[1]);
  return {text:unit.textContent.trim().replace(/\s+/g,' '),box:bounds(box),input:bounds(input),mb:mb,day:day,
    inputDirection:getComputedStyle(input).direction,inputAlign:getComputedStyle(input).textAlign,value:input.value,
    mbBeforeDayInRtl:mb.left>=day.right-1,unitDirection:getComputedStyle(unit).direction,viewportWidth:innerWidth};
})()
'@
    $unit = 'MB ' + (-join ([char[]](0x05dc, 0x05d9, 0x05d5, 0x05dd)))
    if ($quota.text -cne $unit -or -not $quota.mbBeforeDayInRtl -or $quota.unitDirection -ne 'rtl' -or
        $quota.inputDirection -ne 'rtl' -or $quota.inputAlign -notin @('right','start') -or $quota.value -notmatch '^\d+$' -or
        $quota.box.width -gt 210 -or $quota.box.width -lt 160 -or $quota.input.width -lt 40 -or
        $quota.box.left -lt -1 -or $quota.box.right -gt $quota.viewportWidth + 1) {
        throw 'The real quota input is not compact, in bounds, or ordered MB then per-day in RTL.'
    }
    $null = Capture-Window $Window "production-quota-$Width"
    Open-SettingsSubpage $Window filter
    $null = Show-ProductionControl $Window 'excluded-word-input'
    $excluded = Read-ProductionDom "(function(){var e=document.getElementById('excluded-word-input'),s=getComputedStyle(e),r=e.getBoundingClientRect();return {direction:s.direction,textAlign:s.textAlign,left:r.left,right:r.right,width:r.width,viewportWidth:innerWidth};})()"
    if ($excluded.direction -ne 'rtl' -or $excluded.textAlign -notin @('right','start') -or
        $excluded.width -le 0 -or $excluded.left -lt -1 -or $excluded.right -gt $excluded.viewportWidth + 1) {
        throw 'The actual word-exclusion input did not retain RTL alignment and horizontal bounds.'
    }
    $null = Capture-Window $Window "production-excluded-words-$Width"
    $null = Show-ProductionControl $Window 'settings-back'
    Send-SelectKeys $Window '^{END}'
    $footer = Read-ProductionDom "(function(){var r=document.querySelector('.footer-wordmark').getBoundingClientRect(),n=document.querySelector('.bottom-nav').getBoundingClientRect();return {visible:r.top>=0&&r.bottom<=n.top+1&&r.width>0,text:document.querySelector('.footer-wordmark').textContent,quotaValue:document.getElementById('dailyLimitMb').value};})()"
    if (-not $footer.visible) { throw 'The actual footer wordmark was not visible for its font capture.' }
    if ($footer.quotaValue -cne $quota.value) { throw 'Appearance inspection changed the actual quota input digits.' }
    $null = Capture-Window $Window "production-brand-footer-$Width"
    [ordered]@{ clientWidth = $Width; appearance = $appearance; library = $library; quota = $quota; excludedInput = $excluded; footer = $footer;
        scope = 'Read-only DOM/font observations of the installed signed production APK; real UI Automation navigation. No catalog rows were injected.' } |
        ConvertTo-Json -Depth 12 | Set-Content -LiteralPath (Join-Path $evidence "production-appearance-$Width.json") -Encoding UTF8
    Passed "production_appearance_${Width}px_packaged_fonts_quota_order_compact_width_rtl_and_home_library_split"
}
function Read-ProductionCalendar([string] $Scope) {
    if ($Scope -notin @('search', 'settings')) { throw 'Unexpected calendar scope.' }
    $scopeJson = ConvertTo-Json -InputObject $Scope -Compress
    $expression = @'
(function(){
  var scope=__SCOPE__,snapshot=JSON.parse(Native.snapshot()),saved=snapshot.settings,ids=scope==='settings'?['dateFrom','dateTo']:['music-search-date-from','music-search-date-to'];
  function endpoint(id){
    var field=document.getElementById(id),info=JSON.parse(Native.calendarDate(field.value)),box=document.getElementById(id+'-hebrew'),r=box.getBoundingClientRect();
    return {iso:field.value,yearLabel:document.getElementById(id+'-hebrew-year').value,month:Number(document.getElementById(id+'-hebrew-month').value),day:Number(document.getElementById(id+'-hebrew-day').value),
      converted:{ok:info.ok,iso:info.iso,year:info.year,yearLabel:info.yearLabel,month:info.month,day:info.day},hebrewVisible:!box.hidden,gregorianVisible:!document.getElementById(id+'-gregorian').hidden,
      bounds:{top:r.top,bottom:r.bottom,left:r.left,right:r.right},yearDirection:getComputedStyle(document.getElementById(id+'-hebrew-year')).direction};
  }
  var defaults=snapshot.calendarDefaults;
  return {scope:scope,from:endpoint(ids[0]),to:endpoint(ids[1]),
    hebrewSelected:document.getElementById(scope+'-calendar-hebrew').getAttribute('aria-pressed')==='true',
    gregorianSelected:document.getElementById(scope+'-calendar-gregorian').getAttribute('aria-pressed')==='true',
    dateMode:document.querySelector('#date-mode [aria-pressed=true]').dataset.dateMode,
    defaults:{today:defaults.today,hebrewMonthStart:defaults.hebrewMonthStart,defaultCalendar:defaults.defaultCalendar},
    savedSettings:{dateMode:saved.dateMode,dateCalendar:saved.dateCalendar,dateFrom:saved.dateFrom,dateTo:saved.dateTo},
    error:document.getElementById(scope+'-calendar-error').hidden?'':document.getElementById(scope+'-calendar-error').textContent};
})()
'@
    return Read-ProductionDom ($expression.Replace('__SCOPE__', $scopeJson))
}
function Wait-ProductionCalendar([string] $Scope, [string] $From, [string] $To, [string] $Calendar, [string] $DateMode = '') {
    $until = [DateTime]::UtcNow.AddSeconds(8)
    $latest = $null
    while ([DateTime]::UtcNow -lt $until) {
        $latest = Read-ProductionCalendar $Scope
        $hebrew = $Calendar -eq 'hebrew'
        $correct = $latest.from.iso -ceq $From -and $latest.to.iso -ceq $To -and
            $latest.hebrewSelected -eq $hebrew -and $latest.gregorianSelected -ne $hebrew -and $latest.error -ceq '' -and
            ($DateMode -eq '' -or $latest.dateMode -ceq $DateMode)
        foreach ($endpoint in @($latest.from, $latest.to)) {
            $correct = $correct -and $endpoint.converted.ok -and $endpoint.converted.iso -ceq $endpoint.iso -and
                $endpoint.yearLabel -ceq $endpoint.converted.yearLabel -and $endpoint.month -eq $endpoint.converted.month -and
                $endpoint.day -eq $endpoint.converted.day -and $endpoint.hebrewVisible -eq $hebrew -and
                $endpoint.gregorianVisible -ne $hebrew -and $endpoint.yearDirection -eq 'rtl'
        }
        if ($correct) { return $latest }
        Start-Sleep -Milliseconds 150
    }
    $latest | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $evidence "calendar-$Scope-timeout.json") -Encoding UTF8
    throw "The actual $Scope calendar did not retain $From through $To in $Calendar presentation."
}
function Set-ProductionHebrewDate([IntPtr] $Window, [string] $Id, [string] $Iso) {
    if ($Id -notin @('dateFrom', 'dateTo', 'music-search-date-from', 'music-search-date-to')) { throw 'Unexpected calendar endpoint.' }
    $isoJson = ConvertTo-Json -InputObject $Iso -Compress
    $info = Read-ProductionDom "JSON.parse(Native.calendarDate($isoJson))"
    if (-not $info.ok) { throw 'The production native calendar rejected the test date.' }
    $year = Show-ProductionControl $Window ($Id + '-hebrew-year')
    Assert-ProductionHorizontalBounds $Window $year
    Send-SelectKeys $Window ('^a' + [string]$info.year + '{TAB}')
    $until = [DateTime]::UtcNow.AddSeconds(8)
    do {
        $applied = Read-ProductionDom "({year:JSON.parse(Native.calendarDate(document.getElementById('$Id').value)).year})"
        if ($applied.year -eq $info.year) { break }
        Start-Sleep -Milliseconds 150
    } while ([DateTime]::UtcNow -lt $until)
    if ($applied.year -ne $info.year) { throw 'Typing the Hebrew year did not update the real native-backed date.' }
    foreach ($part in @('month', 'day')) {
        $selectId = $Id + '-hebrew-' + $part
        $wanted = [int]$info.$part
        $choice = Read-ProductionDom "(function(){var s=document.getElementById('$selectId');return {index:Array.from(s.options).findIndex(function(o){return o.value===String($wanted);}),count:s.options.length};})()"
        if ($choice.index -lt 0 -or $choice.index -ge $choice.count) { throw 'The requested Hebrew calendar option is missing.' }
        $trigger = Show-ProductionControl $Window ($selectId + '-trigger')
        Assert-ProductionHorizontalBounds $Window $trigger
        if ($trigger.Current.ControlType -ne [Windows.Automation.ControlType]::ComboBox -or -not $trigger.Current.IsKeyboardFocusable) {
            throw 'The Hebrew date selector is not an accessible keyboard-focusable combobox.'
        }
        $expand = $trigger.GetCurrentPattern([Windows.Automation.ExpandCollapsePattern]::Pattern)
        $expand.Expand()
        $null = Wait-ProductionElement $Window ($selectId + '-menu')
        $menu = Read-ProductionDom "(function(){var e=document.getElementById('$selectId-menu');return {role:e.getAttribute('role'),direction:getComputedStyle(e).direction};})()"
        if ($menu.role -ne 'listbox' -or $menu.direction -ne 'rtl') { throw 'The real Hebrew calendar menu lost its listbox role or RTL direction.' }
        Send-SelectKeys $Window ('{HOME}' + ('{DOWN}' * ([int]$choice.index)) + '{ENTER}')
    }
}
function Test-ProductionCalendar([IntPtr] $Window, [int] $Width, [string] $Scope) {
    if ($Scope -eq 'settings') { Open-SettingsSubpage $Window dates }
    $before = Read-ProductionCalendar $Scope
    $id = if ($Scope -eq 'settings') { 'dateFrom' } else { 'music-search-date-from' }
    $originalCalendar = if ($before.hebrewSelected) { 'hebrew' } else { 'gregorian' }
    if ($Scope -eq 'search' -and ($originalCalendar -ne 'hebrew' -or $before.defaults.defaultCalendar -ne 'hebrew' -or
        $before.from.iso -cne $before.defaults.hebrewMonthStart -or $before.to.iso -cne $before.defaults.today -or $before.from.day -ne 1)) {
        throw 'A new actual date search must start at the current Hebrew month through today, independently of saved update dates.'
    }
    $entry = [ordered]@{ before = $before; edited = $null; gregorian = $null; roundTrip = $null; restored = $null }
    try {
        if ($Scope -eq 'settings') {
            $label = (Read-ProductionDom "({label:document.querySelector('#date-mode [data-date-mode=range]').textContent.trim()})").label
            $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
            $range = Find-Button $root $label '__no_matching_id__'
            Focus-Select $Window $range
            Invoke-Button $range
            Invoke-Button (Show-ProductionControl $Window 'settings-calendar-hebrew')
        }
        if ($Scope -eq 'settings' -and $before.dateMode -eq 'hebrewMonth') {
            $null = Wait-ProductionCalendar $Scope $before.defaults.hebrewMonthStart $before.defaults.today 'hebrew'
        } else {
            $null = Wait-ProductionCalendar $Scope $before.from.iso $before.to.iso 'hebrew'
        }
        # The independent ICU tests pin 1 Adar II 5784 to 2024-03-11. Choosing
        # day 2 also exercises a real day change from the month's default day 1.
        $known = Read-ProductionDom 'JSON.parse(Native.resolveHebrewDate(5784,6,1))'
        if (-not $known.ok -or $known.iso -cne '2024-03-11') { throw 'The actual native Hebrew calendar disagrees with the independent leap-month fixture.' }
        Set-ProductionHebrewDate $Window $id '2024-03-12'
        $entry.edited = Wait-ProductionCalendar $Scope '2024-03-12' $before.to.iso 'hebrew'
        if ($entry.edited.from.converted.year -ne 5784 -or $entry.edited.from.month -ne 6 -or $entry.edited.from.day -ne 2) {
            throw 'The real Hebrew year/month/day controls did not retain the chosen leap-month date.'
        }
        Invoke-Button (Show-ProductionControl $Window ($Scope + '-calendar-gregorian'))
        $entry.gregorian = Wait-ProductionCalendar $Scope '2024-03-12' $before.to.iso 'gregorian'
        $control = Show-ProductionControl $Window $id
        Assert-ProductionHorizontalBounds $Window $control
        $null = Capture-Window $Window "production-calendar-$Scope-$Width-gregorian"
        Invoke-Button (Show-ProductionControl $Window ($Scope + '-calendar-hebrew'))
        $entry.roundTrip = Wait-ProductionCalendar $Scope '2024-03-12' $before.to.iso 'hebrew'
        $null = Show-ProductionControl $Window ($id + '-hebrew-year')
        $null = Capture-Window $Window "production-calendar-$Scope-$Width-hebrew"
    } finally {
        if ($Scope -eq 'search') {
            Invoke-Button (Show-ProductionControl $Window 'search-current-hebrew-month')
            $entry.restored = Wait-ProductionCalendar $Scope $before.defaults.hebrewMonthStart $before.defaults.today 'hebrew'
        } else {
            Invoke-Button (Show-ProductionControl $Window 'settings-calendar-hebrew')
            Set-ProductionHebrewDate $Window $id $before.from.iso
            Invoke-Button (Show-ProductionControl $Window ('settings-calendar-' + $originalCalendar))
            $entry.restored = Wait-ProductionCalendar $Scope $before.from.iso $before.to.iso $originalCalendar
            if ($before.dateMode -ne 'range') {
                $label = (Read-ProductionDom "({label:document.querySelector('#date-mode [data-date-mode=$($before.dateMode)]').textContent.trim()})").label
                $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
                $mode = Find-Button $root $label '__no_matching_id__'
                Focus-Select $Window $mode
                Invoke-Button $mode
                $entry.restored = Wait-ProductionCalendar $Scope $before.from.iso $before.to.iso $originalCalendar $before.dateMode
            }
        }
        if ($Scope -eq 'search') {
            if (($entry.restored.savedSettings | ConvertTo-Json -Compress) -cne ($before.savedSettings | ConvertTo-Json -Compress)) {
                throw 'Changing a manual search range altered the automatic update range.'
            }
        } else {
            $until = [DateTime]::UtcNow.AddSeconds(8)
            do {
                $saved = (Read-ProductionCalendar $Scope).savedSettings
                $restored = $saved.dateMode -ceq $before.dateMode -and $saved.dateCalendar -ceq $originalCalendar
                if ($before.dateMode -eq 'range') {
                    $restored = $restored -and $saved.dateFrom -ceq $before.from.iso -and $saved.dateTo -ceq $before.to.iso
                }
                if (-not $restored) { Start-Sleep -Milliseconds 200 }
            } while (-not $restored -and [DateTime]::UtcNow -lt $until)
            if (-not $restored) { throw 'The restored update settings were not saved automatically.' }
        }
    }
    return $entry
}
function Test-ProductionSearchForms([IntPtr] $Window, [int] $Width) {
    $searchLabel = -join ([char[]](0x05d7, 0x05d9, 0x05e4, 0x05d5, 0x05e9))
    $nameLabel = -join ([char[]](0x05dc, 0x05e4, 0x05d9, 0x20, 0x05e9, 0x05dd))
    $datesLabel = -join ([char[]](0x05dc, 0x05e4, 0x05d9, 0x20, 0x05ea, 0x05d0, 0x05e8, 0x05d9, 0x05db, 0x05d9, 0x05dd))
    $settingsLabel = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $navLabels = @(
        (-join ([char[]](0x05e8, 0x05d0, 0x05e9, 0x05d9))), $searchLabel,
        (-join ([char[]](0x05e1, 0x05e4, 0x05e8, 0x05d9, 0x05d9, 0x05d4))),
        (-join ([char[]](0x05d9, 0x05d5, 0x05de, 0x05df))),
        (-join ([char[]](0x05de, 0x05e7, 0x05d5, 0x05e8, 0x05d5, 0x05ea))), $settingsLabel
    )
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $searchLabel '__no_matching_id__')
    Start-Sleep -Milliseconds 250
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    $evidenceEntry = [ordered]@{ clientWidth = $Width; navigation = @(); nameMode = $null; dateMode = $null }
    foreach ($label in $navLabels) {
        $button = Find-Button $root $label '__no_matching_id__'
        if ($null -eq $button) { throw 'One of the six real production navigation buttons is absent.' }
        Assert-ProductionHorizontalBounds $Window $button
        $bounds = $button.Current.BoundingRectangle
        $client = [MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
        if ($bounds.Width -lt 43 -or $bounds.Height -lt 43 -or $bounds.Bottom -gt $client.Bottom + 1 -or $bounds.Top -lt $client.Top - 1) {
            throw 'A production navigation target is clipped or smaller than the 44px target allowance.'
        }
        if (-not $button.Current.IsKeyboardFocusable) { throw 'A production navigation button is not keyboard-focusable.' }
        $evidenceEntry.navigation += Describe-MenuElement $button
    }
    Invoke-Button (Find-Button $root $nameLabel '__no_matching_id__')
    $name = Wait-ProductionElement $Window 'music-search-query'
    Assert-ProductionHorizontalBounds $Window $name
    if (-not $name.Current.IsKeyboardFocusable) { throw 'The name-search input is not exposed as keyboard-focusable.' }
    $evidenceEntry.nameMode = Describe-MenuElement $name
    $null = Capture-Window $Window "production-search-$Width-name"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $datesLabel '__no_matching_id__')
    $from = Show-ProductionControl $Window 'music-search-date-from-hebrew-day-trigger'
    Assert-ProductionHorizontalBounds $Window $from
    $to = Show-ProductionControl $Window 'music-search-date-to-hebrew-day-trigger'
    Assert-ProductionHorizontalBounds $Window $to
    $hebrew = Read-ProductionCalendar 'search'
    if ($Width -le 440 -and $hebrew.to.bounds.top -lt $hebrew.from.bounds.bottom - 1) {
        throw 'The Hebrew date-search endpoints did not stack in the narrow production window.'
    }
    $evidenceEntry.dateMode = @{ from = Describe-MenuElement $from; to = Describe-MenuElement $to; calendar = $hebrew }
    $null = Capture-Window $Window "production-search-$Width-dates"
    $evidenceEntry.calendarSearch = Test-ProductionCalendar $Window $Width 'search'
    # The same canonical ISO controls remain available in the Gregorian view.
    Invoke-Button (Show-ProductionControl $Window 'search-calendar-gregorian')
    $from = Show-ProductionControl $Window 'music-search-date-from'
    Assert-ProductionHorizontalBounds $Window $from
    $to = Show-ProductionControl $Window 'music-search-date-to'
    Assert-ProductionHorizontalBounds $Window $to
    $gregorianBounds = Read-ProductionDom "(function(){var a=document.getElementById('music-search-date-from').getBoundingClientRect(),b=document.getElementById('music-search-date-to').getBoundingClientRect();return {fromBottom:a.bottom,toTop:b.top};})()"
    if ($Width -le 440 -and $gregorianBounds.toTop -lt $gregorianBounds.fromBottom - 1) {
        throw 'The Gregorian date-search fields did not stack in the narrow production window.'
    }
    $evidenceEntry.dateMode.gregorianBounds = $gregorianBounds
    Invoke-Button (Show-ProductionControl $Window 'search-calendar-hebrew')
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $nameLabel '__no_matching_id__')
    $null = Wait-ProductionElement $Window 'music-search-query'
    # Only switch actual forms. The smoke check does not submit a live source
    # request or invent search results in the permanently signed application.
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $settingsLabel '__no_matching_id__')
    Start-Sleep -Milliseconds 250
    $evidenceEntry.calendarSettings = Test-ProductionCalendar $Window $Width 'settings'
    $evidenceEntry | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath (Join-Path $evidence "production-search-$Width.json") -Encoding UTF8
    Passed "production_search_${Width}px_name_and_date_forms_six_navigation_targets_and_bounds"
    Passed "production_calendar_${Width}px_native_hebrew_iso_gregorian_roundtrip_current_month_and_saved_state"
}
function Test-ProductionActivityJournal([IntPtr] $Window, [int] $Width) {
    $journalLabel = -join ([char[]](0x05d9, 0x05d5, 0x05de, 0x05df))
    $duplicatesLabel = -join ([char[]](0x05db, 0x05e4, 0x05d9, 0x05dc, 0x05d5, 0x05d9, 0x05d5, 0x05ea))
    $failuresLabel = -join ([char[]](0x05d4, 0x05d5, 0x05e8, 0x05d3, 0x05d5, 0x05ea, 0x20, 0x05e9, 0x05e0, 0x05db, 0x05e9, 0x05dc, 0x05d5))
    $filteredLabel = -join ([char[]](0x05e0, 0x05d7, 0x05e1, 0x05de, 0x05d5, 0x20, 0x05d1, 0x05e1, 0x05d9, 0x05e0, 0x05d5, 0x05df))
    $settingsLabel = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $journalLabel 'nav-journal')
    Start-Sleep -Milliseconds 200
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $duplicatesLabel 'activity-duplicates-tab')
    $search = Wait-ProductionElement $Window 'activity-log-search'
    Assert-ProductionHorizontalBounds $Window $search
    $null = Capture-Window $Window "production-journal-$Width-duplicates"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $failuresLabel 'activity-failures-tab')
    $search = Wait-ProductionElement $Window 'activity-log-search'
    Assert-ProductionHorizontalBounds $Window $search
    $null = Capture-Window $Window "production-journal-$Width-failures"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $filteredLabel 'activity-filtered-tab')
    $search = Wait-ProductionElement $Window 'activity-log-search'
    Assert-ProductionHorizontalBounds $Window $search
    $null = Capture-Window $Window "production-journal-$Width-filtered"
    # Observe the real empty/persisted journal only. This release smoke phase
    # neither injects log entries nor invokes retry/duplicate-override actions.
    Passed "production_activity_journal_${Width}px_distinct_duplicate_failure_and_filter_views"
    $root = [Windows.Automation.AutomationElement]::FromHandle($Window)
    Invoke-Button (Find-Button $root $settingsLabel '__no_matching_id__')
    Start-Sleep -Milliseconds 200
}
function Test-ProductionSelectMenus([IntPtr] $Window) {
    $dark = -join ([char[]](0x05db, 0x05d4, 0x05d4))
    $dim = -join ([char[]](0x05d0, 0x05e4, 0x05d5, 0x05e8, 0x20, 0x05db, 0x05d4, 0x05d4))
    $light = -join ([char[]](0x05d1, 0x05d4, 0x05d9, 0x05e8, 0x05d4))
    $labels = @($dark, $dim, $light)
    $homeLabel = -join ([char[]](0x05e8, 0x05d0, 0x05e9, 0x05d9))
    $settingsLabel = -join ([char[]](0x05d4, 0x05d2, 0x05d3, 0x05e8, 0x05d5, 0x05ea))
    $expectedProcess = [MusicUpdaterSmokeWindow]::ProcessId($Window)
    foreach ($width in @(360, 800)) {
        $height = if ($width -eq 360) { 640 } else { 600 }
        if (-not [MusicUpdaterSmokeWindow]::ResizeClient($Window, $width, $height)) { throw 'Cannot resize the actual production window.' }
        Wait-ProductionNavigation $Window $expectedProcess $width $height
        if ($width -eq 360) {
            # The initial captures already cover the wide layout. These two
            # checkpoints add the actual narrow Home/Settings composition
            # without creating a second browser or a broad screenshot matrix.
            $appRoot = [Windows.Automation.AutomationElement]::FromHandle($Window)
            Invoke-Button (Find-Button $appRoot $homeLabel '__no_matching_id__')
            Start-Sleep -Milliseconds 250
            $null = Capture-Window $Window 'production-home-360'
        }
        $appRoot = [Windows.Automation.AutomationElement]::FromHandle($Window)
        Invoke-Button (Find-Button $appRoot $settingsLabel '__no_matching_id__')
        Open-SettingsSubpage $Window appearance
        $null = Wait-SelectTrigger $Window
        if ($width -eq 360) { $null = Capture-Window $Window 'production-settings-360' }
        $null = Open-SelectMenu $Window
        Check-ThemeMenu $Window 'dark' $width $labels 0
        Send-SelectKeys $Window '{END}{ENTER}'
        Assert-SelectClosed $Window $light
        $null = Open-SelectMenu $Window
        Check-ThemeMenu $Window 'light' $width $labels 2
        Send-SelectKeys $Window '{HOME}{DOWN}{ENTER}'
        Assert-SelectClosed $Window $dim
        $null = Open-SelectMenu $Window
        Check-ThemeMenu $Window 'dim' $width $labels 1
        # Moving the highlight alone must not commit a new value on Escape.
        Send-SelectKeys $Window '{HOME}{ESC}'
        Assert-SelectClosed $Window $dim
        Passed "production_theme_${width}px_keyboard_select_and_escape_cancellation"
        $null = Open-SelectMenu $Window
        Send-SelectKeys $Window '{HOME}{ENTER}'
        Assert-SelectClosed $Window $dark
        Test-ProductionAppearance $Window $width
        Test-ProductionSearchForms $Window $width
        Test-ProductionActivityJournal $Window $width
    }
    $null = Capture-Window $Window 'production-settings-after-menu-checks'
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
    if ($ProductionVerification) {
        $verifiedPath = (Resolve-Path -LiteralPath $ProductionVerification).Path
        $verified = Get-Content -LiteralPath $verifiedPath -Raw | ConvertFrom-Json
        if ($verified.mode -cne 'signed-release' -or
            $verified.packageName -cne 'com.musicupdater.app' -or
            $verified.apkSha256 -notmatch '^[0-9a-f]{64}$' -or
            $verified.apkSha256 -cne $summary.productionSha256 -or
            $verified.apkSize -ne $summary.productionSize -or
            $verified.sourceFingerprint.sha256 -notmatch '^[0-9a-f]{64}$') {
            throw 'The downloaded production APK does not match its verified source/hash record.'
        }
        if ($verified.signerCertificateSha256 -cne 'bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4' -or
            $verified.debuggable -ne $false -or $verified.signerCertificateDN -match '(?i)android debug' -or
            $verified.verifiedV1 -ne $true -or $verified.verifiedV2 -ne $true -or $verified.verifiedV3 -ne $true) {
            throw 'The release verification record must retain the permanent certificate and a non-debuggable manifest.'
        }
        $summary.productionMode = $verified.mode
        $summary.productionVersionName = $verified.versionName
        $summary.productionVersionCode = $verified.versionCode
        $summary.productionSourceFingerprint = $verified.sourceFingerprint
        $summary.productionSignerCertificateSha256 = $verified.signerCertificateSha256
        Copy-Item -LiteralPath $verifiedPath -Destination (Join-Path $evidence 'production-verification.json')
        Passed 'downloaded_production_apk_matches_verified_hash_size_and_source_record'
    }
    $zip = Join-Path $scratch 'gesher-0.3.5-portable.zip'
    Invoke-WebRequest -UseBasicParsing -Uri 'https://github.com/gesher-runtime/gesher/releases/download/v0.3.5/gesher-0.3.5-portable.zip' -OutFile $zip
    $expected = '0ab17d231c5cbed946e76959893cf0f3964ef8901a971141c4bdfe58f488971e'
    $actual = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $expected -or (Get-Item -LiteralPath $zip).Length -ne 146988753) { throw 'Gesher portable download identity did not match the pinned release.' }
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
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try { $listener.Start(); $script:inspectionPort = $listener.LocalEndpoint.Port } finally { $listener.Stop() }
    $env:GESHER_WEBVIEW_ARGS = "$originalWebViewArgs --remote-debugging-address=127.0.0.1 --remote-debugging-port=$($script:inspectionPort)".Trim()
    # APKs and runtime share a drive because ART classpaths use a colon separator.
    $productionLocal = Join-Path $scratch 'production.apk'
    $compatibilityLocal = Join-Path $scratch 'compatibility.apk'
    Copy-Item -LiteralPath $production -Destination $productionLocal
    Copy-Item -LiteralPath $compatibility -Destination $compatibilityLocal
    if ((Get-FileHash -LiteralPath $productionLocal -Algorithm SHA256).Hash.ToLowerInvariant() -cne $summary.productionSha256) {
        throw 'The production APK changed during the same-volume copy.'
    }
    Passed 'production_apk_local_copy_matches_verified_sha256'
    Test-ProductionUpgrade $verified $productionLocal
    Invoke-Gesher @('install', $productionLocal) 'production-install'
    $installedRoot = Join-Path $gesherProfile 'data\app'
    $installedPackages = @(Get-ChildItem -LiteralPath $installedRoot -Directory | Where-Object { $_.Name -cmatch '^com\.musicupdater\.app-[0-9]+$' })
    if ($installedPackages.Count -ne 1) { throw 'Expected one newly installed production package in the isolated runtime.' }
    $installedApk = Join-Path $installedPackages[0].FullName 'base.apk'
    $installedHash = (Get-FileHash -LiteralPath $installedApk -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($installedHash -cne $summary.productionSha256) { throw 'Gesher installed different production APK bytes.' }
    $summary.installedProductionSha256 = $installedHash
    Passed 'installed_production_apk_matches_the_exact_verified_bytes'
    if ($summary.productionMode -eq 'signed-release') { Passed 'signed_release_admitted_by_gesher_signature_verifier' }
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
    try { Test-ProductionSelectMenus $productionWindow }
    catch {
        $menuFailure = $_
        try { $null = Capture-Window $productionWindow 'production-menu-failure' } catch { }
        try {
            $menuInventory = @()
            $menuRoot = [Windows.Automation.AutomationElement]::FromHandle($productionWindow)
            foreach ($node in $menuRoot.FindAll([Windows.Automation.TreeScope]::Descendants, [Windows.Automation.Condition]::TrueCondition)) {
                if ($node.Current.ControlType -in @([Windows.Automation.ControlType]::ComboBox, [Windows.Automation.ControlType]::List, [Windows.Automation.ControlType]::ListItem, [Windows.Automation.ControlType]::Button, [Windows.Automation.ControlType]::Edit, [Windows.Automation.ControlType]::Spinner)) {
                    $menuInventory += Describe-MenuElement $node
                }
            }
            $menuInventory | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $evidence 'production-menu-failure-uia.json') -Encoding UTF8
        } catch { }
        throw $menuFailure
    }
    Open-SettingsSubpage $productionWindow storage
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
    $env:GESHER_WEBVIEW_ARGS = $originalWebViewArgs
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
