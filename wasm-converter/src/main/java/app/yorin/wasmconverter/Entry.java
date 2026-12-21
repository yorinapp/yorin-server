package app.yorin.wasmconverter;

import app.yorin.extensionhost.BytesConverter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.teavm.jso.JSExport;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * The WebAssembly converter's exports (TeaVM Wasm GC), used by the iOS app in a hidden web view: an extension's
 * .cs3/.apk bytes in, the finished JVM jar out, converted by the extension host's own dex2jar code (BytesConverter).
 */
public class Entry {
    private static final Pattern SKIP = Pattern.compile(
        "classes\\d*\\.dex|.*\\.class|META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC)|SIG-.*)", Pattern.CASE_INSENSITIVE);

    private static String lastLog = "";

    public static void main(String[] args) {
    }

    /** What the last conversion logged (class counts, timings). */
    @JSExport
    public static String log() {
        return lastLog;
    }

    /**
     * The jar for an extension: its classes converted, plus the APK's other files (resources), deflated.
     * [hostTable]: "name super iface,iface isInterface" lines for the runtime's classes and the JDK's (host-table.txt);
     * [cells]: the size (statements times locals) above which a method is translated register by register.
     */
    @JSExport
    public static Int8Array convertToJar(Int8Array input, String hostTable, double cells) {
        return Int8Array.copyFromJavaArray(toJar(input.copyToJavaArray(), hostTable, (long) cells));
    }

    public static byte[] toJar(byte[] in, String hostTable, long cells) {
        BytesConverter converter = new BytesConverter(hostTable, cells);
        StringBuilder log = new StringBuilder();
        converter.setLog(s -> {
            log.append(s).append('\n');
            return kotlin.Unit.INSTANCE;
        });
        TreeMap<String, byte[]> entries = new TreeMap<>();
        try {
            ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(in));
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (!e.isDirectory() && !SKIP.matcher(e.getName()).matches()) entries.put(e.getName(), zin.readAllBytes());
            }
            entries.putAll(converter.convert(in));
            long t = System.currentTimeMillis();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(8 << 20);
            ZipOutputStream zip = new ZipOutputStream(bytes);
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            zip.close();
            log.append("zip: ").append(System.currentTimeMillis() - t).append(" ms\n");
            lastLog = log.toString();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
