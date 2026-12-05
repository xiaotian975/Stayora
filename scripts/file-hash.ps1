# Use the runtime cryptography API so nested Windows PowerShell scripts do not depend on module-exported functions.
function Get-StayoraFileHash {
    param(
        [Parameter(Mandatory=$true)][string]$LiteralPath,
        [ValidateSet('SHA256','SHA512')][string]$Algorithm='SHA256'
    )
    $resolved=$ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($LiteralPath)
    $digest=if($Algorithm -eq 'SHA512'){[Security.Cryptography.SHA512]::Create()}else{[Security.Cryptography.SHA256]::Create()}
    $stream=$null
    try {
        $stream=[IO.File]::OpenRead($resolved)
        $hex=[BitConverter]::ToString($digest.ComputeHash($stream)).Replace('-','')
        [pscustomobject]@{Algorithm=$Algorithm;Hash=$hex;Path=$resolved}
    } finally {
        if($stream){$stream.Dispose()}
        $digest.Dispose()
    }
}
