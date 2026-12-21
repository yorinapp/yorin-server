package app.yorin.extensionhost.ios;

import app.yorin.extensionhost.ExtensionHost;
import app.yorin.extensionhost.HostInfo;

import java.io.File;

/**
 * The iPhone app's entry into the host (yorinapp/yorin docs/ios-on-device-extensions.md): {@link #start} once, then
 * {@link #call} from any thread, as {@link ExtensionHost#call} (JSON in, JSON out).
 */
public final class IosHost {
    private static volatile ExtensionHost host;

    private IosHost() {}

    public static synchronized void start(String dataDir, String userAgent) {
        if (host != null) return;
        File dir = new File(dataDir);
        dir.mkdirs();
        String agent = userAgent == null || userAgent.isEmpty() ? HostInfo.DEFAULT_USER_AGENT : userAgent;
        host = new ExtensionHost(dir, new NativeHostHttp(), new app.yorin.extensionhost.Dex2JarConverter(), agent);
    }

    public static String call(String method, String json) {
        // Yorin Server's CloudStream engine (server module, app.yorin.server.ios.IosServer), when the runtime has it.
        if (method.startsWith("server.")) return serverCall(method.substring("server.".length()), json);
        ExtensionHost h = host;
        if (h == null) return "{\"error\":{\"code\":\"notStarted\",\"message\":\"the extension host is not running\"}}";
        return h.call(method, json);
    }

    private static String serverCall(String name, String json) {
        if (!"start".equals(name) && !"stop".equals(name) && !"status".equals(name)) {
            return "{\"error\":{\"code\":\"unknownMethod\",\"message\":\"unknown method server." + name + "\"}}";
        }
        try {
            Class<?> server = Class.forName("app.yorin.server.ios.IosServer");
            return (String) server.getMethod(name, String.class).invoke(null, json);
        } catch (ClassNotFoundException e) {
            return "{\"error\":{\"code\":\"unsupported\",\"message\":\"this runtime has no CloudStream engine\"}}";
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            String message = String.valueOf(cause.getMessage()).replace("\\", "\\\\").replace("\"", "\\\"");
            return "{\"error\":{\"code\":\"failed\",\"message\":\"" + message + "\"}}";
        }
    }
}
