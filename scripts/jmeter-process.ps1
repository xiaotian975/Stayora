# Shared native process launch for Windows PowerShell 5.1 and PowerShell 7.
function Write-JMeterProperties {
    param([hashtable]$Properties, [string]$File)
    $lines = foreach ($key in @($Properties.Keys | Sort-Object)) {
        $value = [string]$Properties[$key]
        $escaped = [Text.StringBuilder]::new()
        foreach ($character in $value.ToCharArray()) {
            $number = [int]$character
            if ($character -eq '\') { $null = $escaped.Append('\\') }
            elseif ($number -le 32 -or $number -gt 126) { $null = $escaped.Append(('\u{0:x4}' -f $number)) }
            else { $null = $escaped.Append($character) }
        }
        "$key=$escaped"
    }
    [IO.File]::WriteAllLines($File,[string[]]$lines,[Text.Encoding]::ASCII)
}

function Start-JMeterProcess {
    param([string]$Java, [string[]]$JvmArguments, [string]$Directory, [string]$OutputFile, [string]$ErrorFile)
    $quoted = foreach ($value in $JvmArguments) {
        # Windows CommandLineToArgvW quoting, including paths containing spaces.
        $escaped = [regex]::Replace($value, '(\\*)"', '$1$1\"')
        $escaped = [regex]::Replace($escaped, '(\\+)$', '$1$1')
        '"' + $escaped + '"'
    }
    $process = Start-Process -FilePath $Java -ArgumentList ($quoted -join ' ') -WorkingDirectory $Directory `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $OutputFile -RedirectStandardError $ErrorFile
    # Keep the process handle open so ExitCode remains available after WaitForExit in PS 5.1.
    $null = $process.Handle
    $process
}
