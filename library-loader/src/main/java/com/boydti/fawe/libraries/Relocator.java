package com.boydti.fawe.libraries;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Renames the packages of a library with jar-relocator. On a 1.8 server every plugin finds the classes of all others,
 * so two plugins with different versions of one library would get each other's.
 */
final class Relocator implements AutoCloseable {

    private static final String SERVICES = "META-INF/services/";

    private final URLClassLoader tools;
    private final Map<String, String> relocations;

    /** @param jars jar-relocator and ASM, already checked. They see only the JDK, and no plugin or server class sees them. */
    Relocator(List<Path> jars, Map<String, String> relocations) throws IOException {
        URL[] urls = new URL[jars.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = jars.get(i).toUri().toURL();
        }
        this.tools = new URLClassLoader(urls, null);
        this.relocations = relocations;
    }

    void relocate(Path library, Path target) throws IOException, ReflectiveOperationException {
        Path trimmed = target.resolveSibling(target.getFileName() + ".trimmed" + LibraryStore.UNFINISHED);
        try {
            trim(library, trimmed);
            Class<?> relocator = Class.forName("me.lucko.jarrelocator.JarRelocator", true, tools);
            Object task = relocator.getConstructor(File.class, File.class, Map.class)
                    .newInstance(trimmed.toFile(), target.toFile(), relocations);
            relocator.getMethod("run").invoke(task);
        } finally {
            LibraryStore.deleteQuietly(trimmed);
        }
    }

    /**
     * Prepares two kinds of files. jar-relocator leaves an indented line of a service file as it is, and then Java looks
     * for a class that is gone. And it writes the manifest anew, which looks different on every Java version, so nothing
     * is left in it but the attribute that the class path needs.
     */
    private static void trim(Path library, Path target) throws IOException {
        try (ZipFile source = new ZipFile(library.toFile());
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(target, StandardOpenOption.CREATE_NEW))) {
            output.setLevel(Deflater.NO_COMPRESSION);
            for (ZipEntry entry : entries(source)) {
                if (entry.isDirectory()) {
                    continue; // jar-relocator makes the folders
                }
                byte[] content = read(source, entry);
                if (entry.getName().startsWith(SERVICES)) {
                    content = new BufferedReader(new StringReader(new String(content, StandardCharsets.UTF_8))).lines()
                            .map(String::trim).collect(Collectors.joining("\n")).getBytes(StandardCharsets.UTF_8);
                } else if (entry.getName().equalsIgnoreCase(JarFile.MANIFEST_NAME)) { // as Java looks for it
                    String multiRelease = new Manifest(new ByteArrayInputStream(content)).getMainAttributes().getValue("Multi-Release");
                    content = ("Manifest-Version: 1.0\n" + ("true".equalsIgnoreCase(multiRelease) ? "Multi-Release: true\n" : ""))
                            .getBytes(StandardCharsets.UTF_8);
                }
                output.putNextEntry(new ZipEntry(entry.getName()));
                output.write(content);
            }
        }
    }

    /**
     * Checksum of what is in a jar. The jar itself is no use for that: it holds the time it was made, and every Java
     * version may compress it differently. Folders count too, with their content: Java also finds the class {@code a.B}
     * in an entry {@code a/B.class/}.
     *
     * @throws IOException if the jar is damaged
     */
    static String fingerprint(Path jar) throws IOException {
        MessageDigest digest = LibraryStore.newSha256();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : entries(zip)) {
                byte[] name = entry.getName().getBytes(StandardCharsets.UTF_8);
                byte[] content = read(zip, entry);
                digest.update(ByteBuffer.allocate(8).putInt(name.length).putInt(content.length).array());
                digest.update(name);
                digest.update(content);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("a name in it is damaged", e); // what Java 8 throws then
        }
        return LibraryStore.hex(digest.digest());
    }

    private static List<ZipEntry> entries(ZipFile zip) {
        return zip.stream().sorted(Comparator.comparing(ZipEntry::getName)).collect(Collectors.toList());
    }

    private static byte[] read(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream input = zip.getInputStream(entry)) {
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            for (int read; (read = input.read(buffer)) != -1; ) {
                content.write(buffer, 0, read);
            }
            return content.toByteArray();
        }
    }

    @Override
    public void close() throws IOException {
        tools.close();
    }
}
