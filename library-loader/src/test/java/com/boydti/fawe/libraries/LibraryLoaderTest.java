package com.boydti.fawe.libraries;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentest4j.AssertionFailedError;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** With a list that {@link LibraryTool} made, as in a real jar. The library is opentest4j, which JUnit brings. */
class LibraryLoaderTest {

    private static final String NAME = "my.plugin.lib.opentest4j.AssertionFailedError";
    private static final byte[] DRIVER = "a jar that stays whole".getBytes();
    private static final ClassLoader SERVER = ClassLoader.getSystemClassLoader().getParent();

    @TempDir
    Path root;
    private Path folder;
    private TestRepository central;
    private LibraryList list;
    private Path listFile;
    private final List<String> log = new ArrayList<>();
    private final List<Path> classPath = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        central = new TestRepository();
        folder = root.resolve("plugins/Example/libraries");
        Path sources = Files.createDirectories(root.resolve("build"));
        List<String> description = new ArrayList<>(Collections.singletonList("relocate org.opentest4j my.plugin.lib.opentest4j"));

        add(description, "CLASS_PATH org.example:library:1.0 -", library(sources.resolve("library.jar")));
        add(description, "CLASS_PATH org.example:provided:1.0 " + AssertionFailedError.class.getName(), zip(sources.resolve("provided.jar"), "provided.txt", "x"));
        for (String tool : Arrays.asList("me.lucko.jarrelocator.JarRelocator", "org.objectweb.asm.ClassReader", "org.objectweb.asm.commons.ClassRemapper")) {
            Path jar = jarOf(Class.forName(tool));
            add(description, "RELOCATOR org.example:" + jar.getFileName().toString().replaceFirst("-[0-9.]+jar$", "") + ":1.0 -", jar);
        }
        add(description, "FILE org.example:driver:1.0 -", Files.write(sources.resolve("driver.jar"), DRIVER));

        listFile = Files.createDirectories(sources.resolve("resources/META-INF/blockstorm")).resolve("libraries.txt");
        LibraryTool.write(Files.write(sources.resolve("description.txt"), description), listFile, sources.resolve("folder"));
        list = LibraryList.parse(new String(Files.readAllBytes(listFile)));
    }

    @AfterEach
    void stop() {
        central.close();
    }

    private void add(List<String> description, String line, Path file) throws IOException {
        description.add(line + " " + file);
        central.put(line.split(" ")[1], Files.readAllBytes(file));
    }

    private static Path jarOf(Class<?> type) throws Exception {
        return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** opentest4j with a class for newer Java versions and a service file as maverick-base has it: with an indented line. */
    private static Path library(Path target) throws Exception {
        try (ZipFile source = new ZipFile(jarOf(AssertionFailedError.class).toFile());
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(target))) {
            output.putNextEntry(new ZipEntry(JarFile.MANIFEST_NAME));
            output.write(("Manifest-Version: 1.0\nImplementation-Title: a library\nmulti-release: TRUE\nClass-Path: ../../../evil.jar\n"
                    + "Built-By: somebody\n\nName: org/opentest4j/AssertionFailedError.class\nSHA-256-Digest: abc=\n\n").getBytes());
            for (ZipEntry entry : source.stream().filter(entry -> !entry.isDirectory() && !entry.getName().equals(JarFile.MANIFEST_NAME))
                    .collect(Collectors.toList())) {
                output.putNextEntry(new ZipEntry(entry.getName()));
                output.write(TestRepository.read(source.getInputStream(entry)));
            }
            output.putNextEntry(new ZipEntry("META-INF/versions/21/org/opentest4j/AssertionFailedError.class"));
            output.write(TestRepository.read(source.getInputStream(source.getEntry("org/opentest4j/AssertionFailedError.class"))));
            output.putNextEntry(new ZipEntry("META-INF/services/org.opentest4j.AssertionFailedError"));
            output.write("# providers\n\torg.opentest4j.AssertionFailedError  \n".getBytes());
        }
        return target;
    }

    private static Path zip(Path target, String... namesAndContents) throws IOException {
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(target))) {
            for (int i = 0; i < namesAndContents.length; i += 2) {
                output.putNextEntry(new ZipEntry(namesAndContents[i]));
                output.write(namesAndContents[i + 1].getBytes());
            }
        }
        return target;
    }

    /** Leaves everything in the jar as it is, and puts one more entry into it. */
    private static void addEntry(Path jar, String name, byte[] content) throws IOException {
        Path changed = jar.resolveSibling("changed.zip");
        try (ZipFile source = new ZipFile(jar.toFile()); ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(changed))) {
            for (ZipEntry entry : source.stream().collect(Collectors.toList())) {
                output.putNextEntry(new ZipEntry(entry.getName()));
                output.write(TestRepository.read(source.getInputStream(entry)));
            }
            output.putNextEntry(new ZipEntry(name));
            output.write(content);
        }
        Files.move(changed, jar, StandardCopyOption.REPLACE_EXISTING);
    }

    private void load() throws LibraryException {
        load(SERVER, central.url());
    }

    private void load(ClassLoader server, String repository) throws LibraryException {
        classPath.clear();
        LibraryStore store = new LibraryStore(folder, Duration.ofSeconds(30), log::add, repository, 1);
        new LibraryLoader(list, store, log::add).load(server, classPath::add);
    }

    private void loadOffline() throws LibraryException {
        load(SERVER, "http://127.0.0.1:1/");
    }

    private List<Path> unfinished() throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(file -> file.toString().endsWith(LibraryStore.UNFINISHED)).collect(Collectors.toList());
        }
    }

    @Test
    void renamesThePackagesServicesAndClassesForNewerVersionsToo() throws Exception {
        load();

        assertEquals(2, classPath.size(), "the relocator and the driver are not for the class path");
        try (URLClassLoader plugin = new URLClassLoader(new URL[]{classPath.get(0).toUri().toURL()}, SERVER)) {
            assertEquals(NAME, plugin.loadClass(NAME).getDeclaredConstructor().newInstance().getClass().getName());
            assertThrows(ClassNotFoundException.class, () -> plugin.loadClass(AssertionFailedError.class.getName()));
        }
        try (ZipFile jar = new ZipFile(classPath.get(0).toFile())) {
            String services = new String(TestRepository.read(jar.getInputStream(jar.getEntry("META-INF/services/" + NAME))));
            assertEquals("# providers\n" + NAME, services.trim());
            assertTrue(jar.getEntry("META-INF/versions/21/" + NAME.replace('.', '/') + ".class") != null);
        }
        assertEquals(Collections.emptyList(), unfinished());
    }

    /** Every Java version writes a longer manifest in its own way, and then the fingerprint of the build is not met. */
    @Test
    void keepsOfTheManifestOnlyWhatTheClassPathNeeds() throws Exception {
        load();

        try (ZipFile jar = new ZipFile(classPath.get(0).toFile())) {
            assertEquals("Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n",
                    new String(TestRepository.read(jar.getInputStream(jar.getEntry(JarFile.MANIFEST_NAME)))));
        }
    }

    /** Java finds the manifest in upper and lower case, and opens the files next to the jar that its Class-Path names. */
    @ParameterizedTest
    @ValueSource(strings = {JarFile.MANIFEST_NAME, "META-INF/Manifest.mf", "meta-inf/manifest.MF"})
    void aRenamedLibraryNamesNoOtherFiles(String manifest) throws Exception {
        load();
        List<Path> tools = list.libraries().stream().filter(library -> library.use() == Library.Use.RELOCATOR)
                .map(library -> folder.resolve(library.path())).collect(Collectors.toList());
        Path library = zip(root.resolve("library.jar"), manifest, "Manifest-Version: 1.0\nMulti-Release: true\nClass-Path: other.jar\n\n");
        try (JarFile jar = new JarFile(library.toFile())) {
            assertEquals("other.jar", jar.getManifest().getMainAttributes().getValue("Class-Path"));
        }

        Path renamed = root.resolve("renamed.jar");
        try (Relocator relocator = new Relocator(tools, list.relocations())) {
            relocator.relocate(library, renamed);
        }

        try (JarFile jar = new JarFile(renamed.toFile())) {
            assertNull(jar.getManifest().getMainAttributes().getValue("Class-Path"));
            assertEquals("true", jar.getManifest().getMainAttributes().getValue("Multi-Release"));
        }
    }

    /** On Windows another server may have put the file there. Here a folder stands in the way instead, which is just as little the right file. */
    @Test
    void doesNotTakeWhatIsInTheWayForTheRenamedFile() throws Exception {
        load();
        Path relocated = classPath.get(0);
        Files.delete(relocated);
        Files.createDirectories(relocated.resolve("not empty"));

        String message = assertThrows(LibraryException.class, this::loadOffline).getMessage();

        assertTrue(message.contains("cannot be written"), message);
        assertEquals(Collections.emptyList(), classPath);
        assertEquals(Collections.emptyList(), unfinished());
    }

    @Test
    void theSecondStartNeedsNoInternet() throws Exception {
        load();
        List<Path> first = new ArrayList<>(classPath);
        int requests = central.requests.size();
        log.clear();

        loadOffline();

        assertEquals(first, classPath);
        assertEquals(requests, central.requests.size());
        assertEquals(Collections.emptyList(), log);
    }

    @Test
    void needsTheRelocatorOnlyForANewFile() throws Exception {
        load();
        assertTrue(log.get(0).startsWith("Downloading " + central.requests.size() + " libraries"), log.toString());
        for (Library library : list.libraries()) {
            if (library.use() == Library.Use.RELOCATOR) {
                Files.delete(folder.resolve(library.path()));
            }
        }

        loadOffline();

        assertEquals(2, classPath.size());
    }

    @Test
    void doesNotDownloadWhatTheServerHas() throws Exception {
        load(AssertionFailedError.class.getClassLoader(), central.url());

        assertEquals(1, classPath.size());
        assertTrue(central.requests.stream().noneMatch(path -> path.contains("provided")), central.requests.toString());
    }

    @Test
    void addsNothingWhenOneLibraryIsMissing() throws Exception {
        Library driver = list.libraries().get(list.libraries().size() - 1);
        central.answer(driver, exchange -> exchange.sendResponseHeaders(404, -1));

        assertThrows(LibraryException.class, this::load);

        assertEquals(Collections.emptyList(), classPath);
    }

    @Test
    void makesAChangedRelocatedFileAgainWithoutInternet() throws Exception {
        load();
        Path relocated = classPath.get(0);
        zip(relocated, "my/plugin/lib/opentest4j/AssertionFailedError.class", "evil");
        String changed = LibraryStore.sha256(relocated);

        loadOffline();

        assertEquals(relocated, classPath.get(0));
        assertNotEquals(changed, LibraryStore.sha256(relocated));
        assertTrue(log.stream().anyMatch(line -> line.contains(relocated + " is damaged or was changed")), log.toString());
    }

    /** What the renamed file is checked with. A change that it does not show would run on the server. */
    @Test
    void theFingerprintShowsEveryChange() throws Exception {
        Path jar = root.resolve("a.jar");
        String right = Relocator.fingerprint(zip(jar, "ab", "cd", "e", "f"));

        assertEquals(right, Relocator.fingerprint(zip(jar, "e", "f", "ab", "cd")), "the order does not matter to Java");
        assertNotEquals(right, Relocator.fingerprint(zip(jar, "ab", "cx", "e", "f")), "content");
        assertNotEquals(right, Relocator.fingerprint(zip(jar, "ax", "cd", "e", "f")), "name");
        assertNotEquals(right, Relocator.fingerprint(zip(jar, "abc", "d", "e", "f")), "where the name ends");
        assertNotEquals(right, Relocator.fingerprint(zip(jar, "ab", "cdef")), "where the content ends");
        String withFolder = Relocator.fingerprint(zip(jar, "ab", "cd", "e", "f", "g/", ""));
        assertNotEquals(right, withFolder, "a folder");
        assertNotEquals(withFolder, Relocator.fingerprint(zip(jar, "ab", "cd", "e", "f", "g/", "h")), "content of a folder");
    }

    /** Java looks for {@code a/B.class} and also takes an entry {@code a/B.class/}, which looks like a folder. */
    @ParameterizedTest
    @ValueSource(strings = {"my/plugin/lib/Evil.class", "META-INF/services/java.lang.Runnable", "META-INF/versions/9/my/plugin/lib/Evil.class"})
    void noticesAnAddedEntryThatLooksLikeAFolder(String name) throws Exception {
        load();
        Path relocated = classPath.get(0);
        addEntry(relocated, name + "/", "evil".getBytes());
        try (ZipFile jar = new ZipFile(relocated.toFile())) {
            assertArrayEquals("evil".getBytes(), TestRepository.read(jar.getInputStream(jar.getEntry(name))));
        }

        loadOffline();

        try (ZipFile jar = new ZipFile(classPath.get(0).toFile())) {
            assertNull(jar.getEntry(name));
        }
        assertTrue(log.stream().anyMatch(line -> line.contains(relocated + " is damaged or was changed")), log.toString());
    }

    /** Java 8 has another exception for this than newer versions, so this test says the most when it runs there. */
    @Test
    void makesAFileWithADamagedNameAgain() throws Exception {
        load();
        Path relocated = classPath.get(0);
        byte[] content = Files.readAllBytes(relocated);
        int end = content.length - 22;
        int directory = content[end + 16] & 255 | (content[end + 17] & 255) << 8 | (content[end + 18] & 255) << 16;
        content[directory + 46 + 3] |= (byte) 0x80; // in the first name of the list at the end of the file
        Files.write(relocated, content);

        loadOffline();

        assertEquals(list.libraries().get(0).relocated(), Relocator.fingerprint(relocated));
    }

    @Test
    void refusesAChangedFileThatCannotBeReplaced() throws Exception {
        load();
        Path relocated = classPath.get(0);
        Files.write(relocated, new byte[10]);
        Files.write(folder.resolve(list.libraries().get(0).path()), new byte[10]);

        String message = assertThrows(LibraryException.class, this::loadOffline).getMessage();

        assertTrue(message.contains("library-1.0.jar could not be downloaded"), message);
        assertEquals(Collections.emptyList(), classPath);
    }

    @Test
    void refusesARelocatedLibraryThatIsNotWhatTheBuildMade() throws Exception {
        Library library = list.libraries().get(0);
        List<Library> changed = new ArrayList<>(list.libraries());
        changed.set(0, new Library(library.coordinates(), library.sha256(), library.size(), library.use(), null, TestRepository.repeat("0", 64)));
        list = new LibraryList(list.relocations(), changed);

        assertTrue(assertThrows(LibraryException.class, this::load).getMessage().contains("not what the plugin's build made"));

        assertEquals(Collections.emptyList(), classPath);
        assertEquals(Collections.emptyList(), unfinished());
    }

    @Test
    void opensAFileOnlyWhileItIsTheRightOne() throws Exception {
        load();
        try (InputStream driver = LibraryLoader.open(list, folder, "org.example:driver")) {
            assertArrayEquals(DRIVER, TestRepository.read(driver));
        }
        assertNull(LibraryLoader.open(list, folder, "org.example:other"));

        Files.write(folder.resolve(list.libraries().get(list.libraries().size() - 1).path()), "a jar that stays wrong".getBytes());
        assertThrows(LibraryException.class, () -> LibraryLoader.open(list, folder, "org.example:driver"));
    }

    /** The tools that rename packages run code from a folder, so they get nothing but the JDK, not the server and not the plugin. */
    @Test
    void theRelocatorSeesOnlyItsOwnJars() throws Exception {
        load();
        Path library = folder.resolve(list.libraries().get(0).path());
        try (Relocator relocator = new Relocator(Collections.emptyList(), list.relocations())) {
            assertThrows(ClassNotFoundException.class, () -> relocator.relocate(library, root.resolve("out.jar")));
        }
    }

    /** Started by the next test with a umask that would let everybody write. */
    public static void main(String[] arguments) throws Exception {
        LibraryStore store = new LibraryStore(Paths.get(arguments[0]), Duration.ofSeconds(30), line -> { }, arguments[1], 1);
        new LibraryLoader(LibraryList.parse(new String(Files.readAllBytes(Paths.get(arguments[2])))), store, line -> { }).load(SERVER, jar -> { });
    }

    @Test
    void nobodyElseCanWriteToTheLibraries() throws Exception {
        assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Process server = new ProcessBuilder("sh", "-c", "umask 000 && exec \"$0\" \"$@\"", Paths.get(System.getProperty("java.home"), "bin/java").toString(),
                "-cp", System.getProperty("java.class.path"), LibraryLoaderTest.class.getName(), folder.toString(), central.url(), listFile.toString())
                .redirectErrorStream(true).start();
        String output = new String(TestRepository.read(server.getInputStream()));
        assertEquals(0, server.waitFor(), output);

        try (Stream<Path> files = Files.walk(folder)) {
            List<Path> all = files.collect(Collectors.toList());
            assertTrue(all.stream().anyMatch(file -> file.toString().contains("-relocated-")), all.toString());
            for (Path file : all) {
                List<PosixFilePermission> rights = new ArrayList<>(Files.getPosixFilePermissions(file));
                assertFalse(rights.contains(PosixFilePermission.GROUP_WRITE) || rights.contains(PosixFilePermission.OTHERS_WRITE), file + " " + rights);
                assertTrue(rights.contains(PosixFilePermission.OTHERS_READ), "other servers may read " + file);
            }
        }
    }

    @Test
    void aJarWithItsLibrariesInsideDownloadsNothing() throws Exception {
        LibraryLoader.load("Example", root.resolve("plugins/Example"), classPath::add, log::add);

        assertEquals(Collections.emptyList(), classPath);
        assertFalse(Files.exists(folder));
    }

    /**
     * Like Bukkit's: closed, and with nothing public for adding a jar. It has its own copy of the library loader, and
     * the list if it is a small jar. JUnit's opentest4j is there too: a library that the plugin has, but not the server.
     */
    private final class PluginClassLoader extends URLClassLoader {

        PluginClassLoader(boolean small) throws Exception {
            super(new URL[]{jarOf(LibraryLoader.class).toUri().toURL(), jarOf(AssertionFailedError.class).toUri().toURL()}, SERVER);
            if (small) {
                addURL(root.resolve("build/resources").toUri().toURL());
            }
        }

        /** What the main class of a Bukkit plugin does first. The classes of the copy are others than ours, even with the same names. */
        void start(ClassLoader own) throws Exception {
            start(call("bukkit", new Class<?>[]{ClassLoader.class}, own));
        }

        void start(Object classPath) throws Exception {
            Consumer<String> logger = log::add;
            call("load", new Class<?>[]{String.class, Path.class, loadClass(LibraryLoader.ClassPath.class.getName()), Consumer.class},
                    "Example", root.resolve("plugins/Example"), classPath, logger);
        }

        private Object call(String method, Class<?>[] types, Object... arguments) throws Exception {
            try {
                return loadClass(LibraryLoader.class.getName()).getMethod(method, types).invoke(null, arguments);
            } catch (InvocationTargetException e) {
                assertEquals(LibraryException.class.getName(), e.getCause().getClass().getName(), e.getCause()::toString);
                throw new LibraryException(e.getCause().getMessage());
            }
        }
    }

    @Test
    void aBukkitPluginGetsItsLibraries() throws Exception {
        load();
        try (PluginClassLoader plugin = new PluginClassLoader(true)) {
            assertThrows(ClassNotFoundException.class, () -> plugin.loadClass(NAME));

            plugin.start(plugin);

            assertEquals(plugin, plugin.loadClass(NAME).getClassLoader());
            assertTrue(plugin.getResource("provided.txt") != null, "only what the server has is left out, not what the plugin has");
        }
        URL jar = classPath.get(0).toUri().toURL();
        assertThrows(NoSuchMethodException.class, () -> LibraryLoader.addUrl(new ClassLoader() { }, jar));
    }

    @Test
    void saysWhatToDoWhenThePluginHasToStayOff() throws Exception {
        load();
        try (PluginClassLoader plugin = new PluginClassLoader(true)) {
            Object full = Proxy.newProxyInstance(plugin, new Class<?>[]{plugin.loadClass(LibraryLoader.ClassPath.class.getName())},
                    (proxy, method, arguments) -> {
                        throw new IOException("full");
                    });

            String message = assertThrows(LibraryException.class, () -> plugin.start(full)).getMessage();

            for (String part : Arrays.asList("Example stays off", "use library-1.0.jar (IOException: full)", "https://repo1.maven.org/maven2/", folder.toString(), "-bundled.jar")) {
                assertTrue(message.contains(part), message);
            }
        }
    }

    /** On 1.8 a plugin gets the classes of the others first, so two copies in one package are one, and it reads the other's list. */
    @Test
    void refusesToWorkForAnotherPlugin() throws Exception {
        try (PluginClassLoader first = new PluginClassLoader(false); PluginClassLoader second = new PluginClassLoader(true)) {
            first.start(first);

            String message = assertThrows(LibraryException.class, () -> first.start(second)).getMessage();

            assertTrue(message.contains("another plugin") && message.contains(jarOf(LibraryLoader.class).toString())
                    && message.contains(LibraryLoader.class.getPackage().getName()), message);
        }
    }

    /** Java opens the files that these two name. They lie next to the library, and no list has them. */
    @ParameterizedTest
    @ValueSource(strings = {JarFile.MANIFEST_NAME, "META-INF/INDEX.LIST"})
    void theBuildRefusesALibraryThatBringsOthers(String name) throws Exception {
        Path library = zip(root.resolve("library.jar"), name, "Manifest-Version: 1.0\nClass-Path: other.jar\n\n");
        Path description = root.resolve("description.txt");

        for (String use : Arrays.asList("CLASS_PATH", "RELOCATOR")) {
            Files.write(description, Collections.singletonList(use + " org.example:library:1.0 - " + library));
            String message = assertThrows(LibraryException.class, () -> LibraryTool.write(description, root.resolve("list.txt"), root.resolve("out"))).getMessage();
            assertTrue(message.contains("org.example:library:1.0"), message);
        }
        assertFalse(Files.exists(root.resolve("list.txt")));
    }

    /** Newer Java versions protect the JDK's own {@code addURL}, so this loader has one itself. */
    private static final class OldPluginClassLoader extends URLClassLoader {
        OldPluginClassLoader() {
            super(new URL[0], SERVER);
        }

        @Override
        protected void addURL(URL url) {
            super.addURL(url);
        }
    }

    @Test
    void addsAJarToABukkitPluginOnJava8() throws Exception {
        load();
        try (OldPluginClassLoader plugin = new OldPluginClassLoader()) {
            LibraryLoader.addUrlOnJava8(plugin, classPath.get(0).toUri().toURL());

            assertEquals(plugin, plugin.loadClass(NAME).getClassLoader());
        }
        URL jar = classPath.get(0).toUri().toURL();
        assertThrows(NoSuchMethodException.class, () -> LibraryLoader.addUrlOnJava8(new ClassLoader() { }, jar));
    }
}
