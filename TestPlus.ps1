param([ValidateSet('Cycles','Open30','Lock30','Open10','Call','Bluetooth','Reboot','Settings','Snapshot')][string]$Case='Snapshot',
      [string]$Serial='RFCTA0BNFKV',[int]$ObserveSeconds=90)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$adb="$root\platform-tools\adb.exe"
$pkg='io.airpilot.android.plus'
$route='local.skydive.routeplus'
$activity="$pkg/io.airpilot.android.ui.MainActivity"
$oldStay=$null
$folder="$root\Delivery\evidence\$(Get-Date -Format yyyyMMdd-HHmmss)-$Case"
New-Item -Type Directory -Force $folder | Out-Null
Write-Output $folder
function Read-Phone([string]$cmd){
 $result=& $adb -s $Serial shell $cmd
 if($LASTEXITCODE){throw "Device command failed: $cmd"}
 $result
}
function Save-State([string]$label){
 $base="$folder\$label"
 Read-Phone "date; cat /proc/uptime; dumpsys battery; dumpsys batterystats $pkg | grep -E 'Time on battery|CPU:|measured charge|Not supported|$pkg'; dumpsys power | grep mWakefulness=; dumpsys deviceidle | grep mState=" > "$base-power.txt"
 Read-Phone "dumpsys audio" > "$base-audio.txt"
 Read-Phone "dumpsys activity services $pkg; dumpsys activity services $route" > "$base-services.txt"
 Read-Phone "dumpsys media.audio_policy | grep -E 'uid $uid; State|Port ID: .*AUDIO_DEVICE_OUT_(SPEAKER|EARPIECE|BLUETOOTH|WIRED)' || true" > "$base-policy.txt"
 Read-Phone 'logcat -b main -d -v epoch -s PlusSession:I PlusRoute:I PlusTest:I' > "$base-logcat.txt"
}
function Get-Sample([string]$phase){
 $r=(Read-Phone ('date; cat /proc/uptime; echo helper=$(pidof local.skydive.routeplus); dumpsys activity services io.airpilot.android.plus | grep "ServiceRecord.*AgentForegroundService" | head -1; dumpsys audio | grep -E "^    pid: .*device: AudioDeviceAttributes|Applied Preferred communication device|^  session:.*pack:io.airpilot.android.plus|AudioPlaybackConfiguration .*pid:UID/|Actual mode|Mode owner:" | cut -c1-275; dumpsys window policy | grep "showing="; dumpsys power | grep "mWakefulness="; dumpsys battery | grep -E "level:|Charge counter:|temperature:"' -replace 'UID/',"$uid/")) -join "`n"
 $now=Get-Date -Format o
 Add-Content "$folder\samples.txt" "$now $phase`n$r"
 $id=[regex]::Match($r,'helper=(\d+)').Groups[1].Value
 $s=[pscustomobject]@{time=$now;phase=$phase;service=[regex]::Match($r,'ServiceRecord\{(\w+)').Groups[1].Value;helper=$id;claimed=[bool]($id -and $r -match "pid: $id device: .*type:speaker");speaker=($r -match 'Applied Preferred .*type:speaker');mic=($r -match 'pack:io.airpilot.android.plus.*silenced:false');locked=($r -match 'showing=true');awake=($r -match 'mWakefulness=Awake')}
 $s|Export-Csv "$folder\samples.csv" -Append
 $s
}
function Open-Plus {
 Read-Phone "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $activity" | Add-Content "$folder\launch.txt"
 Start-Sleep -Milliseconds 900
}
$uid=((& $adb -s $Serial shell pm list packages -U $pkg) -replace '.*uid:','').Trim()
if($uid -notmatch '^\d+$'){throw 'Plus missing'}
Read-Phone "log -t PlusTest BEGIN-$Case"
Save-State 'before'
try{
 $s=Get-Sample 'initial'
 if($Case -eq 'Cycles'){
  if($s.service -or $s.locked){throw 'Requires unlocked phone and no ongoing session'}
  Read-Phone 'input keyevent KEYCODE_HOME'
  Start-Sleep 1
  foreach($n in 1..5){
   Read-Phone "log -t PlusTest cycle-$n"
   Open-Plus
   $up=Get-Sample "open-$n"
   Save-State "open-$n"
   Read-Phone 'input keyevent KEYCODE_HOME'
   Start-Sleep 1
   $down=Get-Sample "home-$n"
   Save-State "home-$n"
   if(!$up.claimed -or !$up.speaker -or $down.claimed -or $down.service){throw "Cycle $n failed"}
  }
 }elseif($Case -eq 'Reboot'){
  if($s.service -or (Read-Phone 'dumpsys media.audio_policy | grep "State: Active" || true')){throw 'Active phone work'}
  & $adb -s $Serial reboot
  Start-Sleep 15
  & $adb -s $Serial wait-for-device
  $watch=[Diagnostics.Stopwatch]::StartNew()
  do{Start-Sleep 5;$boot=Read-Phone 'logcat -b main -d -s PlusRoute:I'}until(($boot -match 'boot ready') -or $watch.Elapsed.TotalMinutes -gt 8)
  if((Get-Sample 'reboot').service){throw 'Unexpected session'}
  if(!($boot -match 'boot ready')){throw 'No boot event recorded'}
 }elseif($Case -in 'Open10','Open30','Lock30','Call','Bluetooth'){
  if(!$s.service){throw 'Start a real Plus session before monitoring'}
  $watch=[Diagnostics.Stopwatch]::StartNew()
  $stamp=(Read-Phone 'logcat -b main -d -v epoch -s PlusSession:I' | Select-String 'start scheduled=' | Select-Object -Last 1)
  if(!$stamp -or $stamp.Line -notmatch '^\s*(\d+)\.(\d{3})'){throw 'No session start event'}
  $startMs=[long]$Matches[1]*1000+[long]$Matches[2]
  $elapsedAtStart=([long](Read-Phone 'date +%s%3N')-$startMs)/1000.0
  if($Case -eq 'Lock30' -and $elapsedAtStart -gt 120){throw 'Session already passed lock point'}
  if($Case -in 'Open30','Open10'){
   $oldStay=Read-Phone 'settings get global stay_on_while_plugged_in'
   if($oldStay -notmatch '^\d+$'){throw 'Cannot determine current stay-awake settings'}
   $oldStay | Set-Content "$folder\previous-stay.txt"
   Read-Phone "settings put global stay_on_while_plugged_in $([int]$oldStay -bor 2)"
  }
  if($Case -in 'Call','Bluetooth'){$elapsedAtStart=0}
  $lockSent=$false
  $duration=switch($Case){'Open10'{600};'Open30'{1800};'Lock30'{1800};default{$ObserveSeconds}}
  do{
   $seconds=[math]::Floor($elapsedAtStart+$watch.Elapsed.TotalSeconds)
   if($Case -eq 'Lock30' -and !$lockSent -and $seconds -ge 120){
     Read-Phone 'log -t PlusTest locking; input keyevent KEYCODE_SLEEP'
     $lockSent=$true
   }
   $row=Get-Sample "$seconds"
   if($row.service -ne $s.service){break}
   Start-Sleep -Seconds $(if($seconds -lt 125 -or $seconds -gt $duration-15){1}else{9})
  }while($seconds -lt $duration+12)
 }elseif($Case -eq 'Settings'){Open-Plus;Start-Sleep $ObserveSeconds}
}finally{
 if($null -ne $oldStay){Read-Phone "settings put global stay_on_while_plugged_in $oldStay"}
 Read-Phone "log -t PlusTest END-$Case"
 Save-State 'after'
}
