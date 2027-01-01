param(
    [Parameter(Mandatory = $true)]
    [string]$Path
)

# Makes per-user MSI updates safe when the app is installed on a secondary NTFS drive (e.g. D:\ or E:\).
#
# Windows Installer creates <Drive>:\Config.Msi\*.rbf rollback backups and calls SetFileSecurity on every one.
# A non-elevated per-user install lacks WRITE_DAC there (and may be facing a Config.Msi left by an earlier
# elevated or failed install), producing repeated Error 1926 ("Could not set file security ... Error: 5").
# The DISABLEROLLBACK/MSIFASTINSTALL properties alone did not prevent this during a major upgrade, because
# the old package's removal still creates rollback backups. Clearing bit 3 of the Summary Information Word
# Count makes Windows show UAC and run the installer elevated, where SetFileSecurity succeeds. The updater
# also starts msiexec with the RunAs verb for the same reason. DISABLEROLLBACK=1 is kept as a second guard
# against rollback-file creation, and MSIFASTINSTALL=7 skips the unnecessary restore point and extra work.
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
    throw "MSI not found: $Path"
}

# MsiGetSummaryInformation/MsiSummaryInfoSetProperty/MsiSummaryInfoPersist have no simple COM wrapper in
# WindowsInstaller.Installer (the COM SummaryInformation property is read-only without an update count), so
# call msi.dll directly. Bit 3 (8) of PID_WORDCOUNT means "elevated privileges are not required"; clearing it
# allows Windows Installer to prompt for elevation.
if (-not ('PrismMsiSummary' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class PrismMsiSummary {
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    public static extern uint MsiOpenDatabase(string path, IntPtr persist, out int db);
    [DllImport("msi.dll")]
    public static extern uint MsiDatabaseCommit(int db);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    public static extern uint MsiGetSummaryInformation(int db, string path, int updateCount, out int si);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    public static extern uint MsiSummaryInfoGetProperty(int si, int pid, out int type, out int value, out long ft, System.Text.StringBuilder sval, ref int len);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    public static extern uint MsiSummaryInfoSetProperty(int si, int pid, int type, int value, ref long ft, string sval);
    [DllImport("msi.dll")]
    public static extern uint MsiSummaryInfoPersist(int si);
    [DllImport("msi.dll")]
    public static extern uint MsiCloseHandle(int h);
}
'@
}

function Read-MsiWordCount([int]$summary) {
    $type = 0; $value = 0; $ft = [long]0; $len = 0
    $buf = New-Object System.Text.StringBuilder 256
    $rc = [PrismMsiSummary]::MsiSummaryInfoGetProperty($summary, 15, [ref]$type, [ref]$value, [ref]$ft, $buf, [ref]$len)
    if ($rc -ne 0) { throw "MsiSummaryInfoGetProperty failed (error $rc)" }
    return $value
}

function Set-MsiElevationRequired([string]$file) {
    $db = 0
    $rc = [PrismMsiSummary]::MsiOpenDatabase($file, [IntPtr]2, [ref]$db)
    if ($rc -ne 0) { throw "MsiOpenDatabase failed (error $rc)" }
    try {
        # First read the summary information without an update count: opening it for update and closing it
        # without persisting clears the summary stream, so an already-patched package must be left untouched.
        $si = 0
        try {
            $rc = [PrismMsiSummary]::MsiGetSummaryInformation($db, $null, 0, [ref]$si)
            if ($rc -ne 0) { throw "MsiGetSummaryInformation failed (error $rc)" }
            $wordCount = Read-MsiWordCount $si
        } finally {
            if ($si -ne 0) { [PrismMsiSummary]::MsiCloseHandle($si) | Out-Null }
        }
        if (($wordCount -band 8) -eq 0) { return }

        $si = 0
        try {
            $rc = [PrismMsiSummary]::MsiGetSummaryInformation($db, $null, 1, [ref]$si)
            if ($rc -ne 0) { throw "MsiGetSummaryInformation failed (error $rc)" }
            $type = 0; $value = 0; $ft = [long]0; $len = 0
            $buf = New-Object System.Text.StringBuilder 256
            $rc = [PrismMsiSummary]::MsiSummaryInfoGetProperty($si, 15, [ref]$type, [ref]$value, [ref]$ft, $buf, [ref]$len)
            if ($rc -ne 0) { throw "MsiSummaryInfoGetProperty failed (error $rc)" }
            $required = $value -band (-bnot 8)
            $rc = [PrismMsiSummary]::MsiSummaryInfoSetProperty($si, 15, $type, $required, [ref]$ft, $null)
            if ($rc -ne 0) { throw "MsiSummaryInfoSetProperty failed (error $rc)" }
            $rc = [PrismMsiSummary]::MsiSummaryInfoPersist($si)
            if ($rc -ne 0) { throw "MsiSummaryInfoPersist failed (error $rc)" }
            $rc = [PrismMsiSummary]::MsiDatabaseCommit($db)
            if ($rc -ne 0) { throw "MsiDatabaseCommit failed (error $rc)" }
            if (((Read-MsiWordCount $si) -band 8) -ne 0) {
                throw "MSI Word Count still marks elevation not required"
            }
        } finally {
            if ($si -ne 0) { [PrismMsiSummary]::MsiCloseHandle($si) | Out-Null }
        }
    } finally {
        if ($db -ne 0) { [PrismMsiSummary]::MsiCloseHandle($db) | Out-Null }
    }
}

function Open-MsiDatabase([string]$file, [int]$mode) {
    $installer = New-Object -ComObject WindowsInstaller.Installer
    $database = $installer.GetType().InvokeMember(
        'OpenDatabase', 'InvokeMethod', $null, $installer, @($file, $mode)
    )
    return @{ Installer = $installer; Database = $database }
}

function Get-MsiProperty($database, [string]$name) {
    $view = $database.GetType().InvokeMember(
        'OpenView', 'InvokeMethod', $null, $database,
        @("SELECT ``Value`` FROM ``Property`` WHERE ``Property`` = '$name'")
    )
    try {
        $view.GetType().InvokeMember('Execute', 'InvokeMethod', $null, $view, $null) | Out-Null
        $record = $view.GetType().InvokeMember('Fetch', 'InvokeMethod', $null, $view, $null)
        if ($null -eq $record) { return $null }
        return $record.GetType().InvokeMember('StringData', 'GetProperty', $null, $record, @(1))
    } finally {
        $view.GetType().InvokeMember('Close', 'InvokeMethod', $null, $view, $null) | Out-Null
    }
}

function Set-MsiProperty($database, [string]$name, [string]$value) {
    $current = Get-MsiProperty $database $name
    if ($null -eq $current) {
        $sql = "INSERT INTO ``Property`` (``Property``, ``Value``) VALUES ('$name', '$value')"
    } elseif ($current -eq $value) {
        return
    } else {
        $sql = "UPDATE ``Property`` SET ``Value`` = '$value' WHERE ``Property`` = '$name'"
    }
    $view = $database.GetType().InvokeMember(
        'OpenView', 'InvokeMethod', $null, $database, @($sql)
    )
    try {
        $view.GetType().InvokeMember('Execute', 'InvokeMethod', $null, $view, $null) | Out-Null
    } finally {
        $view.GetType().InvokeMember('Close', 'InvokeMethod', $null, $view, $null) | Out-Null
    }
}

$opened = Open-MsiDatabase $Path 1
$db = $opened.Database
try {
    Set-MsiProperty $db 'DISABLEROLLBACK' '1'
    Set-MsiProperty $db 'MSIFASTINSTALL' '7'
    $db.GetType().InvokeMember('Commit', 'InvokeMethod', $null, $db, $null) | Out-Null
    # Verify the persisted properties on the still-open database (Windows Installer locks the file until its COM
    # objects are released, so a second OpenDatabase in this process would be refused).
    $rollback = Get-MsiProperty $db 'DISABLEROLLBACK'
    $fast = Get-MsiProperty $db 'MSIFASTINSTALL'
    if ($rollback -ne '1' -or $fast -ne '7') {
        throw "MSI properties were not persisted (DISABLEROLLBACK=$rollback, MSIFASTINSTALL=$fast)"
    }
} finally {
    [Runtime.InteropServices.Marshal]::ReleaseComObject($db) | Out-Null
    [Runtime.InteropServices.Marshal]::ReleaseComObject($opened.Installer) | Out-Null
}
[GC]::Collect()
[GC]::WaitForPendingFinalizers()
Set-MsiElevationRequired $Path
Write-Host "Patched MSI: elevation required, DISABLEROLLBACK=1, MSIFASTINSTALL=7 ($Path)"
