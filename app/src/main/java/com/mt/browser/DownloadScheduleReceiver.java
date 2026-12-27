package com.mt.browser;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts scheduled downloads at their window; also re-arms after boot. */
public final class DownloadScheduleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        FastDownloadManager.get(context).onScheduleAlarm();
    }
}
