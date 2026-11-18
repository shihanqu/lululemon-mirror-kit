package dev.mirror.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the agent after boot and after the agent itself is updated. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Intent svc = new Intent(context, AgentService.class);
        svc.putExtra("reason", String.valueOf(intent.getAction()));
        context.startService(svc);
    }
}
