$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$tools="$root\sdk\build-tools\37.0.0"
$jar="$root\sdk\platforms\android-37.0\android.jar"
$src="$PSScriptRoot\SpeakerPlus"
$out="$root\Delivery"
$work=New-Item -ItemType Directory -Force "$src\build"
function Invoke-SpeakerBuild { $exe,$params=$args; & $exe @params; if($LASTEXITCODE){throw $exe} }
Push-Location $work
try{
 New-Item -ItemType Directory -Force classes | Out-Null
 Invoke-SpeakerBuild javac -encoding UTF-8 -source 8 -target 8 -cp $jar -d classes "$src\Route.java"
 Invoke-SpeakerBuild jar cf app.jar -C classes .
 Invoke-SpeakerBuild "$tools\d8.bat" --lib $jar --min-api 31 app.jar
 Invoke-SpeakerBuild "$tools\aapt.exe" package -f -M "$src\AndroidManifest.xml" -I $jar -F raw.apk
 Invoke-SpeakerBuild "$tools\aapt.exe" add raw.apk classes.dex
 Invoke-SpeakerBuild "$tools\zipalign.exe" -f 4 raw.apk aligned.apk
 Invoke-SpeakerBuild "$tools\apksigner.bat" sign --ks $env:AIRPILOT_KEYSTORE --ks-pass env:AIRPILOT_KEYSTORE_PASSWORD --out "$out\Speaker-Plus.apk" aligned.apk
 Invoke-SpeakerBuild "$tools\apksigner.bat" verify --print-certs "$out\Speaker-Plus.apk"
}finally{Pop-Location}
