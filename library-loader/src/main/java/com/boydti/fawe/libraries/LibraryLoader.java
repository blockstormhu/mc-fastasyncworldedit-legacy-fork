package com.boydti.fawe.libraries;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Brings a plugin the libraries that its jar does not contain: downloads them once, checks them at every start and puts
 * them on the plugin's class path. All of them or none. Does nothing in a jar that has its libraries inside.
 * <p>
 * Call it before anything touches a class of a library. Every plugin needs its own copy in its own package, because
 * the plugins of a 1.8 server see each other's classes.
 */
public final class LibraryLoader {

    /** Below the plugin's data folder; the updater puts the libraries of a new version there too. */
    public static final String FOLDER = "libraries";

    /** For all downloads of a start together. */
    static final Duration TIME_LIMIT = Duration.ofMinutes(5);

    /** Adds a jar to the classes that the plugin finds. */
    @FunctionalInterface
    public interface ClassPath {
        void add(Path jar) throws Exception;
    }

    private final LibraryList list;
    private final LibraryStore store;
    private final Consumer<String> log;

    LibraryLoader(LibraryList list, LibraryStore store, Consumer<String> log) {
        this.list = list;
        this.store = store;
        this.log = log;
    }

    /** @throws LibraryException with everything the owner of the server has to know; no library was added then */
    public static void load(String plugin, Path dataFolder, ClassPath classPath, Consumer<String> log) throws LibraryException {
        LibraryList list = LibraryList.ofThisJar();
        if (list == null) {
            return;
        }
        LibraryStore store = new LibraryStore(dataFolder.resolve(FOLDER), TIME_LIMIT, log);
        try {
            new LibraryLoader(list, store, log).load(LibraryLoader.class.getClassLoader().getParent(), classPath);
        } catch (LibraryException e) {
            throw new LibraryException(plugin + " stays off, because it has not got all of its libraries. " + e.getMessage()
                    + ". Let this server reach " + LibraryStore.MAVEN_CENTRAL + " and write into " + store.folder()
                    + ", then start it again. Or use the jar of " + plugin
                    + " whose name ends in -bundled.jar: it needs no download.");
        }
    }

    void load(ClassLoader server, ClassPath classPath) throws LibraryException {
        List<Library> needed = list.neededOn(server).stream()
                .filter(library -> library.use() != Library.Use.RELOCATOR).collect(Collectors.toList());
        prepare(needed.stream().filter(library -> !isReady(library)).collect(Collectors.toList()));

        for (Library library : needed) {
            if (library.use() == Library.Use.CLASS_PATH) {
                try {
                    classPath.add(readyFile(library));
                } catch (Exception e) {
                    throw new LibraryException("This server does not let the plugin use " + library.fileName(), e);
                }
            }
        }
    }

    /**
     * The checked content of a library that is kept as a file.
     *
     * @return {@code null} if this jar has no such library in its list
     */
    public static InputStream open(Path dataFolder, String module) throws LibraryException, IOException {
        LibraryList list = LibraryList.ofThisJar();
        return list == null ? null : open(list, dataFolder.resolve(FOLDER), module);
    }

    static InputStream open(LibraryList list, Path folder, String module) throws LibraryException, IOException {
        for (Library library : list.libraries()) {
            if (library.use() == Library.Use.FILE && library.module().equals(module)) {
                // read once, checked and given on: nobody can change it in between
                byte[] content = Files.readAllBytes(folder.resolve(library.path()));
                if (!LibraryStore.sha256(content).equals(library.sha256())) {
                    throw new LibraryException(library.fileName() + " is damaged or was changed. Restart the server, then it is downloaded again");
                }
                return new ByteArrayInputStream(content);
            }
        }
        return null;
    }

    private void prepare(List<Library> missing) throws LibraryException {
        if (missing.isEmpty()) {
            return;
        }
        store.deleteLeftovers();
        List<Library> tools = missing.stream().allMatch(library -> library.relocated() == null) ? Collections.emptyList()
                : list.libraries().stream().filter(library -> library.use() == Library.Use.RELOCATOR).collect(Collectors.toList());
        List<Library> files = new ArrayList<>(tools);
        files.addAll(missing);

        List<Library> downloads = files.stream().filter(library -> !store.has(library)).collect(Collectors.toList());
        if (!downloads.isEmpty()) {
            log.accept("Downloading " + downloads.size() + (downloads.size() == 1 ? " library (" : " libraries (")
                    + downloads.stream().mapToLong(Library::size).sum() / 1024 / 1024
                    + " MB) from Maven Central. This happens only once, and again when an update needs new ones.");
        }
        for (Library library : downloads) {
            store.fetch(library);
        }

        for (Library library : missing) {
            if (library.relocated() != null && Files.exists(readyFile(library))) {
                log.accept(readyFile(library) + " is damaged or was changed. It is not used, but made again.");
            }
        }
        try (Relocator relocator = new Relocator(tools.stream().map(store::file).collect(Collectors.toList()), list.relocations())) {
            for (Library library : missing) {
                if (library.relocated() != null) {
                    relocate(relocator, library);
                }
            }
        } catch (IOException e) {
            throw store.cannotWrite(e);
        }
        log.accept("The libraries are ready.");
    }

    private void relocate(Relocator relocator, Library library) throws IOException, LibraryException {
        Path target = readyFile(library);
        Path unfinished = store.unfinished(target);
        try {
            store.create(unfinished).close(); // jar-relocator writes into it, but would let the umask decide who else may
            relocator.relocate(store.file(library), unfinished);
            if (!Relocator.fingerprint(unfinished).equals(library.relocated())) {
                throw new LibraryException(library.fileName() + " was not used: after its packages were renamed it is not what the plugin's build made");
            }
            store.finish(unfinished, target, () -> isReady(library));
        } catch (ReflectiveOperationException e) {
            throw new LibraryException("The packages of " + library.fileName() + " could not be renamed",
                    e.getCause() == null ? e : e.getCause());
        } finally {
            LibraryStore.deleteQuietly(unfinished);
        }
    }

    /** The file that goes onto the class path. Its name has the fingerprint, so versions with other package names can share the folder. */
    private Path readyFile(Library library) {
        Path original = store.file(library);
        return library.relocated() == null ? original : original.resolveSibling(
                library.fileName().replaceFirst("\\.jar$", "-relocated-" + library.relocated().substring(0, 16) + ".jar"));
    }

    private boolean isReady(Library library) {
        if (library.relocated() == null) {
            return store.has(library);
        }
        Path file = readyFile(library);
        try {
            return Files.isRegularFile(file) && Relocator.fingerprint(file).equals(library.relocated());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The class path of a Bukkit plugin, on 1.8.8 as on today's Paper. Bukkit has no method for it, but its plugin class
     * loader is a {@code URLClassLoader}, and a lookup inside that class may call the inherited {@code addURL}. This is
     * plain Java since version 9: no Unsafe, no {@code --add-opens}, nothing of the JDK is opened.
     *
     * @param plugin the class loader of the plugin's main class
     * @throws LibraryException if this copy of the loader is another plugin's, so it would read the list in that jar
     */
    public static ClassPath bukkit(ClassLoader plugin) throws LibraryException {
        if (LibraryLoader.class.getClassLoader() != plugin) {
            CodeSource source = LibraryLoader.class.getProtectionDomain().getCodeSource();
            throw new LibraryException("This plugin stays off, because the server gave it the library loader of another plugin ("
                    + (source == null ? "unknown" : source.getLocation()) + "). Both have it in the package "
                    + LibraryLoader.class.getPackage().getName() + ", but every plugin needs one of its own. Remove one of the two, and tell its author");
        }
        return jar -> addUrl(plugin, jar.toUri().toURL());
    }

    static void addUrl(ClassLoader plugin, URL jar) throws Exception {
        Method privateLookupIn; // by reflection, because Java 8 does not have it
        try {
            privateLookupIn = MethodHandles.class.getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class);
        } catch (NoSuchMethodException e) {
            addUrlOnJava8(plugin, jar);
            return;
        }
        try {
            MethodHandles.Lookup inside = (MethodHandles.Lookup) privateLookupIn.invoke(null, plugin.getClass(), MethodHandles.lookup());
            MethodHandle addUrl = inside.findVirtual(plugin.getClass(), "addURL", MethodType.methodType(void.class, URL.class));
            addUrl.invoke(plugin, jar);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        } catch (Exception e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** There {@code setAccessible} is still allowed for the classes of the JDK. */
    static void addUrlOnJava8(ClassLoader plugin, URL jar) throws ReflectiveOperationException {
        for (Class<?> type = plugin.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Method addUrl = type.getDeclaredMethod("addURL", URL.class);
                addUrl.setAccessible(true);
                addUrl.invoke(plugin, jar);
                return;
            } catch (NoSuchMethodException e) {
                // further up
            }
        }
        throw new NoSuchMethodException("addURL");
    }
}
