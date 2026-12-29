param([switch]$Install)
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
$root=Split-Path $PSScriptRoot
$env:JAVA_HOME="$root\speaker\jdk17.0.21_1"
$env:ANDROID_HOME="$root\sdk"
$env:Path="$env:JAVA_HOME\bin;$env:Path"
$vault="$env:LOCALAPPDATA\AirPilotPlusSigning"
New-Item -Type Directory -Force $vault | Out-Null
$env:AIRPILOT_KEYSTORE="$vault\plus.p12"
$env:AIRPILOT_KEY_ALIAS="plus"
if(!(Test-Path "$vault\password.xml")){
 if(Test-Path $env:AIRPILOT_KEYSTORE){throw 'Missing signing credentials'}
 ConvertTo-SecureString ([Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))) -AsPlainText -Force | Export-Clixml "$vault\password.xml"
}
$env:AIRPILOT_KEYSTORE_PASSWORD=[Net.NetworkCredential]::new('',(Import-Clixml "$vault\password.xml")).Password
$env:AIRPILOT_KEY_PASSWORD=$env:AIRPILOT_KEYSTORE_PASSWORD
try{
 if(!(Test-Path $env:AIRPILOT_KEYSTORE)){
  keytool -genkeypair -keystore $env:AIRPILOT_KEYSTORE -alias plus -keyalg RSA -keysize 3072 -validity 10000 -storepass:env AIRPILOT_KEYSTORE_PASSWORD -dname "CN=AirPilot Plus Local"
  if($LASTEXITCODE){throw 'Key generation failed'}
 }
 .\gradlew.bat :app:assembleRelease --max-workers=2 "-Pkotlin.compiler.execution.strategy=in-process" --console=plain
 if($LASTEXITCODE){throw 'Gradle failed'}
 New-Item -Type Directory -Force "$root\Delivery" | Out-Null
 Copy-Item app/build/outputs/apk/release/app-release.apk "$root\Delivery\AirPilot-Plus.apk" -Force
 & .\BuildSpeaker.ps1
 if($Install){
   foreach($apk in 'Speaker-Plus','AirPilot-Plus'){
    & "$root\platform-tools\adb.exe" -s RFCTA0BNFKV install --no-incremental -r "$root\Delivery\$apk.apk"
    if($LASTEXITCODE){throw 'Install failed'}
   }
 }
}finally{
 Remove-Item Env:AIRPILOT_KEY_PASSWORD,Env:AIRPILOT_KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
}
