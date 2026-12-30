package local.skydive.routeplus;
import android.app.Service;
import android.content.*;
import android.media.*;
import android.os.*;
import android.util.Log;

// Binding is protected by a signature permission. Android tracks the client lifetime.
public class Route extends Service {
    public static class Boot extends BroadcastReceiver {
        public void onReceive(Context context, Intent intent) {
            Log.i("PlusRoute","boot ready, awaiting binding");
        }
    }
    boolean running, live;
    int requestedId;
    AudioManager audio;
    final AudioManager.OnModeChangedListener modes=mode->updateRoute();
    final AudioManager.OnCommunicationDeviceChangedListener changes=d->updateRoute();
    final AudioDeviceCallback outputs=new AudioDeviceCallback(){
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d){updateRoute();}
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d){updateRoute();}
    };
    @Override public void onCreate(){
        super.onCreate();
        audio=getSystemService(AudioManager.class);
        audio.addOnModeChangedListener(getMainExecutor(),modes);
        audio.addOnCommunicationDeviceChangedListener(getMainExecutor(),changes);
        audio.registerAudioDeviceCallback(outputs,new Handler(Looper.getMainLooper()));
    }
    @Override public IBinder onBind(Intent intent){
        running=true;
        live="local.skydive.routeplus.LIVE".equals(intent.getAction());
        Log.i("PlusRoute","bound live="+live);
        updateRoute();
        return new Binder();
    }
    @Override public boolean onUnbind(Intent intent){
        if(live!="local.skydive.routeplus.LIVE".equals(intent.getAction()))return false;
        running=false;
        release("unbind");
        return false;
    }
    boolean external(){
        for(AudioDeviceInfo d:audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)){
            switch(d.getType()){
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                case AudioDeviceInfo.TYPE_BLE_HEADSET:
                case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                case AudioDeviceInfo.TYPE_HEARING_AID:
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:return true;
            }
        }
        return false;
    }
    // One owner for speaker and bidirectional Bluetooth. Never open SCO for a UI preview.
    static int target(int mode, boolean live, boolean external, int... available){
        if(mode!=AudioManager.MODE_NORMAL)return 0;
        int speaker=0;
        for(int type:available){
            if(live && (type==AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        type==AudioDeviceInfo.TYPE_BLE_HEADSET))return type;
            if(type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && !external)speaker=type;
        }
        return speaker;
    }
    void updateRoute(){
        if(!running)return;
        int mode=audio.getMode();
        if(mode!=AudioManager.MODE_NORMAL){release("call");return;}
        java.util.List<AudioDeviceInfo> devices=audio.getAvailableCommunicationDevices();
        int[] types=new int[devices.size()];
        for(int i=0;i<devices.size();i++)types[i]=devices.get(i).getType();
        int type=target(mode,live,external(),types);
        AudioDeviceInfo current=audio.getCommunicationDevice();
        Log.i("PlusRoute","available="+java.util.Arrays.toString(types)+" target="+type+
              " actual="+(current==null?0:current.getType())+" requestedId="+requestedId);
        if(type==0){release("external or no communication device");return;}
        for(AudioDeviceInfo d:devices){
            if(d.getType()!=type)continue;
            if(requestedId==d.getId())return; // Selection is asynchronous.
            release("switch");
            if(audio.getMode()!=AudioManager.MODE_NORMAL)return;
            boolean ok=audio.setCommunicationDevice(d);
            if(ok)requestedId=d.getId();
            Log.i("PlusRoute","request type="+type+" id="+d.getId()+" accepted="+ok);
            return;
        }
    }
    void release(String why){

        if(requestedId!=0){
            audio.clearCommunicationDevice();
            android.util.Log.i("PlusRoute","release "+why);
        }
        requestedId=0;
    }
    public void onDestroy(){
        running=false;

        audio.unregisterAudioDeviceCallback(outputs);
        audio.removeOnModeChangedListener(modes);
        audio.removeOnCommunicationDeviceChangedListener(changes);

        release("متوقف");
        super.onDestroy();
    }
}
