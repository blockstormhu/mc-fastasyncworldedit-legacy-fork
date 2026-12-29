package com.boydti.fawe.libraries;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

/**
 * Used by the build and by hand, never by a server.
 * <ul>
 *   <li>{@code write <description> <list> <folder>}: makes the list of the small jar, and a folder as the plugin will
 *       have it. The description has a line {@code relocate <from> <to>} for every package and a line
 *       {@code <use> <coordinates> <class or -> <file>} for every library.</li>
 *   <li>{@code download <folder>}: fills the folder of a server that has no internet, from the list in this jar.</li>
 * </ul>
 */
public final class LibraryTool {

    /** Has nothing itself, so all libraries are needed. */
    private static final ClassLoader NO_SERVER = new ClassLoader(null) {
    };

    private LibraryTool() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].equals("write")) {
            write(Paths.get(args[1]), Paths.get(args[2]), Paths.get(args[3]));
        } else if (args.length == 2 && args[0].equals("download")) {
            try {
                download(Paths.get(args[1]));
            } catch (LibraryException e) {
                System.err.println(e.getMessage());
                System.exit(1);
            }
        } else {
            System.err.println("Usage: java -cp <plugin jar> " + LibraryTool.class.getName() + " download <plugin's data folder>/" + LibraryLoader.FOLDER);
            System.exit(2);
        }
    }

    private static void download(Path folder) throws LibraryException {
        LibraryList list = LibraryList.ofThisJar();
        if (list == null) {
            System.out.println("This jar has its libraries inside, there is nothing to download.");
            return;
        }
        LibraryStore store = new LibraryStore(folder, Duration.ofMinutes(30), System.out::println);
        new LibraryLoader(list, store, System.out::println).load(NO_SERVER, jar -> { });
        System.out.println("All libraries are in " + store.folder());
    }

    static void write(Path description, Path target, Path folder) throws IOException, LibraryException, ReflectiveOperationException {
        Map<String, String> relocations = new LinkedHashMap<>();
        List<Library> libraries = new ArrayList<>();
        LibraryStore store = new LibraryStore(folder, Duration.ZERO, System.out::println);

        for (String line : Files.readAllLines(description)) {
            String[] fields = line.split(" ", 4);
            if (fields[0].equals("relocate")) {
                relocations.put(fields[1], fields[2]);
                continue;
            }
            Path file = Paths.get(fields[3]);
            Library library = new Library(fields[1], LibraryStore.sha256(file), Files.size(file),
                    Library.Use.valueOf(fields[0]), fields[2].equals("-") ? null : fields[2], null);
            libraries.add(library);
            Files.createDirectories(store.file(library).getParent());
            Files.copy(file, store.file(library), StandardCopyOption.REPLACE_EXISTING);
        }

        List<Path> tools = libraries.stream().filter(library -> library.use() == Library.Use.RELOCATOR).map(store::file)
                .collect(Collectors.toList());
        try (Relocator relocator = new Relocator(tools, relocations); Relocator unchanged = new Relocator(tools, Collections.emptyMap())) {
            for (int i = 0; i < libraries.size(); i++) {
                Library library = libraries.get(i);
                if (library.use() == Library.Use.CLASS_PATH && !relocations.isEmpty()) {
                    String relocated = fingerprint(relocator, store, library);
                    // a library that none of the relocations touches is used as it is
                    boolean touched = !relocated.equals(fingerprint(unchanged, store, library));
                    libraries.set(i, new Library(library.coordinates(), library.sha256(), library.size(), library.use(),
                            library.unless(), touched ? relocated : null));
                }
            }
        }

        for (Library library : libraries) {
            if (library.use() != Library.Use.FILE && library.relocated() == null) {
                refuseIfItBringsOthers(library, store.file(library));
            }
        }

        String text = new LibraryList(relocations, libraries).format();
        LibraryList list = LibraryList.parse(text); // what a plugin would refuse must not get into a jar
        Files.write(target, text.getBytes(StandardCharsets.UTF_8));
        new LibraryLoader(list, store, System.out::println).load(NO_SERVER, jar -> { });
    }

    /** Java would open the files next to the library that these two name, and no list has them. A renamed library has neither. */
    private static void refuseIfItBringsOthers(Library library, Path file) throws IOException, LibraryException {
        try (JarFile jar = new JarFile(file.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest != null && manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH) != null
                    || jar.getEntry("META-INF/INDEX.LIST") != null) {
                throw new LibraryException(library.coordinates() + " cannot be on the list, because it brings other files: it has a "
                        + "Class-Path in its manifest, or an INDEX.LIST. Rename its packages, then it loses both");
            }
        }
    }

    private static String fingerprint(Relocator relocator, LibraryStore store, Library library) throws IOException, ReflectiveOperationException {
        Path target = store.unfinished(store.file(library));
        try {
            relocator.relocate(store.file(library), target);
            return Relocator.fingerprint(target);
        } finally {
            LibraryStore.deleteQuietly(target);
        }
    }
}
