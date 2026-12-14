# Native Gesher regression. Exact release APKs, isolated portable runtime, no WebView.
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string] $ProductionApk,
    [Parameter(Mandatory=$true)][string] $PreviousApk,
    [Parameter(Mandatory=$true)][string] $EvidenceDirectory,
    [ValidateSet('screens','upgrade','scroll','memory','download','interactive','appearance','reference')][string] $Mode='screens',
    [string] $CompatibilityApk,
    [switch] $PrecisionTouchpad,
    [switch] $DarkOnly,
    [ValidatePattern('^[0-9a-f]{64}$')][string] $ProductionHash='4398d49d2f51d5d56a0e97c0eff9e22a460246066a03c06d3d51c337338efd83',
    [ValidatePattern('^[0-9a-f]{64}$')][string] $PreviousHash='1841882c8b94b9c57c455a4fad1e5f6ef38ddfe34eba837bd3e1d192b04cb9fe',
    [string] $ProductionVersion='1.0.155-native-preview',
    [string] $PreviousVersion='1.0.151-native-preview',
    [ValidatePattern('^[a-z]{4,14}$')][string] $CatalogQuery='music'
)
$ErrorActionPreference='Stop'
$ProgressPreference='SilentlyContinue'
Set-StrictMode -Version Latest
$production=(Resolve-Path -LiteralPath $ProductionApk).Path
$previous=(Resolve-Path -LiteralPath $PreviousApk).Path
$null=New-Item -ItemType Directory -Force -Path $EvidenceDirectory
$evidence=(Resolve-Path -LiteralPath $EvidenceDirectory).Path
$runId=[Guid]::NewGuid().ToString('N')
$scratch=Join-Path $env:RUNNER_TEMP ('music-updater-gesher-native-'+$runId)
$null=New-Item -ItemType Directory -Path $scratch
$fixture=Join-Path $scratch ('MusicUpdaterSmoke-'+$runId)
$null=New-Item -ItemType Directory -Path $fixture
$runtime=$null
$gesherProfile=$null
$script:inspectionPort=0
$originalWebViewArgs=$env:GESHER_WEBVIEW_ARGS
$script:cliCounter=0
$script:checks=New-Object 'System.Collections.Generic.List[string]'
$summary=[ordered]@{status='RUNNING';runtime='Gesher 0.3.5 portable';mode=$Mode;runId=$runId;productionVersion=$ProductionVersion;previousVersion=$PreviousVersion;productionSha256=(Get-FileHash -LiteralPath $production -Algorithm SHA256).Hash.ToLowerInvariant();checks=@()}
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
    [DllImport("user32.dll",SetLastError=true)] private static extern bool SystemParametersInfo(uint action,uint param,out Rect rect,uint flags);
    public static bool PlaceOnDesktop(IntPtr window) {
        Rect area,outer;
        if(!SystemParametersInfo(0x0030,0,out area,0)||!GetWindowRect(window,out outer))return false;
        int x=area.Left+Math.Max(0,Math.Min(12,area.Right-area.Left-(outer.Right-outer.Left)));
        int y=area.Top+Math.Max(0,Math.Min(12,area.Bottom-area.Top-(outer.Bottom-outer.Top)));
        return SetWindowPos(window,IntPtr.Zero,x,y,0,0,0x0001|0x0004|0x0010);
    }
    public static Rect DesktopWorkArea() {
        Rect a;if(!SystemParametersInfo(0x0030,0,out a,0))throw new InvalidOperationException("Cannot read desktop work area.");
        return a;
    }
    public static string HitWindowAt(int x,int y) {
        Point p=new Point();p.X=x;p.Y=y;IntPtr hit=WindowFromPoint(p);
        return String.Format("hwnd=0x{0:X} class={1} pid={2}",hit.ToInt64(),ClassName(hit),ProcessId(hit));
    }
    public static bool ClientFitsWorkArea(IntPtr window) {
        Rect a;if(!SystemParametersInfo(0x0030,0,out a,0))return false;
        Rect r=ClientScreenBounds(window);
        return r.Left>=a.Left&&r.Top>=a.Top&&r.Right<=a.Right&&r.Bottom<=a.Bottom;
    }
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
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] private static extern IntPtr WindowFromPoint(Point p);
    [DllImport("user32.dll")] private static extern bool IsChild(IntPtr parent,IntPtr child);
    public static bool ForegroundOwned(IntPtr window) {
        IntPtr f=GetForegroundWindow();
        return IsWindow(window)&&(f==window||ProcessId(f)==ProcessId(window)||IsChild(window,f));
    }
    public static bool PointInExactWindow(IntPtr window,int x,int y) {
        Point p=new Point();p.X=x;p.Y=y;
        IntPtr hit=WindowFromPoint(p);
        return hit==window||(hit!=IntPtr.Zero&&IsChild(window,hit));
    }
    public static bool PointOwned(IntPtr window,int x,int y) {
        Point p=new Point();p.X=x;p.Y=y;
        IntPtr hit=WindowFromPoint(p);
        return hit!=IntPtr.Zero&&(hit==window||ProcessId(hit)==ProcessId(window)||IsChild(window,hit));
    }
    [DllImport("user32.dll")] private static extern uint SendInput(uint count, ref Input input, int size);
    [StructLayout(LayoutKind.Sequential)] private struct MouseInput { public int dx, dy; public uint data, flags, time; public UIntPtr extra; }
    [StructLayout(LayoutKind.Sequential)] private struct Input { public uint type; public MouseInput mouse; }
    public static bool OwnedClick(IntPtr window,int x,int y) {
        if (!ForegroundOwned(window)) return false;
        Point p=new Point();p.X=x;p.Y=y;
        IntPtr hit=WindowFromPoint(p);
        if(!PointOwned(window,x,y)||!SetCursorPos(x,y))return false;
        Input i=new Input();i.type=0;i.mouse.flags=0x0002;
        if(SendInput(1,ref i,Marshal.SizeOf(typeof(Input)))!=1)return false;
        i.mouse.flags=0x0004;
        return SendInput(1,ref i,Marshal.SizeOf(typeof(Input)))==1;
    }
    public static bool OwnedWheel(IntPtr window,int x,int y,int delta) {
        if (!ForegroundOwned(window)) return false;
        Point p=new Point(); p.X=x;p.Y=y;
        IntPtr hit=WindowFromPoint(p);
        if (!PointOwned(window,x,y) || !SetCursorPos(x,y)) return false;
        Input i=new Input(); i.type=0;i.mouse.data=unchecked((uint)delta);i.mouse.flags=0x0800;
        return SendInput(1,ref i,Marshal.SizeOf(typeof(Input)))==1;
    }
    [DllImport("psapi.dll",SetLastError=true)] private static extern bool QueryWorkingSet(IntPtr process,IntPtr buffer,uint size);
    public static double[] ResidentPages(IntPtr process) {
        int word=IntPtr.Size;
        int bytes=1024*1024;
        for(int tries=0;tries<8;tries++,bytes*=2) {
            IntPtr buffer=Marshal.AllocHGlobal(bytes);
            try {
                if(!QueryWorkingSet(process,buffer,(uint)bytes)) {
                    int error=Marshal.GetLastWin32Error();
                    if(error==24 || error==122) continue;
                    throw new System.ComponentModel.Win32Exception(error);
                }
                long count=Marshal.ReadIntPtr(buffer).ToInt64();
                if(count<=0 || count>(bytes/word)-1) throw new InvalidOperationException("Invalid working set page count.");
                long privatePages=0; double proportional=0;
                for(int p=1;p<=count;p++) {
                    ulong flags=unchecked((ulong)Marshal.ReadIntPtr(buffer,p*word).ToInt64());
                    bool shareable=(flags&256)!=0;
                    int shares=(int)((flags>>5)&7);
                    if(!shareable) privatePages++;
                    proportional+=1.0/(shareable?Math.Max(1,shares):1);
                }
                return new double[]{count*Environment.SystemPageSize,privatePages*Environment.SystemPageSize,proportional*Environment.SystemPageSize};
            } finally { Marshal.FreeHGlobal(buffer); }
        }
        throw new InvalidOperationException("Working set changed too much to measure.");
    }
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
        # Decorative/accessibility nodes can have no name while the UI is rebuilding.
        try {
            $name=[string]$item.Current.Name
            if ($name.Trim().StartsWith($Prefix, [StringComparison]::Ordinal)) { return $item }
        } catch [Windows.Automation.ElementNotAvailableException] { continue }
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
function Assert-InstalledProduction([string] $ExpectedHash) {
    $installedRoot = Join-Path $gesherProfile 'data\app'
    $packages = @(Get-ChildItem -LiteralPath $installedRoot -Directory | Where-Object { $_.Name -cmatch '^com\.musicupdater\.app-[0-9]+$' })
    if ($packages.Count -ne 1) { throw 'Expected exactly one installed production package.' }
    $apk = Join-Path $packages[0].FullName 'base.apk'
    if ((Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant() -cne $ExpectedHash) {
        throw 'Gesher installed different APK bytes than the verified production release.'
    }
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


$navLabels=@((-join ([char[]](0x5e8,0x5d0,0x5e9,0x5d9))),
    (-join ([char[]](0x5d7,0x5d9,0x5e4,0x5d5,0x5e9))),
    (-join ([char[]](0x5e1,0x5e4,0x5e8,0x5d9,0x5d9,0x5d4))),
    (-join ([char[]](0x5d9,0x5d5,0x5de,0x5df))),
    (-join ([char[]](0x5de,0x5e7,0x5d5,0x5e8,0x5d5,0x5ea))),
    (-join ([char[]](0x5d4,0x5d2,0x5d3,0x5e8,0x5d5,0x5ea))))
$folderLabel=(-join ([char[]](0x5d1,0x5d7,0x5d9,0x5e8,0x5ea,0x20,0x5ea,0x5d9,0x5e7,0x5d9,0x5d9,0x5d4,0x20,0x5dc,0x5e9,0x5de,0x5d9,0x5e8,0x5d4)))
function Wait-Node([IntPtr] $Window,[string] $Name,[switch] $Button,[int] $Seconds=35) {
    $deadline=[DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        try {
            $root=[Windows.Automation.AutomationElement]::FromHandle($Window)
            if ($Button) {
                $node=Find-Button $root $Name '__no_matching_id__'
                if ($null -ne $node -and -not $node.Current.IsOffscreen -and $node.Current.IsEnabled) { return $node }
            } else {
                foreach ($node in $root.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)) {
                    if ($node.Current.Name -ceq $Name -and -not $node.Current.IsOffscreen) { return $node }
                }
            }
        } catch {}
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Native UI control not exposed: $Name"
}
function Capture-Native([IntPtr] $Window,[string] $Name) {
    if ((Capture-Window $Window $Name) -lt 12) { throw "Blank rendered window: $Name" }
    $root=[Windows.Automation.AutomationElement]::FromHandle($Window)
    $nodes=@()
    foreach ($node in $root.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)) {
        try {
            $b=$node.Current.BoundingRectangle
            $nodes+=[ordered]@{name=$node.Current.Name;type=$node.Current.ControlType.ProgrammaticName;offscreen=$node.Current.IsOffscreen;x=$b.X;y=$b.Y;width=$b.Width;height=$b.Height}
        } catch {}
    }
    $nodes | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $evidence ($Name+'-uia.json')) -Encoding UTF8
}
function Resize-Native([int] $Width,[int] $Height) {
    $window=Find-AppWindow 'com.musicupdater.app'
    if (-not [MusicUpdaterSmokeWindow]::ResizeClient($window,$Width,$Height)) { throw 'Resize failed.' }
    $deadline=[DateTime]::UtcNow.AddSeconds(25)
    do {
        $window=Find-AppWindow 'com.musicupdater.app'
        $b=[MusicUpdaterSmokeWindow]::ClientScreenBounds($window)
        if ($b.Right-$b.Left -eq $Width -and $b.Bottom-$b.Top -eq $Height) {
            Start-Sleep -Milliseconds 750
            $null=Wait-Node $window $navLabels[0] -Button
            return $window
        }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Native window did not reach $Width x $Height"
}
function Assert-Nav([IntPtr] $Window,[int] $Width,[int] $Height) {
    $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    if ($client.Right-$client.Left -ne $Width -or $client.Bottom-$client.Top -ne $Height) { throw 'Window size changed unexpectedly.' }
    $right=[double]::PositiveInfinity
    foreach ($label in $navLabels) {
        $node=Wait-Node $Window $label -Button
        $b=$node.Current.BoundingRectangle
        if ($b.Width -lt 30 -or $b.Height -lt 30 -or $b.Left -lt $client.Left-1 -or $b.Right -gt $client.Right+1 -or $b.Top -lt $client.Top-1 -or $b.Bottom -gt $client.Bottom+1 -or $b.Right -gt $right+1) {
            throw "Clipped, overlapping or non-RTL navigation: $label"
        }
        $right=$b.Left
    }
}
function Click-Nav([IntPtr] $Window,[int] $Index) {
    Invoke-Button (Wait-Node $Window $navLabels[$Index] -Button)
    Start-Sleep -Milliseconds 400
    return (Find-AppWindow 'com.musicupdater.app')
}

$script:memoryRows=New-Object 'System.Collections.Generic.List[object]'
$script:scrollRows=New-Object 'System.Collections.Generic.List[object]'
function Save-Memory {
    @($script:memoryRows.ToArray()) | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $evidence 'memory.json') -Encoding UTF8
}
function Sample-Memory([IntPtr] $Window,[string] $Stage,[int] $Limit) {
    $appProcessId=[MusicUpdaterSmokeWindow]::ProcessId($Window)
    $p=Get-Process -Id $appProcessId -ErrorAction Stop
    try {
        $exe=[IO.Path]::GetFullPath((Join-Path $runtime 'dalvikvm.exe'))
        if (-not [string]::Equals([IO.Path]::GetFullPath($p.Path),$exe,[StringComparison]::OrdinalIgnoreCase)) { throw 'Memory sample is not from the owned Gesher app process.' }
        $pages=[MusicUpdaterSmokeWindow]::ResidentPages($p.Handle)
        $row=[ordered]@{utc=[DateTime]::UtcNow.ToString('o');stage=$Stage;pid=$appProcessId;rssMiB=[Math]::Round($pages[0]/1MB,2);privateResidentMiB=[Math]::Round($pages[1]/1MB,2);proportionalResidentEstimateMiB=[Math]::Round($pages[2]/1MB,2);privateCommitMiB=[Math]::Round($p.PrivateMemorySize64/1MB,2);cpuSeconds=$p.TotalProcessorTime.TotalSeconds;limitMiB=$Limit;metric='Windows resident share-count estimate; not Android dumpsys PSS'}
        $row.overBudget=$Limit -gt 0 -and $pages[2] -gt ($Limit*1MB)
        $script:memoryRows.Add($row)
        Save-Memory
        Write-Host ("MEMORY "+($row|ConvertTo-Json -Compress))
    } finally { $p.Dispose() }
}
function Observe-Memory([string] $Stage,[int] $Limit,[int] $Seconds) {
    $deadline=[DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        Sample-Memory (Find-AppWindow 'com.musicupdater.app') $Stage $Limit
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
}
function Scroll-Snapshot([IntPtr] $Window) {
    $root=[Windows.Automation.AutomationElement]::FromHandle($Window)
    $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $result=@{}
    foreach ($node in $root.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)) {
        try {
            $name=$node.Current.Name
            $rect=$node.Current.BoundingRectangle
            if ($node.Current.IsOffscreen -or [string]::IsNullOrWhiteSpace($name) -or $navLabels -contains $name -or $rect.Height -lt 8 -or $rect.Top -lt $client.Top -or $rect.Bottom -gt $client.Bottom-65) { continue }
            # Ignore duplicate labels, which cannot establish a unique moving anchor.
            if ($result.ContainsKey($name)) { $result[$name]=$null } else { $result[$name]=[double]$rect.Top }
        } catch {}
    }
    return $result
}
function Send-WheelSeries([IntPtr] $Window,[int] $Delta,[int] $Count,[double] $XFraction=0.5) {
    $null=[MusicUpdaterSmokeWindow]::SetForegroundWindow($Window)
    Start-Sleep -Milliseconds 200
    $rect=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $x=[int]($rect.Left+($rect.Right-$rect.Left)*$XFraction)
    $y=[int]($rect.Top+($rect.Bottom-$rect.Top)*0.37)
    for ($i=0;$i -lt $Count;$i++) {
        if (-not [MusicUpdaterSmokeWindow]::OwnedWheel($Window,$x,$y,$Delta)) { throw 'Windows refused the wheel input or the target lost ownership.' }
        Start-Sleep -Milliseconds 15
    }
    Start-Sleep -Milliseconds 500
}
function Assert-Scroll([IntPtr] $Window,[string] $Label,[int] $Delta,[int] $Count,[double] $XFraction=0.5) {
    $before=Scroll-Snapshot $Window
    Send-WheelSeries $Window $Delta $Count $XFraction
    $after=Scroll-Snapshot $Window
    $direction=if($Delta -lt 0){-1}else{1}
    $moved=@()
    foreach ($name in $before.Keys) {
        if ($null -eq $before[$name] -or -not $after.ContainsKey($name) -or $null -eq $after[$name]) { continue }
        $distance=$after[$name]-$before[$name]
        if ($distance*$direction -ge 3) { $moved += [ordered]@{label=$name;beforeY=$before[$name];afterY=$after[$name];deltaY=$distance} }
    }
    $row=[ordered]@{label=$Label;delta=$Delta;count=$Count;pointFraction=$XFraction;movedAnchors=$moved;pass=($moved.Count -gt 0)}
    $script:scrollRows.Add($row)
    @($script:scrollRows.ToArray()) | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $evidence 'scroll.json') -Encoding UTF8
    Capture-Native $Window $Label
    if (-not $row.pass) { throw "No real content anchor moved in the expected direction: $Label" }
    Passed $Label
}
function Run-Scroll {
    $failures=@()
    foreach ($size in @(@{w=480;h=640},@{w=800;h=600},@{w=1200;h=720})) {
        $window=Resize-Native $size.w $size.h
        foreach ($screen in @(0,4,5)) {
            # Sources is deliberately long. Home and settings may fit wide
            # layouts, so test those in the compact viewport only.
            if ($screen -ne 4 -and $size.w -ne 480) { continue }
            foreach ($delta in @(120,40,1)) {
                $label="wheel-$($size.w)-screen$screen-delta$delta"
                try {
                    $window=Click-Nav $window 1
                    $window=Click-Nav $window $screen
                    $x=if($size.w -ge 760 -and $screen -eq 4){0.7}else{0.5}
                    $count=[int](120/$delta)
                    Assert-Scroll $window ($label+'-down') (-$delta) $count $x
                    Assert-Scroll $window ($label+'-up') $delta $count $x
                } catch {
                    $failures+=("$label : "+$_.Exception.Message)
                    Write-Warning $failures[-1]
                }
            }
        }
    }
    # A touchpad driver may emit momentum sequences of shrinking deltas. Test
    # the same Win32 path, not a claimed physical gesture/HID injection.
    $window=Resize-Native 480 640
    $window=Click-Nav $window 1
    $window=Click-Nav $window 4
    try {
        $before=Scroll-Snapshot $window
        foreach ($delta in @(40,30,20,15,10,5,3,2,1)) { Send-WheelSeries $window (-$delta) 1 }
        $after=Scroll-Snapshot $window
        $anchors=@($before.Keys | Where-Object { $null -ne $before[$_] -and $after.ContainsKey($_) -and $null -ne $after[$_] -and $after[$_] -lt $before[$_]-3 })
        if ($anchors.Count -eq 0) { throw 'Momentum-style sequence did not move visible content.' }
        Capture-Native $window 'wheel-momentum-sequence'
        Passed 'wheel_momentum_decreasing_delta_sequence'
    } catch { $failures+=($_.Exception.Message) }
    if ($failures.Count -gt 0) { throw ($failures -join '; ') }
    $window=Resize-Native 480 640
    $window=Click-Nav $window 1
    $window=Click-Nav $window 4
    Verify-FineRatio $window 'sources-precision-ratio'
}

function Visible-Nodes([IntPtr] $Window) {
    $root=[Windows.Automation.AutomationElement]::FromHandle($Window)
    foreach($node in $root.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)){
        try{if(-not $node.Current.IsOffscreen -and $node.Current.BoundingRectangle.Width -gt 0 -and $node.Current.BoundingRectangle.Height -gt 0){$node}}catch{}
    }
}
function Click-Element([IntPtr] $Window,$Node){
    $rect=$Node.Current.BoundingRectangle
    if([MusicUpdaterSmokeWindow]::ProcessId([MusicUpdaterSmokeWindow]::GetForegroundWindow()) -ne [MusicUpdaterSmokeWindow]::ProcessId($Window)){$null=[MusicUpdaterSmokeWindow]::SetForegroundWindow($Window)}
    Start-Sleep -Milliseconds 100
    if(-not [MusicUpdaterSmokeWindow]::OwnedClick($Window,[int]($rect.Left+$rect.Width/2),[int]($rect.Top+$rect.Height/2))){throw ('Cannot click owned native element: '+$Node.Current.Name)}
    Start-Sleep -Milliseconds 350
}
function Find-ChoiceButton([IntPtr] $Window,[string] $Field){
    $nodes=@(Visible-Nodes $Window)
    $buttons=@($nodes|Where-Object{$_.Current.ControlType -eq [Windows.Automation.ControlType]::Button -and $_.Current.IsEnabled})
    # The native button exposes "field -- current value" as its content
    # description. The adjacent static label has exactly the field name.
    # Never click the static label instead of the actual control.
    $matching=@($buttons|Where-Object{$_.Current.Name -and $_.Current.Name.StartsWith($Field+' ',[StringComparison]::Ordinal)})
    if($matching.Count -eq 1){return $matching[0]}
    if($matching.Count -gt 1){throw "Ambiguous accessible choice buttons: $Field"}
    # Some UIA bridges expose the button text instead of its description.
    # Only accept a single actual button aligned with this exact field label.
    $labels=@($nodes|Where-Object{$_.Current.Name -ceq $Field -and $_.Current.ControlType -eq [Windows.Automation.ControlType]::Text})
    if($labels.Count -eq 1){
        $b=$labels[0].Current.BoundingRectangle
        $matching=@($buttons|Where-Object{
            $r=$_.Current.BoundingRectangle
            $r.Top -lt $b.Bottom -and $r.Bottom -gt $b.Top -and $r.Right -le $b.Left+4
        })
        if($matching.Count -eq 1){return $matching[0]}
    }
    return $null
}
function Reveal-Node([IntPtr] $Window,[string] $Label,[double] $XFraction=0.5,[int] $Attempts=18){
    for($i=0;$i -le $Attempts;$i++){
        $node=@(Visible-Nodes $Window|Where-Object {$_.Current.Name -ceq $Label}|Select-Object -First 1)
        if($node.Count){return $node[0]}
        Send-WheelSeries $Window -120 2 $XFraction
    }
    throw "Could not reveal real UI control: $Label"
}
function Scroll-Positions([IntPtr] $Window,[double] $MinX=0,[double] $MaxX=1){
    $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $width=$client.Right-$client.Left
    $map=@{}
    foreach($node in @(Visible-Nodes $Window)){
        try{
            $name=$node.Current.Name;$r=$node.Current.BoundingRectangle;$center=$r.Left+$r.Width/2
            if([string]::IsNullOrWhiteSpace($name) -or $navLabels -contains $name -or $r.Height -lt 8 -or $r.Top -lt $client.Top -or $r.Bottom -gt $client.Bottom-65 -or $center -lt $client.Left+$width*$MinX -or $center -gt $client.Left+$width*$MaxX){continue}
            if($map.ContainsKey($name)){$map[$name]=$null}else{$map[$name]=[double]$r.Top}
        }catch{}
    }
    return $map
}
function Get-Shift($Before,$After,[int] $Direction){
    $d=@(foreach($key in $Before.Keys){if($null -ne $Before[$key] -and $After.ContainsKey($key) -and $null -ne $After[$key]){
        $dist=($After[$key]-$Before[$key])*$Direction
        if($dist -ge 3){$dist}
    }})
    if($d.Count -eq 0){return 0.0}
    $sorted=@($d|Sort-Object)
    return [double]$sorted[[int][Math]::Floor($sorted.Count/2)]
}
function Verify-FineRatio([IntPtr] $Window,[string] $Name,[double] $XFraction=0.5,[double] $MinX=0,[double] $MaxX=1){
    # Measure an ordinary notch, reverse it, then compare exactly 120
    # one-unit native packets on the same screen/region.
    $before=Scroll-Positions $Window $MinX $MaxX
    Send-WheelSeries $Window -120 1 $XFraction
    $after=Scroll-Positions $Window $MinX $MaxX
    $coarse=Get-Shift $before $after -1
    if($coarse -lt 3){throw "Coarse wheel did not move $Name"}
    Send-WheelSeries $Window 120 1 $XFraction
    $fineBefore=Scroll-Positions $Window $MinX $MaxX
    Send-WheelSeries $Window -1 120 $XFraction
    $fineAfter=Scroll-Positions $Window $MinX $MaxX
    $fine=Get-Shift $fineBefore $fineAfter -1
    $tolerance=[Math]::Max(3,$coarse*.15)
    $row=[ordered]@{label=$Name;coarsePixels=$coarse;finePixels=$fine;tolerance=$tolerance;pass=([Math]::Abs($fine-$coarse) -le $tolerance)}
    $script:scrollRows.Add($row)
    @($script:scrollRows.ToArray())|ConvertTo-Json -Depth 8|Set-Content -LiteralPath (Join-Path $evidence 'scroll.json') -Encoding UTF8
    Capture-Native $Window ($Name+'-fine')
    if(-not $row.pass){throw "Fractional wheel travel differs from a notch: $Name coarse=$coarse fine=$fine"}
    Send-WheelSeries $Window 1 120 $XFraction
    $reverse=Scroll-Positions $Window $MinX $MaxX
    if((Get-Shift $fineAfter $reverse 1) -lt [Math]::Max(3,$fine-$tolerance)){throw "Reverse fine wheel failed: $Name"}
    Passed ($Name+'_fine_delta_travel_matches_coarse_and_reverses')
}
function Read-RealSettings {
    foreach($file in @(Get-ChildItem -LiteralPath (Join-Path $gesherProfile 'data') -Filter 'settings.xml' -Recurse -File -ErrorAction SilentlyContinue)){
        if($file.FullName -notmatch '[\\/]com\.musicupdater\.app[\\/]shared_prefs[\\/]settings\.xml$'){continue}
        try{
            $doc=New-Object Xml.XmlDocument;$doc.XmlResolver=$null;$doc.LoadXml((Read-Text $file.FullName))
            $json=$doc.SelectSingleNode('/map/string[@name="json"]')
            if($null -ne $json){return ($json.InnerText|ConvertFrom-Json)}
        }catch{}
    }
    return $null
}
function Wait-OwnedChoicePopup([IntPtr] $Window,[string] $Option,[string] $EvidenceName){
    $deadline=[DateTime]::UtcNow.AddSeconds(25)
    $pidOfApp=[MusicUpdaterSmokeWindow]::ProcessId($Window)
    $logPath=Join-Path $gesherProfile 'logs\com.musicupdater.app.log'
    do{
        $log=Read-Text $logPath
        $matches=[regex]::Matches($log,'window "Popup Window" shown as a popup of "[^"]+" at \[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\], hwnd 0x([0-9a-fA-F]+)')
        for($i=$matches.Count-1;$i -ge 0;$i--){
            $match=$matches[$i]
            $popup=[IntPtr][Convert]::ToInt64($match.Groups[5].Value,16)
            if(-not [MusicUpdaterSmokeWindow]::IsWindow($popup) -or [MusicUpdaterSmokeWindow]::VisibleWindows() -notcontains $popup -or [MusicUpdaterSmokeWindow]::ProcessId($popup) -ne $pidOfApp -or [MusicUpdaterSmokeWindow]::GetWindow($popup,4) -ne $Window){continue}
            try{
                # Query the popup's own accessibility provider, never a
                # stale node on the activity window behind the popup.
                $popupNodes=@(Visible-Nodes $popup)
                $nodes=@($popupNodes|Where-Object{$_.Current.Name -ceq $Option -and $_.Current.IsEnabled})
                if($nodes.Count -ne 1){continue}
                $r=$nodes[0].Current.BoundingRectangle
                $a=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
                $p=[MusicUpdaterSmokeWindow]::ClientScreenBounds($popup)
                $left=[int]$match.Groups[1].Value;$top=[int]$match.Groups[2].Value
                $right=[int]$match.Groups[3].Value;$bottom=[int]$match.Groups[4].Value
                # The actual run 49182181733 exposed the List's UIA
                # rectangle (106,128,126,153), while its HWND surface was
                # (742,323,190,217). UIA descendants and the List share
                # the same translated origin; subtracting HWND screen
                # coordinates from a descendant produces nonsense.
                # Locate the unique actual List matching the logged
                # Android frame. Map the option relative to that List.
                $lists=@($popupNodes|Where-Object{
                    if($_.Current.ControlType -ne [Windows.Automation.ControlType]::List){return $false}
                    $q=$_.Current.BoundingRectangle
                    return [Math]::Abs($q.Width-($right-$left)) -le 2 -and [Math]::Abs($q.Height-($bottom-$top)) -le 2 -and $r.Left -ge $q.Left-1 -and $r.Right -le $q.Right+1 -and $r.Top -ge $q.Top-1 -and $r.Bottom -le $q.Bottom+1
                })
                if($lists.Count -ne 1){throw 'Expected one popup List matching the Android frame and containing the option.'}
                $listRect=$lists[0].Current.BoundingRectangle
                $localX=$r.Left+$r.Width/2-$listRect.Left
                $localY=$r.Top+$r.Height/2-$listRect.Top
                $x=[int]($a.Left+$left+$localX)
                $y=[int]($a.Top+$top+$localY)
                $frame=[ordered]@{left=$left;top=$top;right=$right;bottom=$bottom}
                $work=[MusicUpdaterSmokeWindow]::DesktopWorkArea()
                $hit=[MusicUpdaterSmokeWindow]::HitWindowAt($x,$y)
                $e=[ordered]@{workArea=@{left=$work.Left;top=$work.Top;right=$work.Right;bottom=$work.Bottom};hit=$hit;popup=$popup.ToInt64();owner=$Window.ToInt64();option=$Option;uia=@{x=$r.X;y=$r.Y;w=$r.Width;h=$r.Height};androidFrame=$frame;uiaList=@{x=$listRect.X;y=$listRect.Y;w=$listRect.Width;h=$listRect.Height};surface=@{left=$p.Left;top=$p.Top;right=$p.Right;bottom=$p.Bottom};local=@{x=$localX;y=$localY};target=@{x=$x;y=$y}}
                $e|ConvertTo-Json -Depth 5|Set-Content -LiteralPath (Join-Path $evidence ($EvidenceName+'-geometry.json')) -Encoding UTF8
                if($localX -lt 0 -or $localY -lt 0 -or $localX -ge ($right-$left) -or $localY -ge ($bottom-$top)){throw 'Popup option center outside the actual Android frame.'}
                if($x -lt $work.Left -or $x -ge $work.Right -or $y -lt $work.Top -or $y -ge $work.Bottom){throw "Popup target is outside Windows work area: $x,$y; $hit"}
                if(-not [MusicUpdaterSmokeWindow]::PointInExactWindow($popup,$x,$y)){throw "Popup option center is not over its exact native popup HWND: $hit"}
                return [ordered]@{window=$popup;x=$x;y=$y}
            }catch{
                Write-Warning ("Popup geometry not ready: "+$_.Exception.Message)
            }
        }
        Start-Sleep -Milliseconds 300
    }while([DateTime]::UtcNow -lt $deadline)
    throw "Actual owned popup option unavailable: $Option"
}
function Position-AppearanceWindow([IntPtr] $Window){
    # Hosted Windows may open the 1200x720 client at screen y=160.
    # The lower dropdown then lands behind the host taskbar. Move the
    # window, not the Android content or the click coordinates, before
    # opening each dropdown. Preserve the requested viewport dimensions.
    $before=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    if(-not [MusicUpdaterSmokeWindow]::PlaceOnDesktop($Window)){throw 'Cannot position appearance window in desktop work area.'}
    $null=[MusicUpdaterSmokeWindow]::SetForegroundWindow($Window)
    Start-Sleep -Milliseconds 400
    $after=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    $work=[MusicUpdaterSmokeWindow]::DesktopWorkArea()
    if(($before.Right-$before.Left) -ne ($after.Right-$after.Left) -or ($before.Bottom-$before.Top) -ne ($after.Bottom-$after.Top)){throw 'Desktop placement changed appearance viewport dimensions.'}
    Write-Host ("APPEARANCE_DESKTOP_PLACEMENT client="+$after.Left+','+$after.Top+','+$after.Right+','+$after.Bottom+" work="+$work.Left+','+$work.Top+','+$work.Right+','+$work.Bottom)
}
function Choose-VisibleOption([IntPtr] $Window,[string] $Field,[string] $Option,[string] $Key,[string] $Expected,[double] $XFraction=0.5){
    Position-AppearanceWindow $Window
    $node=$null
    for($i=0;$i -lt 18 -and $null -eq $node;$i++){
        $node=Find-ChoiceButton $Window $Field
        if($null -eq $node){Send-WheelSeries $Window -120 2 $XFraction}
    }
    if($null -eq $node){Capture-Native $Window ("choice-"+$Key+"-field-not-found");throw "Setting button not found: $Field"}
    Capture-Native $Window ("choice-"+$Key+"-"+$Expected+"-before")
    Write-Host ("CHOICE_BUTTON "+$Key+" "+$node.Current.Name)
    Invoke-Button $node
    $name="choice-"+$Key+"-"+$Expected
    try{
        $target=Wait-OwnedChoicePopup $Window $Option $name
        $null=Capture-Window $target.window ($name+'-popup')
        if(-not [MusicUpdaterSmokeWindow]::ForegroundOwned($target.window)){
            $null=[MusicUpdaterSmokeWindow]::SetForegroundWindow($target.window)
            Start-Sleep -Milliseconds 200
        }
        if(-not [MusicUpdaterSmokeWindow]::PointInExactWindow($target.window,$target.x,$target.y)){throw 'Popup moved before click.'}
        if(-not [MusicUpdaterSmokeWindow]::OwnedClick($target.window,$target.x,$target.y)){throw 'Native popup click failed.'}
        Write-Host ("POPUP_WIN32_CLICK "+$name+" "+$target.x+","+$target.y)
    }catch{
        Capture-Native $Window ($name+'-popup-failed')
        throw
    }
    $deadline=[DateTime]::UtcNow.AddSeconds(15)
    do{
        $value=Read-RealSettings
        if($null -ne $value -and $value.PSObject.Properties[$Key] -and [string]$value.$Key -ceq $Expected){
            Passed ("appearance_setting_"+$Key+"_"+$Expected)
            Start-Sleep -Milliseconds 750
            return
        }
        Start-Sleep -Milliseconds 250
    }while([DateTime]::UtcNow -lt $deadline)
    $actual=Read-RealSettings
    $window=Find-AppWindow 'com.musicupdater.app'
    Capture-Native $window ($name+'-after-failed')
    $observed=if($null -ne $actual -and $actual.PSObject.Properties[$Key]){[string]$actual.$Key}else{'(not found)'}
    throw "Setting did not persist: $Key=$Expected; observed=$observed"
}
function Read-ProductionDom([string] $Expression,[switch] $Screenshot) {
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
        if($Screenshot){
            if($Mode -ne 'reference'){throw 'CDP screenshot allowed only for isolated old WebView reference.'}
            $request=@{id=1;method='Page.captureScreenshot';params=@{format='png';fromSurface=$true;captureBeyondViewport=$false}}|ConvertTo-Json -Compress -Depth 8
        }else{
            $request = @{ id = 1; method = 'Runtime.evaluate'; params = @{ expression = $Expression; returnByValue = $true; awaitPromise = $true } } |
                ConvertTo-Json -Compress -Depth 8
        }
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
                    if ($message.Length -gt $(if($Screenshot){16777216}else{1048576})) { throw 'The bounded reference response was unexpectedly large.' }
                } while (-not $received.EndOfMessage)
                $reply = [Text.Encoding]::UTF8.GetString($message.ToArray()) | ConvertFrom-Json
            } finally { $message.Dispose() }
            if (-not $reply.PSObject.Properties['id'] -or $reply.id -ne 1) { continue }
            if($Screenshot){
                if($reply.PSObject.Properties['error'] -or -not $reply.result.PSObject.Properties['data']){throw 'Reference WebView compositor capture failed.'}
                return [string]$reply.result.data
            }
            if ($reply.PSObject.Properties['error'] -or $reply.result.PSObject.Properties['exceptionDetails']) {
                throw 'The actual production WebView rejected its read-only appearance inspection.'
            }
            if (-not $reply.result.result.PSObject.Properties['value']) { throw 'The production DOM inspection returned no value.' }
            return $reply.result.result.value
        }
        throw 'The production DOM inspection timed out.'
    } finally { $socket.Dispose(); $cancel.Dispose() }
}


function Wait-SearchSettled([IntPtr] $Window){
    $deadline=[DateTime]::UtcNow.AddSeconds(360);$stable=0;$previous=''
    $startName=-join ([char[]](0x5d7,0x5d9,0x5e4,0x5d5,0x5e9,0x20,0x5d1,0x5de,0x5e7,0x5d5,0x5e8,0x5d5,0x5ea))
    $stopNames=@((-join ([char[]](0x5e2,0x5e6,0x5d9,0x5e8,0x5ea,0x20,0x5d4,0x5d7,0x5d9,0x5e4,0x5d5,0x5e9))),(-join ([char[]](0x5e2,0x5e6,0x5d9,0x5e8,0x5ea,0x20,0x5d1,0x5d3,0x5d9,0x5e7,0x5ea,0x20,0x5e0,0x5e4,0x5d7,0x5d9,0x5dd))))
    $terminalPrefix=(-join ([char[]](0x5e0,0x5de,0x5e6,0x5d0,0x5d5)))+' '
    $lastObservation=''
    do{
        $window=Find-AppWindow 'com.musicupdater.app'
        $start=0;$stop=0;$terminal=@();$complete=$true
        try{
            # Snapshot scalar properties once. UIA elements may be replaced
            # between reads during a real catalog refresh; unnamed decorative
            # controls are valid and must not cause InvokeMethodOnNull.
            foreach($node in @(Visible-Nodes $window)){
                if($null -eq $node){continue}
                $current=$node.Current
                $name=[string]$current.Name
                if([string]::IsNullOrEmpty($name)){continue}
                if($name -ceq $startName -and $current.IsEnabled){$start++}
                if($stopNames -ccontains $name){$stop++}
                if($name.StartsWith($terminalPrefix,[StringComparison]::Ordinal)){$terminal+= $name}
            }
            $lastObservation="start=$start stop=$stop terminal=$($terminal.Count)"
        }catch{
            # A stale/incomplete snapshot is not evidence of completion.
            $complete=$false;$lastObservation=$_.Exception.Message
        }
        if($complete -and $start -gt 0 -and $stop -eq 0 -and $terminal.Count -gt 0){
            $state=$terminal -join '|'
            if($state -ceq $previous){$stable++}else{$stable=1;$previous=$state}
            if($stable -ge 3){Write-Host ('SEARCH_SETTLED '+$state);return $window}
        }else{$stable=0;$previous=''}
        Start-Sleep -Milliseconds 500
    }while([DateTime]::UtcNow -lt $deadline)
    Capture-Native $window 'search-did-not-settle'
    throw "Search never reached a stable terminal UI state. Last observation: $lastObservation"
}
function Reveal-ResultRows([IntPtr] $Window,[double] $XFraction){
    $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
    for($attempt=0;$attempt -lt 35;$attempt++){
        $rows=@(Visible-Nodes $Window|Where-Object{
            try{
                if($null -ne $_){
                    $current=$_.Current
                    $r=$current.BoundingRectangle
                    $name=[string]$current.Name
                    $current.ControlType -eq [Windows.Automation.ControlType]::CheckBox -and $name.StartsWith(((-join ([char[]](0x5d1,0x5d7,0x5d9,0x5e8,0x5ea)))+' '),[StringComparison]::Ordinal) -and $r.Top -gt $client.Top+20 -and $r.Bottom -lt $client.Bottom-85
                }
            }catch{ $false }
        })
        if($rows.Count -ge 2){return}
        Send-WheelSeries $Window -120 2 $XFraction
    }
    Capture-Native $Window 'real-result-rows-not-reached'
    throw 'At least two fully visible song selection rows were not reached.'
}
function Wait-ReferenceReady([string] $Tab=''){
    $deadline=[DateTime]::UtcNow.AddSeconds(60);$last=''
    do{
        try{
            $state=Read-ProductionDom '(()=>({ready:document.readyState,nav:document.querySelectorAll(".bottom-nav [data-tab]").length,active:(document.querySelector(".bottom-nav [data-tab].active")||{}).dataset?.tab||"",width:innerWidth,height:innerHeight,text:document.body?.innerText?.length||0}))()'
            if($state.ready -eq 'complete' -and $state.nav -eq 6 -and $state.text -gt 40 -and $state.width -gt 0 -and ($Tab -eq '' -or $state.active -eq $Tab)){return $state}
            $last=$state|ConvertTo-Json -Compress
        }catch{$last=$_.Exception.Message}
        Start-Sleep -Milliseconds 400
    }while([DateTime]::UtcNow -lt $deadline)
    throw "Original 1.0.38 WebView did not become ready: $last"
}
function Capture-Reference([IntPtr] $Window,[string] $Name){
    # The actual old WebView surface can extend under the host taskbar.
    # Capture its rendered viewport directly from the owned loopback CDP
    # endpoint; this is not a mock, DOM re-render or screenshot of the host.
    $deadline=[DateTime]::UtcNow.AddSeconds(25)
    do{
        $null=Wait-ReferenceReady
        $bytes=[Convert]::FromBase64String((Read-ProductionDom '' -Screenshot))
        $stream=[IO.MemoryStream]::new($bytes)
        $bmp=[Drawing.Bitmap]::new($stream)
        try{
            $colors=New-Object 'System.Collections.Generic.HashSet[int]'
            for($y=0;$y -lt $bmp.Height;$y+=7){for($x=0;$x -lt $bmp.Width;$x+=7){$null=$colors.Add($bmp.GetPixel($x,$y).ToArgb())}}
            if($bmp.Width -gt 100 -and $bmp.Height -gt 100 -and $colors.Count -ge 12){
                [IO.File]::WriteAllBytes((Join-Path $evidence ($Name+'.png')),$bytes)
                $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($Window)
                [ordered]@{capture='actual WebView2 compositor viewport';width=$bmp.Width;height=$bmp.Height;clientWidth=($client.Right-$client.Left);clientHeight=($client.Bottom-$client.Top);hostWorkAreaFits=[MusicUpdaterSmokeWindow]::ClientFitsWorkArea($Window)}|ConvertTo-Json|Set-Content -LiteralPath (Join-Path $evidence ($Name+'-capture.json')) -Encoding UTF8
                return
            }
        }finally{$bmp.Dispose();$stream.Dispose()}
        Start-Sleep -Milliseconds 500
    }while([DateTime]::UtcNow -lt $deadline)
    throw "Original WebView compositor remained blank: $Name"
}
function Reference-ScrollState {
    return (Read-ProductionDom '(()=>{let e=document.elementFromPoint(innerWidth*.5,innerHeight*.37),a=[];for(;e;e=e.parentElement){if(e.scrollHeight>e.clientHeight+2&&/auto|scroll/.test(getComputedStyle(e).overflowY))a.push(e)}let root=document.scrollingElement;if(root&&root.scrollHeight>root.clientHeight+2&&!a.includes(root))a.push(root);return a.map((n,i)=>({id:(n.id||n.className||n.tagName)+"#"+i,top:n.scrollTop,max:n.scrollHeight-n.clientHeight}))})()')
}
function Reference-Travel($Before,$After){
    $distance=0.0
    foreach($x in @($Before)){foreach($y in @($After)){if($x.id -ceq $y.id){$distance+=[double]$y.top-[double]$x.top;break}}}
    return $distance
}

function Run-Interactive {
    $window=Resize-Native 1200 720
    $window=Click-Nav $window 1
    Invoke-Button (Wait-Node $window (-join ([char[]](0x5dc,0x5e4,0x5d9,0x20,0x5e9,0x5dd))) -Button)
    $edit=@(Visible-Nodes $window|Where-Object{$_.Current.ControlType -eq [Windows.Automation.ControlType]::Edit}|Select-Object -First 1)
    if($edit.Count -ne 1){throw 'The actual search form does not expose an editable field.'}
    Click-Element $window $edit[0]
    [System.Windows.Forms.SendKeys]::SendWait('^a')
    [System.Windows.Forms.SendKeys]::SendWait($CatalogQuery)
    Start-Sleep -Milliseconds 300
    Invoke-Button (Wait-Node $window (-join ([char[]](0x5d7,0x5d9,0x5e4,0x5d5,0x5e9,0x20,0x5d1,0x5de,0x5e7,0x5d5,0x5e8,0x5d5,0x5ea))) -Button)
    # This mode launches the real signed app with its own unavailable proxy,
    # not an altered catalog or fake search result. Windows stays connected.
    $deadline=[DateTime]::UtcNow.AddSeconds(180);$row=$null
    do{
        $window=Find-AppWindow 'com.musicupdater.app'
        $row=@(Visible-Nodes $window|Where-Object{
            try{
                if($null -ne $_){
                    $current=$_.Current
                    $name=[string]$current.Name
                    $current.ControlType -eq [Windows.Automation.ControlType]::CheckBox -and $name.StartsWith(((-join ([char[]](0x5d1,0x5d7,0x5d9,0x5e8,0x5ea)))+' '),[StringComparison]::Ordinal)
                }
            }catch{ $false }
        }|Select-Object -First 1)
        if($row.Count -eq 0){$row=$null}else{$row=$row[0]}
        if($null -eq $row){Send-WheelSeries $window -120 1 0.25;Start-Sleep -Milliseconds 700}
    }while($null -eq $row -and [DateTime]::UtcNow -lt $deadline)
    if($null -eq $row){Capture-Native $window 'catalog-search-failed';throw 'No actual catalog result row under isolated unavailable proxy.'}
    Capture-Native $window 'catalog-search-results-proxy-blocked'
    Passed 'bundled_catalog_returns_real_rows_under_unavailable_proxy'
    $window=Wait-SearchSettled $window
    Passed 'catalog_search_reaches_terminal_status_before_scroll'
    Reveal-ResultRows $window .25
    # Reposition the wide results pane near its top; form is independently
    # scrollable and must not jump when the pointer is over results.
    Send-WheelSeries $window 120 2 0.25
    $formBefore=Scroll-Positions $window .55 .98
    Verify-FineRatio $window 'wide-real-search-results' .25 .02 .49
    $formAfter=Scroll-Positions $window .55 .98
    if((Get-Shift $formBefore $formAfter 1) -gt 3 -or (Get-Shift $formBefore $formAfter -1) -gt 3){throw 'Wide result scroll unexpectedly moved the sibling form.'}
    Passed 'wide_search_sibling_pane_remains_stationary'
    # Exercise the same stored actual results in the smaller layout.
    $window=Resize-Native 480 640
    $window=Click-Nav $window 2;$window=Click-Nav $window 1
    Reveal-ResultRows $window .5
    Capture-Native $window 'narrow-real-song-rows-before'
    Verify-FineRatio $window 'narrow-real-search-results'
}
function Run-Appearance {
    # Alternate themes are opt-in. Changes must survive relaunch.
    $window=Resize-Native 1200 720
    Position-AppearanceWindow $window
    $window=Click-Nav $window 5
    Click-Element $window (Reveal-Node $window (-join ([char[]](0x5ea,0x5e6,0x5d5,0x5d2,0x5d4))))
    $themes=@(@{label=(-join ([char[]](0x5d1,0x5d4,0x5d9,0x5e8,0x5d4)));value='light'},@{label=(-join ([char[]](0x5d0,0x5e4,0x5d5,0x5e8,0x20,0x5db,0x5d4,0x5d4)));value='dim'},@{label=(-join ([char[]](0x5db,0x5d4,0x5d4)));value='dark'})
    if($DarkOnly){$themes=@($themes|Where-Object {$_.value -eq 'dark'})}
    foreach($theme in $themes){
        Choose-VisibleOption $window (-join ([char[]](0x5e6,0x5d1,0x5e2,0x20,0x5ea,0x5e6,0x5d5,0x5d2,0x5d4))) $theme.label 'theme' $theme.value
        $window=Find-AppWindow 'com.musicupdater.app'
        foreach($size in @(@{w=480;h=640},@{w=1200;h=720})){
            $window=Resize-Native $size.w $size.h
            Position-AppearanceWindow $window
            for($i=0;$i -lt $navLabels.Count;$i++){
                $window=Click-Nav $window $i
                Assert-Nav $window $size.w $size.h
                Capture-Native $window ("theme-"+$theme.value+"-"+$size.w+"-screen"+$i)
            }
        }
        $window=Click-Nav $window 5
        Click-Element $window (Reveal-Node $window (-join ([char[]](0x5ea,0x5e6,0x5d5,0x5d2,0x5d4))))
    }
    Choose-VisibleOption $window (-join ([char[]](0x5d2,0x5d5,0x5d3,0x5dc,0x20,0x5db,0x5ea,0x5d1))) (-join ([char[]](0x5d2,0x5d3,0x5d5,0x5dc))) 'textScale' '110'
    Choose-VisibleOption $window (-join ([char[]](0x5d2,0x5d5,0x5d3,0x5dc,0x20,0x5ea,0x5e6,0x5d5,0x5d2,0x5d4,0x20,0x5db,0x5dc,0x5dc,0x5d9))) (-join ([char[]](0x5d2,0x5d3,0x5d5,0x5dc))) 'displayScale' '110'
    $window=Find-AppWindow 'com.musicupdater.app'
    Choose-VisibleOption $window (-join ([char[]](0x5e6,0x5e4,0x5d9,0x5e4,0x5d5,0x5ea,0x20,0x5e8,0x5e9,0x5d9,0x5de,0x5d5,0x5ea))) (-join ([char[]](0x5de,0x5e8,0x5d5,0x5d5,0x5d7,0x5ea))) 'listDensity' 'spacious'
    $window=Find-AppWindow 'com.musicupdater.app'
    Capture-Native $window 'appearance-text-display-large'
    Invoke-Gesher @('shutdown') 'interactive-restart' 60
    Invoke-Gesher @('launch','com.musicupdater.app','--window','--detach','--proxy','127.0.0.1:1') 'interactive-relaunch'
    $window=Find-AppWindow 'com.musicupdater.app'
    $null=Wait-Node $window $navLabels[0] -Button
    $settings=Read-RealSettings
    if($null -eq $settings -or $settings.theme -ne 'dark' -or $settings.textScale -ne '110' -or $settings.displayScale -ne '110' -or $settings.listDensity -ne 'spacious'){throw 'Appearance settings were not preserved across restart.'}
    Passed 'theme_text_display_and_list_density_changes_persist'
}
function Click-ReferenceTab([IntPtr] $Window,[string] $Tab){
    $tabs=@('home','search','library','journal','sources','settings')
    $index=[Array]::IndexOf($tabs,$Tab)
    if($index -lt 0){throw "Invalid reference tab: $Tab"}
    $state=Wait-ReferenceReady
    if($state.active -ceq $Tab){return}
    # Use the actual accessible navigation control, including when the
    # WebView child extends beyond the runner's physical work area.
    $button=Wait-Node $Window $navLabels[$index] -Button -Seconds 10
    Invoke-Button $button
    $null=Wait-ReferenceReady $Tab
}
function Run-Reference {
    $tabs=@('home','search','library','journal','sources','settings')
    foreach($size in @(@{w=480;h=640},@{w=800;h=600},@{w=1200;h=720})){
        $window=Find-AppWindow 'com.musicupdater.app'
        if(-not [MusicUpdaterSmokeWindow]::ResizeClient($window,$size.w,$size.h)){throw 'Reference resize failed.'}
        if(-not [MusicUpdaterSmokeWindow]::PlaceOnDesktop($window)){throw 'Could not reposition the reference window inside the runner desktop.'}
        $null=[MusicUpdaterSmokeWindow]::SetForegroundWindow($window)
        Start-Sleep -Seconds 2
        $window=Find-AppWindow 'com.musicupdater.app'
        $null=Wait-ReferenceReady
        $client=[MusicUpdaterSmokeWindow]::ClientScreenBounds($window)
        if($client.Right-$client.Left -ne $size.w -or $client.Bottom-$client.Top -ne $size.h){throw 'Reference window size mismatch.'}
        foreach($tab in $tabs){
            Click-ReferenceTab $window $tab
            Capture-Reference $window ("reference-1.0.38-"+$size.w+"-"+$tab)
            Passed ("reference_render_"+$size.w+"_"+$tab)
        }
        Click-ReferenceTab $window 'sources'
        $before=Reference-ScrollState
        Send-WheelSeries $window -120 1 .5
        $coarse=Reference-Travel $before (Reference-ScrollState)
        Send-WheelSeries $window 120 1 .5
        $fineBefore=Reference-ScrollState
        Send-WheelSeries $window -1 120 .5
        $fineAfter=Reference-ScrollState
        $fine=Reference-Travel $fineBefore $fineAfter
        Send-WheelSeries $window 1 120 .5
        $reverse=Reference-Travel $fineAfter (Reference-ScrollState)
        $row=[ordered]@{label=("reference-1.0.38-"+$size.w);coarsePixels=$coarse;finePixels=$fine;reversePixels=$reverse;pass=($coarse -gt 0 -and $fine -gt 0 -and $reverse -lt 0)}
        $script:scrollRows.Add($row)
        @($script:scrollRows.ToArray())|ConvertTo-Json -Depth 8|Set-Content -LiteralPath (Join-Path $evidence 'scroll.json') -Encoding UTF8
        if(-not $row.pass){throw "Original reference wheel movement was not verified at $($size.w): $($row|ConvertTo-Json -Compress)"}
        Passed ("reference_coarse_fine_reverse_"+$size.w)
    }
}
function Run-Memory {
    foreach ($size in @(@{w=480;h=640;limit=80},@{w=1200;h=720;limit=120})) {
        $window=Resize-Native $size.w $size.h
        $window=Click-Nav $window 0
        Observe-Memory "idle-$($size.w)" $size.limit 30
        for($i=1;$i -lt $navLabels.Count;$i++) {
            $window=Click-Nav $window $i
            Sample-Memory $window "navigation-$($size.w)-$i" $size.limit
        }
        $window=Click-Nav $window 4
        for($i=0;$i -lt 5;$i++) {
            $x=if($size.w -gt 760){0.7}else{0.5}
            Send-WheelSeries $window -40 3 $x
            Sample-Memory $window "scroll-$($size.w)" $size.limit
        }
        $window=Click-Nav $window 0
        Observe-Memory "idle-after-navigation-$($size.w)" $size.limit 30
        Capture-Native $window "memory-home-$($size.w)"
    }
    # User instruction: Windows/Gesher memory is diagnostic, not an Android PSS gate.
    $summary.memoryDiagnosticOnly=$true
    $summary.memorySamples=$script:memoryRows.Count
    $summary.windowsEstimateExceedsAndroidReference=@($script:memoryRows.ToArray()|Where-Object {$_.overBudget}).Count
    if($summary.windowsEstimateExceedsAndroidReference -gt 0){Write-Warning 'Windows resident estimate exceeds Android reference. Informational only; no app optimization or failure gate.'}
    Passed 'windows_memory_measurements_recorded_without_android_budget_gate'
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


function Wait-Destination {
    $deadline=[DateTime]::UtcNow.AddSeconds(35)
    do {
        foreach ($file in (Get-ChildItem -LiteralPath (Join-Path $gesherProfile 'data') -Filter 'settings.xml' -Recurse -File -ErrorAction SilentlyContinue)) {
            if ($file.FullName -notmatch '[\\/]com\.musicupdater\.app[\\/]shared_prefs[\\/]settings\.xml$') { continue }
            try {
                $doc=New-Object Xml.XmlDocument
                $doc.XmlResolver=$null
                $doc.LoadXml((Read-Text $file.FullName))
                $json=$doc.SelectSingleNode('/map/string[@name="json"]')
                if ($null -ne $json) {
                    $settings=$json.InnerText | ConvertFrom-Json
                    if ($settings.treeUri -like 'content://*' -and $settings.treeName -like 'MusicUpdaterSmoke*') {
                        return [ordered]@{path=$file.FullName;uri=$settings.treeUri}
                    }
                }
            } catch {}
        }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw 'Actual app did not persist the selected Windows folder.'
}
try {
    if ($summary.productionSha256 -cne $ProductionHash -or (Get-FileHash -LiteralPath $previous -Algorithm SHA256).Hash.ToLowerInvariant() -cne $PreviousHash) { throw 'Release APK identity mismatch.' }
    Passed 'exact_published_release_apk_hashes'
    $zip=Join-Path $scratch 'gesher-portable.zip'
    if($PrecisionTouchpad){
        # First upstream main commit containing gesher-runtime/gesher#780.
        $summary.runtime='Gesher 3695c534 portable (Precision Touchpad)'
        $bundle=Join-Path $scratch 'setup.zip'
        $uri='https://api.github.com/repos/gesher-runtime/gesher/actions/artifacts/16632607619/zip'
        Invoke-WebRequest -Uri $uri -Headers @{Authorization="Bearer $env:GH_TOKEN"} -OutFile $bundle
        Remove-Item Env:GH_TOKEN
        if((Get-FileHash $bundle).Hash.ToLowerInvariant() -cne 'c2a2d3cb7b19f172ba4bd4ff8a53040880c77431cb8e4e15d14fb76c014cc3bf'){throw 'Unexpected upstream runtime bundle'}
        Expand-Archive -LiteralPath $bundle -DestinationPath "$scratch/setup"
        $portable=@(Get-ChildItem "$scratch/setup" -Recurse -Filter '*-portable.zip')
        if($portable.Count -ne 1){throw 'Expected exactly one portable runtime'}
        Move-Item $portable[0].FullName $zip
        Write-Host "Portable SHA256: $((Get-FileHash $zip).Hash)"
        Passed 'verified_gesher_touchpad_fix_3695c534'
    }else{
    Invoke-WebRequest -UseBasicParsing -Uri 'https://github.com/gesher-runtime/gesher/releases/download/v0.3.5/gesher-0.3.5-portable.zip' -OutFile $zip
    if ((Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant() -cne '0ab17d231c5cbed946e76959893cf0f3964ef8901a971141c4bdfe58f488971e' -or (Get-Item -LiteralPath $zip).Length -ne 146988753) { throw 'Runtime identity mismatch.' }
    Passed 'official_gesher_0_3_5_archive'
    }
    Expand-Archive -LiteralPath $zip -DestinationPath $scratch
    $runtime=Join-Path $scratch 'GesherPortable\App'
    $gesherProfile=Join-Path $scratch 'GesherPortable\Data'
    $env:GESHER_PROFILE=$gesherProfile
    $env:GESHER_ACCESSIBILITY='1'
    $env:GESHER_SHORTCUTS='0'
    $env:GESHER_LOCALES='en-US'
    $env:GESHER_DISPLAY='800x600'
    if($Mode -eq 'reference'){
        $listener=New-Object Net.Sockets.TcpListener([Net.IPAddress]::Loopback,0)
        try{$listener.Start();$script:inspectionPort=$listener.LocalEndpoint.Port}finally{$listener.Stop()}
        $env:GESHER_WEBVIEW_ARGS="$originalWebViewArgs --remote-debugging-address=127.0.0.1 --remote-debugging-port=$($script:inspectionPort)".Trim()
    }
    $currentLocal=Join-Path $scratch 'current.apk'
    $previousLocal=Join-Path $scratch 'previous.apk'
    Copy-Item -LiteralPath $production -Destination $currentLocal
    Copy-Item -LiteralPath $previous -Destination $previousLocal
    if ($Mode -eq 'download') {

        if ([string]::IsNullOrWhiteSpace($CompatibilityApk)) { throw 'Missing isolated compatibility APK.' }
        $compat=Join-Path $scratch 'compatibility.apk'
        Copy-Item -LiteralPath (Resolve-Path -LiteralPath $CompatibilityApk).Path -Destination $compat
        $summary.compatibilitySha256=(Get-FileHash -LiteralPath $compat -Algorithm SHA256).Hash.ToLowerInvariant()
        Invoke-Gesher @('install',$compat) 'compat-install'
        Invoke-Gesher @('launch','com.musicupdater.app.compat','--activity','com.musicupdater.app.CompatibilityActivity','--window','--detach') 'compat-launch'
        $null=Wait-Report 'awaiting_cancel'
        $window=Find-AppWindow 'com.musicupdater.app.compat'
        $dialog=Find-Dialog $window
        $null=Capture-Window ([IntPtr]$dialog.Handle) 'download-folder-cancel'
        Invoke-DialogButton $dialog 2
        $null=Wait-Report 'awaiting_selection'
        Select-FixtureFolder (Find-Dialog $window)
        $deadline=[DateTime]::UtcNow.AddSeconds(240)
        do {
            $window=Find-AppWindow 'com.musicupdater.app.compat'
            Sample-Memory $window 'compat-transfer-and-storage' 0
            $log=Read-Text (Join-Path $gesherProfile 'logs\com.musicupdater.app.compat.log')
            if($log -match 'MU_COMPAT (\{[^\r\n]*"result":"FAIL"[^\r\n]*\})'){throw ('Compatibility fixture failed: '+$Matches[1])}
            if($log -match 'MU_COMPAT (\{[^\r\n]*"stage":"stage1_pass"[^\r\n]*\})'){break}
            Start-Sleep -Milliseconds 350
        } while ([DateTime]::UtcNow -lt $deadline)
        $stage1=Wait-Report 'stage1_pass' 15
        if($stage1.manualUpdate.status -ne 'PASS' -or $stage1.manualUpdate.catalogRequests -ne 2 -or $stage1.manualUpdate.audioRequests -ne 1 -or $stage1.manualUpdate.audioBytesWritten -ne $stage1.manualUpdate.expectedAudioBytes -or $stage1.manualUpdate.audioBytesWritten -le 0 -or -not $stage1.manualUpdate.verifiedReadback -or -not $stage1.manualUpdate.secondRunAvoidsDuplicate -or -not $stage1.manualUpdate.hostnameVerificationRetained -or -not $stage1.manualUpdate.interruptedStagingRecovered -or -not $stage1.manualUpdate.unrelatedCacheFileRetained -or $stage1.manualUpdate.lastAttempt -le 0 -or $stage1.manualUpdate.lastSync -le 0) { throw 'Actual TLS/download/save verification did not pass.' }
        $summary.stage1=$stage1
        $null=Capture-Window $window 'download-stage1'
        Passed 'actual_https_audio_transfer_exact_bytes_readback_and_duplicate_prevention'
        Wait-DurableTreeGrant $stage1.treeUri
        Invoke-Gesher @('shutdown') 'download-restart' 60
        Invoke-Gesher @('launch','com.musicupdater.app.compat','--activity','com.musicupdater.app.CompatibilityActivity','--ez','verify','true','--window','--detach') 'download-relaunch'
        $stage2=Wait-Report 'stage2_pass' 120
        if($stage2.checks -notcontains 'manual_update_timestamp_survives_runtime_restart' -or $stage2.manualUpdate.lastSync -ne $stage1.manualUpdate.lastSync) { throw 'Actual completed download state did not survive restart.' }
        $summary.stage2=$stage2
        $null=Capture-Window (Find-AppWindow 'com.musicupdater.app.compat') 'download-stage2'
        if (@(Get-ChildItem -LiteralPath $fixture -Recurse -File).Count -ne 0) { throw 'Generated fixture files were not cleaned.' }
        Passed 'downloaded_files_hashes_database_and_grants_survive_full_restart'
    } elseif ($Mode -eq 'upgrade') {
        Invoke-Gesher @('install',$previousLocal) 'previous-install'
        Assert-InstalledProduction $PreviousHash
        Invoke-Gesher @('launch','com.musicupdater.app','--window','--detach') 'previous-launch'
        $window=Resize-Native 1200 720
        Invoke-Button (Wait-Node $window $folderLabel -Button)
        Select-FixtureFolder (Find-Dialog $window)
        $saved=Wait-Destination
        Capture-Native $window 'previous-folder-selected'
        Invoke-Gesher @('shutdown') 'previous-shutdown' 60
        $before=(Get-FileHash -LiteralPath $saved.path -Algorithm SHA256).Hash.ToLowerInvariant()
        Invoke-Gesher @('install',$currentLocal) 'current-upgrade'
        Assert-InstalledProduction $summary.productionSha256
        if ((Get-FileHash -LiteralPath $saved.path -Algorithm SHA256).Hash.ToLowerInvariant() -cne $before) { throw 'Update modified durable settings before launch.' }
        Invoke-Gesher @('launch','com.musicupdater.app','--window','--detach') 'upgrade-launch'
        $window=Find-AppWindow 'com.musicupdater.app'
        $null=Wait-Node $window $navLabels[0] -Button
        $after=Wait-Destination
        if ($after.uri -cne $saved.uri) { throw 'Upgrade lost selected destination.' }
        Capture-Native $window 'upgraded-preserved-destination'
        Passed 'same_signer_upgrade_preserves_real_selected_windows_destination'
        Invoke-Gesher @('shutdown') 'upgrade-shutdown' 60
        Invoke-Gesher @('launch','com.musicupdater.app','--window','--detach') 'restart-launch'
        $window=Find-AppWindow 'com.musicupdater.app'
        $null=Wait-Node $window $navLabels[0] -Button
        $again=Wait-Destination
        if ($again.uri -cne $saved.uri) { throw 'Runtime restart lost destination.' }
        Passed 'destination_survives_full_runtime_restart'
    } else {
        Invoke-Gesher @('install',$currentLocal) 'clean-install'
        Assert-InstalledProduction $summary.productionSha256
        if($Mode -eq 'reference'){Passed 'gesher_installed_exact_source_built_reference_apk'}else{Passed 'gesher_admitted_and_installed_exact_permanent_signed_apk'}
        $launchArgs=@('launch','com.musicupdater.app','--window','--detach')
        if($Mode -eq 'interactive'){$launchArgs+=@('--proxy','127.0.0.1:1')}
        Invoke-Gesher $launchArgs 'launch'
        $window=Find-AppWindow 'com.musicupdater.app'
        if($Mode -eq 'reference'){
            if(-not [MusicUpdaterSmokeWindow]::PlaceOnDesktop($window)){throw 'Could not position reference window.'}
            $null=Wait-ReferenceReady
            Capture-Reference $window 'first-ready-reference'
            Passed 'original_reference_webview_ready_and_visible'
        }else{
            $null=Wait-Node $window $navLabels[0] -Button
            Capture-Native $window 'first-frame'
            Passed 'real_native_window_launch_and_accessibility'
        }
        if ($Mode -eq 'scroll') { Run-Scroll } elseif ($Mode -eq 'memory') { Run-Memory } elseif ($Mode -eq 'interactive') { Run-Interactive } elseif ($Mode -eq 'appearance') { Run-Appearance } elseif ($Mode -eq 'reference') { Run-Reference } else {
        $markers=@((-join ([char[]](0x5e2,0x5d3,0x5db,0x5d5,0x5df,0x20,0x5e2,0x5db,0x5e9,0x5d9,0x5d5))),
            (-join ([char[]](0x5dc,0x5e4,0x5d9,0x20,0x5e9,0x5dd))),
            (-join ([char[]](0x5e9,0x5d9,0x5e8,0x5d9,0x5dd,0x20,0x5d1,0x5e1,0x5e4,0x5e8,0x5d9,0x5d9,0x5d4))),
            (-join ([char[]](0x5db,0x5e4,0x5d9,0x5dc,0x5d5,0x5d9,0x5d5,0x5ea))),
            (-join ([char[]](0x5d0,0x5ea,0x5e8,0x5d9,0x20,0x5de,0x5d5,0x5d6,0x5d9,0x5e7,0x5d4))),
            (-join ([char[]](0x5e2,0x5d3,0x5db,0x5d5,0x5e0,0x5d9,0x5dd,0x20,0x5d5,0x5ea,0x5d6,0x5de,0x5d5,0x5df))))
        $names=@('home','search','library','journal','sources','settings')
        foreach ($size in @(@{w=480;h=640},@{w=800;h=600},@{w=1200;h=720})) {
            $window=Resize-Native $size.w $size.h
            Assert-Nav $window $size.w $size.h
            Passed "native_six_navigation_controls_$($size.w)"
            for ($i=0;$i -lt $navLabels.Count;$i++) {
                $window=Click-Nav $window $i
                Capture-Native $window ("native-$($size.w)-"+$names[$i])
                $null=Wait-Node $window $markers[$i]
                Assert-Nav $window $size.w $size.h
                Passed ("native_$($size.w)_"+$names[$i])
                if ($i -eq 1) {
                    Invoke-Button (Wait-Node $window (-join ([char[]](0x5dc,0x5e4,0x5d9,0x20,0x5ea,0x5d0,0x5e8,0x5d9,0x5db,0x5d9,0x5dd))) -Button)
                    $null=Wait-Node $window (-join ([char[]](0x5de,0x5ea,0x5d0,0x5e8,0x5d9,0x5da)))
                    Capture-Native $window "native-$($size.w)-search-dates"
                    Invoke-Button (Wait-Node $window (-join ([char[]](0x5dc,0x5e4,0x5d9,0x20,0x5e9,0x5dd))) -Button)
                    # The redundant label above the field was removed by design.
                    $deadline=[DateTime]::UtcNow.AddSeconds(35)
                    do {
                        $fields=@(Visible-Nodes $window | Where-Object {$_.Current.ControlType -eq [Windows.Automation.ControlType]::Edit -and $_.Current.IsEnabled})
                        if($fields.Count -eq 1){break}
                        Start-Sleep -Milliseconds 250
                    } while([DateTime]::UtcNow -lt $deadline)
                    if($fields.Count -ne 1){throw 'Name-search mode must expose one enabled editable search field.'}
                    Passed "search_modes_$($size.w)"
                }
                if ($i -eq 3) {
                    Invoke-Button (Wait-Node $window (-join ([char[]](0x5e0,0x5db,0x5e9,0x5dc,0x5d5))) -Button)
                    $null=Wait-Node $window (-join ([char[]](0x5d4,0x5d5,0x5e8,0x5d3,0x5d5,0x5ea,0x20,0x5e9,0x5dc,0x5d0,0x20,0x5d4,0x5d5,0x5e9,0x5dc,0x5de,0x5d5)))
                    Capture-Native $window "native-$($size.w)-journal-failed"
                    Invoke-Button (Wait-Node $window (-join ([char[]](0x5e0,0x5d7,0x5e1,0x5de,0x5d5))) -Button)
                    $null=Wait-Node $window (-join ([char[]](0x5e9,0x5d9,0x5e8,0x5d9,0x5dd,0x20,0x5e9,0x5e0,0x5d7,0x5e1,0x5de,0x5d5,0x20,0x5d1,0x5e1,0x5d9,0x5e0,0x5d5,0x5df)))
                    Capture-Native $window "native-$($size.w)-journal-filtered"
                    Invoke-Button (Wait-Node $window (-join ([char[]](0x5db,0x5e4,0x5d9,0x5dc,0x5d5,0x5d9,0x5d5,0x5ea))) -Button)
                    Passed "journal_filters_$($size.w)"
                }
            }
        }
        $window=Click-Nav $window 0
        Invoke-Button (Wait-Node $window $folderLabel -Button)
        $dialog=Find-Dialog $window
        $null=Capture-Window ([IntPtr]$dialog.Handle) 'native-windows-folder-dialog'
        Invoke-DialogButton $dialog 2
        $deadline=[DateTime]::UtcNow.AddSeconds(15)
        while ([MusicUpdaterSmokeWindow]::IsWindow($dialog.Handle) -and [DateTime]::UtcNow -lt $deadline) { Start-Sleep -Milliseconds 150 }
        if ([MusicUpdaterSmokeWindow]::IsWindow($dialog.Handle)) { throw 'Folder cancel failed.' }
        $null=Wait-Node $window $folderLabel -Button
        Passed 'real_windows_folder_picker_cancel'
        }
    }
    $summary.status='PASS'
} catch {
    $summary.status='FAIL'
    $summary.error=$_.Exception.Message
    $failure=$_
    @(($failure|Out-String),$failure.InvocationInfo.PositionMessage,$failure.ScriptStackTrace) | Set-Content -LiteralPath (Join-Path $evidence 'failure.txt') -Encoding UTF8
    Write-Host ("SCRIPT_FAILURE_LOCATION "+$failure.InvocationInfo.PositionMessage)
    Write-Host ("SCRIPT_FAILURE_STACK "+$failure.ScriptStackTrace)
    Write-Error -ErrorRecord $failure -ErrorAction Continue
} finally {
    if ($runtime -and (Test-Path -LiteralPath (Join-Path $runtime 'gesher-app.ps1'))) {
        try { Invoke-Gesher @('shutdown') 'cleanup' 60 } catch { Write-Warning $_ }
    }
    if ($gesherProfile -and (Test-Path -LiteralPath (Join-Path $gesherProfile 'logs'))) {
        Copy-Item -LiteralPath (Join-Path $gesherProfile 'logs') -Destination (Join-Path $evidence 'runtime-logs') -Recurse -Force
    }
    $env:GESHER_WEBVIEW_ARGS=$originalWebViewArgs
    Save-Summary
}
if ($summary.status -ne 'PASS') { exit 1 }
