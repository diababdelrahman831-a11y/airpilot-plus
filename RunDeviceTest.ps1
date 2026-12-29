param(
 [Parameter(Mandatory)][ValidateSet('Cycles','Open30','Lock30','Open10','Call','Bluetooth','Settings','BeforeBoot','AfterBoot')][string]$Case,
 [switch]$CollectOnly
)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$adb="$root\platform-tools\adb.exe"
$serial='RFCTA0BNFKV'
$target="/data/local/tmp/plus-output-$Case.txt"
$evidence=New-Item -Type Directory -Force "$root\Delivery\evidence"
function Invoke-PhoneShell([string]$Command){
 $result=& $adb -s $serial shell $Command
 if($LASTEXITCODE){throw 'USB unavailable. Use -CollectOnly with the same case after reconnecting.'}
 $result
}
if(!$CollectOnly){
 if($Case -in 'Open10','Open30','Lock30','Call','Bluetooth'){
  $active=Invoke-PhoneShell 'dumpsys activity services io.airpilot.android.plus | grep AgentForegroundService || true'
  if(!$active){throw 'No real Plus session detected'}
  $events=Invoke-PhoneShell 'logcat -b main -d -v epoch -s PlusSession:I'
  $last=($events | Select-String 'minutes=' | Select-Object -Last 1).Line
  if($Case -eq 'Open10' -and $last -notmatch 'minutes=10 '){throw 'Duration must be 10 min'}
  if($Case -in 'Open30','Lock30' -and $last -notmatch 'minutes=30 '){throw 'Duration must be 30 min'}
  if($Case -eq 'Lock30' -and $last -notmatch 'stopOnLock=false'){throw 'Stop on lock is enabled'}
 }
 $file="$root\Delivery\device-test.sh"
 [IO.File]::WriteAllText($file,([IO.File]::ReadAllText("$PSScriptRoot\device-test.sh").Replace("`r`n","`n")))
 & $adb -s $serial push $file /data/local/tmp/plus-test.sh
 if($LASTEXITCODE){throw 'Cannot upload test'}
 Invoke-PhoneShell "nohup sh /data/local/tmp/plus-test.sh $Case >$target 2>&1 </dev/null &"
 Start-Sleep 2
}
$dir=Invoke-PhoneShell "head -1 $target"
if($dir -notmatch "^/data/local/tmp/plus-$Case-[0-9]+$"){throw 'No test directory'}
$timer=[Diagnostics.Stopwatch]::StartNew()
while((Invoke-PhoneShell "if [ -f $dir/finished.txt ]; then echo done; else echo waiting; fi") -ne 'done'){
 if($timer.Elapsed.TotalMinutes -gt 33){throw 'Test did not finish, inspect the phone'}
 Start-Sleep 10
}
& $adb -s $serial pull $dir $evidence.FullName
if($LASTEXITCODE){throw 'Evidence pull failed'}
Write-Output "Captured evidence in $dir. Check the timeline, route, service and power data before judging the result."
