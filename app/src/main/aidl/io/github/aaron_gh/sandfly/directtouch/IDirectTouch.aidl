package io.github.aaron_gh.sandfly.directtouch;

import android.graphics.Rect;

oneway interface IDirectTouch {
    void requestScreen(IBinder client);
    void requestAreas(IBinder client, in Rect[] areas, in String[] viewIds);
    void stop(IBinder client);
    void reset(IBinder client);
    void setState(IBinder client, String state);
}
