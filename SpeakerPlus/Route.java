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
    boolean running, active;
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
        Log.i("PlusRoute","bound");
        updateRoute();
        return new Binder();
    }
    @Override public boolean onUnbind(Intent intent){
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
    void updateRoute(){
        if(!running)return;

        if(audio.getMode()!=AudioManager.MODE_NORMAL){release("الأولوية للمكالمة");return;}
        if(external()){release("الأولوية للسماعة المتصلة");return;}
        AudioDeviceInfo current=audio.getCommunicationDevice();
        if(current!=null && current.getType()!=AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
           current.getType()!=AudioDeviceInfo.TYPE_BUILTIN_EARPIECE){
            release("مخرج صوت خارجي");return;
        }
        if(active && current!=null && current.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)return;
        for(AudioDeviceInfo d:audio.getAvailableCommunicationDevices()){
            if(d.getType()==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && audio.setCommunicationDevice(d)){
                active=true;
                android.util.Log.i("PlusRoute","speaker requested");
                return;
            }
        }
        release("السبيكر غير متاح حالياً");
    }
    void release(String why){

        if(active){
            audio.clearCommunicationDevice();
            android.util.Log.i("PlusRoute","release "+why);
        }
        active=false;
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
