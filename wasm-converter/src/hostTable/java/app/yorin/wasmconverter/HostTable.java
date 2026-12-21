package app.yorin.wasmconverter;

import java.io.PrintWriter;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

/**
 * Writes the WebAssembly converter's host table (host-table.txt): "name super iface,iface isInterface" for every class
 * in the given jars (the iOS runtime's class path) and in the JDK this runs on (jrt). The first class of a name wins.
 * Arguments: the output file, then the jars.
 */
public final class HostTable {
    private static final TreeMap<String, String> ROWS = new TreeMap<>();

    private static void add(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        String name = reader.getClassName();
        if (ROWS.containsKey(name)) return;
        String[] interfaces = reader.getInterfaces();
        String superName = reader.getSuperName() == null ? "-" : reader.getSuperName();
        String isInterface = (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0 ? "1" : "0";
        ROWS.put(name, name + " " + superName + " " + (interfaces.length == 0 ? "-" : String.join(",", interfaces)) + " " + isInterface);
    }

    public static void main(String[] args) throws Exception {
        for (int k = 1; k < args.length; k++) {
            try (ZipFile zip = new ZipFile(args[k])) {
                for (ZipEntry entry : Collections.list(zip.entries())) {
                    String n = entry.getName();
                    if (n.endsWith(".class") && !n.startsWith("META-INF") && !n.endsWith("module-info.class")) {
                        add(zip.getInputStream(entry).readAllBytes());
                    }
                }
            }
        }
        FileSystem jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
        try (Stream<Path> walk = Files.walk(jrt.getPath("/modules"))) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String s = p.toString();
                if (s.endsWith(".class") && !s.endsWith("module-info.class")) add(Files.readAllBytes(p));
            }
        }
        try (PrintWriter out = new PrintWriter(args[0], "UTF-8")) {
            for (String row : ROWS.values()) out.println(row);
        }
        System.out.println(ROWS.size() + " classes in the host table");
    }
}
