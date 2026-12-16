package com.letvcast.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启手机后端，电视不用先打开 Lumo 也能推链接/装应用。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null && Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            BackendService.start(context);
        }
    }
}
