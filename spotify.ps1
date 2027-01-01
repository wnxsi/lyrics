[Console]::OutputEncoding = [Text.Encoding]::UTF8
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await($op, $type) { $t = $asTask.MakeGenericMethod($type).Invoke($null, @($op)); $t.Wait() | Out-Null; $t.Result }
$Manager = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime]
$Props = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties,Windows.Media.Control,ContentType=WindowsRuntime]
$mgr = Await ($Manager::RequestAsync()) $Manager
while ($true) {
  $line = ""
  $s = $mgr.GetSessions() | Where-Object { $_.SourceAppUserModelId -like '*Spotify*' } | Select-Object -First 1
  if ($s) {
    $p = Await ($s.TryGetMediaPropertiesAsync()) $Props
    $tl = $s.GetTimelineProperties()
    $playing = $s.GetPlaybackInfo().PlaybackStatus -eq 'Playing'
    $pos = $tl.Position.TotalMilliseconds
    if ($playing) { $pos += ([DateTimeOffset]::Now - $tl.LastUpdatedTime).TotalMilliseconds }
    $line = $p.Title, $p.Artist, [long]$pos, [long]$tl.EndTime.TotalMilliseconds, $playing -join "`t"
  }
  [Console]::Out.WriteLine($line)
  Start-Sleep -Milliseconds 500
}
