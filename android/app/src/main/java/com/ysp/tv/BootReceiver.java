package com.ysp.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自启动：电视盒子重启后自动进入直播页面，不用再拿遥控器翻应用列表。
 *
 * <p>手机上装了这个也一样生效——如果不想开机就拉起直播，
 * 卸载重装时把本组件从 Manifest 去掉即可（源码里已单独成类，好摘）。
 */
public final class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Intent i = new Intent(context, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            context.startActivity(i);
        } catch (Throwable ignored) {
            // 个别 ROM 限制后台启动，忽略即可，用户手动打开不受影响
        }
    }
}
