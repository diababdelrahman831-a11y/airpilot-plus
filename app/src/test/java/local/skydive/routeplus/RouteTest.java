package local.skydive.routeplus;

import static android.media.AudioDeviceInfo.*;
import static android.media.AudioManager.*;
import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class RouteTest {
    @Test public void scoConnectAndDisconnect() {
        assertEquals(TYPE_BUILTIN_SPEAKER, Route.target(MODE_NORMAL, true, false, TYPE_BUILTIN_SPEAKER));
        assertEquals(TYPE_BLUETOOTH_SCO, Route.target(MODE_NORMAL, true, true,
                TYPE_BUILTIN_SPEAKER, TYPE_BLUETOOTH_SCO));
        assertEquals(TYPE_BUILTIN_SPEAKER, Route.target(MODE_NORMAL, true, false,
                TYPE_BUILTIN_EARPIECE, TYPE_BUILTIN_SPEAKER));
    }

    @Test public void bleHeadsetButNoScoForPreviewOrPlaybackOnly() {
        assertEquals(TYPE_BLE_HEADSET, Route.target(MODE_NORMAL, true, true, TYPE_BLE_HEADSET));
        assertEquals(0, Route.target(MODE_NORMAL, false, true, TYPE_BLUETOOTH_SCO, TYPE_BUILTIN_SPEAKER));
        assertEquals(0, Route.target(MODE_NORMAL, true, true, TYPE_BLUETOOTH_A2DP, TYPE_BUILTIN_SPEAKER));
        assertEquals(0, Route.target(MODE_NORMAL, true, true, TYPE_BLE_SPEAKER, TYPE_BUILTIN_SPEAKER));
    }

    @Test public void alwaysYieldToCalls() {
        for (int mode : new int[]{MODE_RINGTONE, MODE_IN_CALL, MODE_IN_COMMUNICATION, MODE_INVALID}) {
            assertEquals(0, Route.target(mode, true, true, TYPE_BLUETOOTH_SCO));
            assertEquals(0, Route.target(mode, true, false, TYPE_BUILTIN_SPEAKER));
        }
    }
}
