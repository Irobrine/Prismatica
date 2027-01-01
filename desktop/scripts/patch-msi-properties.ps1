param(
    [Parameter(Mandatory = $true)]
    [string]$Path
)

# Adds Windows Installer properties that make per-user MSI updates safe when the app is installed on a
# secondary NTFS drive (e.g. D:\ or E:\). Without disabling rollback, Windows Installer creates
# <Drive>:\Config.Msi\*.rbf rollback backups and calls SetFileSecurity on every one; a non-elevated
# per-user install lacks WRITE_DAC on the secondary drive's root ACL, producing repeated Error 1926
# ("Could not set file security ... Error: 5"). DISABLEROLLBACK=1 avoids Config.Msi entirely, and
# MSIFASTINSTALL=7 also skips the unnecessary restore point and extra costing/progress work.
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
    throw "MSI not found: $Path"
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
