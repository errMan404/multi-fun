package com.example.myapp.enginediag;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/**
 * Lightweight host-owned services pinned to BlackBox's :p0..:p9 process slots.
 * Bound by SpaceKeepAliveService only while a game space is actively running in that slot,
 * elevating the slot to PERCEPTIBLE_APP_ADJ (200) so Android's background excessive-CPU
 * killer (limit=25% over 5 minutes for adj>=400) does not terminate idle background spaces.
 */
public abstract class SpaceKeepAliveSlot extends Service {
    private final IBinder binder = new Binder();

    @Override public IBinder onBind(Intent intent) {
        return binder;
    }

    public static final class P0 extends SpaceKeepAliveSlot { }
    public static final class P1 extends SpaceKeepAliveSlot { }
    public static final class P2 extends SpaceKeepAliveSlot { }
    public static final class P3 extends SpaceKeepAliveSlot { }
    public static final class P4 extends SpaceKeepAliveSlot { }
    public static final class P5 extends SpaceKeepAliveSlot { }
    public static final class P6 extends SpaceKeepAliveSlot { }
    public static final class P7 extends SpaceKeepAliveSlot { }
    public static final class P8 extends SpaceKeepAliveSlot { }
    public static final class P9 extends SpaceKeepAliveSlot { }

    static Class<?> forSlot(int bpid) {
        switch (bpid) {
            case 0: return P0.class;
            case 1: return P1.class;
            case 2: return P2.class;
            case 3: return P3.class;
            case 4: return P4.class;
            case 5: return P5.class;
            case 6: return P6.class;
            case 7: return P7.class;
            case 8: return P8.class;
            case 9: return P9.class;
            default: return null;
        }
    }
}
