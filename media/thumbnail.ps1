param([string]$Video, [string]$OutputFile)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$fileType = [Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime]
$thumbType = [Windows.Storage.FileProperties.StorageItemThumbnail,Windows.Storage,ContentType=WindowsRuntime]
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() |
    Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.IsGenericMethod -and $_.GetGenericArguments().Count -eq 1 } |
    Select-Object -First 1
function Wait-Result($Operation, $ResultType) {
    $task = $asTask.MakeGenericMethod($ResultType).Invoke($null, @($Operation))
    $task.GetAwaiter().GetResult()
}
$file = Wait-Result ($fileType::GetFileFromPathAsync($Video)) $fileType
$thumb = Wait-Result ($file.GetThumbnailAsync([Windows.Storage.FileProperties.ThumbnailMode]::VideosView, 480)) $thumbType
if (!$thumb -or $thumb.Type.ToString() -ne 'Image') { exit 1 }
$source = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($thumb)
$dest = [IO.File]::Create($OutputFile)
try { $source.CopyTo($dest) }
finally { $dest.Dispose(); $source.Dispose(); $thumb.Dispose() }
