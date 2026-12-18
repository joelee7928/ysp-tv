package com.janeasystems.rn_nodejs_mobile;

import android.util.Log;

/**
 * Node.js 嵌入桥（JNI 符号绑定）。
 *
 * <p>类名与包名不能改：native-lib.cpp 里的 JNI 符号
 * （Java_com_janeasystems_rn_1nodejs_1mobile_...）是按这个全限定名生成的。
 */
public class RNNodeJsMobileModule {

    private static final String TAG = "ysp-node";

    static {
        System.loadLibrary("nodejs-bridge");
        System.loadLibrary("node");
    }

    /** node 启动后从原生层回调到这里的消息通道（本 App 暂不使用，只留口）。 */
    private static volatile MessageListener messageListener;

    public interface MessageListener {
        void onMessage(String channel, String message);
    }

    public static void setMessageListener(MessageListener l) {
        messageListener = l;
    }

    /** native-lib.cpp 回调入口。 */
    public static void sendMessageToApplication(String channel, String message) {
        MessageListener l = messageListener;
        if (l != null) {
            try {
                l.onMessage(channel, message);
            } catch (Throwable t) {
                Log.w(TAG, "message listener error", t);
            }
        }
    }

    /** 启动 Node 运行时（阻塞直到 node 退出；调用方必须放在独立线程）。 */
    public native Integer startNodeWithArguments(String[] arguments,
                                                 String modulesPath,
                                                 boolean option_redirectOutputToLogcat);

    /** 向 node 侧通道发消息。 */
    public native void sendMessageToNodeChannel(String channelName, String msg);

    public native String getCurrentABIName();

    public native void registerNodeDataDirPath(String dataDir);
}
