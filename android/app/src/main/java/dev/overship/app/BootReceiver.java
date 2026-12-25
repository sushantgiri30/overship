package dev.overship.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/** Starts background receiving after the phone restarts, if it was switched on. */
public class BootReceiver extends BroadcastReceiver {
  @Override
  public void onReceive(Context context, Intent intent) {
    if (intent == null) return;
    String a = intent.getAction();
    if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !"android.intent.action.QUICKBOOT_POWERON".equals(a)) return;
    SharedPreferences prefs = context.getSharedPreferences("overship", Context.MODE_PRIVATE);
    if (!prefs.getBoolean("background", true)) return;
    if (prefs.getString("hub_host", null) == null) return;
    try {
      Intent i = new Intent(context, ReceiveService.class).setAction(ReceiveService.ACTION_START);
      if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
      else context.startService(i);
    } catch (Exception ignored) {
    }
  }
}
