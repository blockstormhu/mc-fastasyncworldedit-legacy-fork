package com.boydti.fawe.libraries;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The folder with a plugin's libraries, filled from Maven Central.
 * <p>
 * A file gets its name only after its checksum was right, by a rename. So several servers can share the folder, and a
 * server that dies in between leaves nothing that looks finished.
 */
public final class LibraryStore {

    static final String MAVEN_CENTRAL = "https://repo1.maven.org/maven2/";
    static final String UNFINISHED = ".part";

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final Duration LEFTOVER_AGE = Duration.ofDays(1);

    private final Path folder;
    private final String repository;
    private final long[] pausesMs;
    private final long deadlineNanos;
    private final Consumer<String> log;

    /** @param limit how long all downloads together may take */
    public LibraryStore(Path folder, Duration limit, Consumer<String> log) {
        this(folder, limit, log, MAVEN_CENTRAL, 1_000, 4_000);
    }

    /** @param pausesMs the waits before the second, third, ... try */
    LibraryStore(Path folder, Duration limit, Consumer<String> log, String repository, long... pausesMs) {
        this.folder = folder.toAbsolutePath().normalize();
        this.repository = repository;
        this.pausesMs = pausesMs;
        this.deadlineNanos = System.nanoTime() + limit.toNanos();
        this.log = log;
    }

    Path folder() {
        return folder;
    }

    Path file(Library library) {
        return folder.resolve(library.path());
    }

    /** Whether the file is there and exactly the one the build used. */
    public boolean has(Library library) {
        Path file = file(library);
        try {
            return Files.isRegularFile(file) && Files.size(file) == library.size() && sha256(file).equals(library.sha256());
        } catch (IOException e) {
            return false;
        }
    }

    /** Gives back the checked file, and downloads it first if it is missing or not the right one. */
    public Path fetch(Library library) throws LibraryException {
        Path file = file(library);
        if (has(library)) {
            return file;
        }
        if (Files.exists(file)) {
            log.accept(file + " is damaged or was changed. It is not used, but downloaded again.");
        }

        for (int attempt = 0; ; attempt++) {
            try {
                download(library, file);
                return file;
            } catch (IOException e) {
                if (attempt == pausesMs.length || remainingMs(library) <= pausesMs[attempt]) {
                    throw new LibraryException(library.fileName() + " could not be downloaded from "
                            + URI.create(repository).getHost(), e);
                }
                pause(pausesMs[attempt]);
            }
        }
    }

    /** @throws IOException when another try may help */
    private void download(Library library, Path file) throws IOException, LibraryException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(repository + library.path()).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout((int) Math.min(CONNECT_TIMEOUT_MS, remainingMs(library)));
        connection.setReadTimeout((int) Math.min(READ_TIMEOUT_MS, remainingMs(library)));
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "plugin-library-loader");
        Path unfinished = unfinished(file);

        try {
            int status = connection.getResponseCode();
            if (status == 429 || status >= 500) {
                throw new IOException("the server answered " + status);
            }
            if (status != 200) {
                throw new LibraryException(library.fileName() + " was not downloaded: the server answered " + status
                        + (status / 100 == 3 ? ", which would lead to another address" : ""));
            }
            try (InputStream input = connection.getInputStream()) {
                receive(library, input, unfinished);
            }
            finish(unfinished, file, () -> has(library));
        } catch (IOException | LibraryException e) {
            connection.disconnect(); // after a good answer it stays open for the next file
            throw e;
        } finally {
            deleteQuietly(unfinished);
        }
    }

    private void receive(Library library, InputStream input, Path unfinished) throws IOException, LibraryException {
        MessageDigest digest = newSha256();
        long received = 0;

        try (OutputStream output = create(unfinished)) {
            byte[] buffer = new byte[65536];
            for (int read; (read = input.read(buffer)) != -1; ) {
                received += read;
                if (received > library.size()) {
                    throw new LibraryException(library.fileName() + " was not downloaded: the file is larger than it should be");
                }
                remainingMs(library); // throws when the time is up
                digest.update(buffer, 0, read);
                try {
                    output.write(buffer, 0, read);
                } catch (IOException e) {
                    throw cannotWrite(e);
                }
            }
        }
        if (received < library.size()) {
            throw new IOException("the connection ended after " + received + " of " + library.size() + " bytes");
        }
        if (!hex(digest.digest()).equals(library.sha256())) {
            throw new LibraryException(library.fileName() + " was not used: its checksum is not the one of the plugin's build");
        }
    }

    /** A new file next to {@code file}, for writing; {@link #finish} gives it its name. */
    Path unfinished(Path file) {
        return file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + UNFINISHED);
    }

    /**
     * A new file that only the server's own user can write, whatever the umask says: between the check and the use of a
     * library nobody else may change it. Windows and others without such rights use those of the folder above.
     */
    OutputStream create(Path unfinished) throws LibraryException {
        try {
            Path dataFolder = folder.getParent();
            if (dataFolder != null && !Files.isDirectory(dataFolder)) {
                Files.createDirectories(dataFolder); // not ours alone, so with the usual rights
            }
            Files.createDirectories(unfinished.getParent(), rights("rwxr-xr-x"));
            Files.createFile(unfinished, rights("rw-r--r--"));
            return Files.newOutputStream(unfinished, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw cannotWrite(e);
        }
    }

    private FileAttribute<?>[] rights(String rights) {
        return !folder.getFileSystem().supportedFileAttributeViews().contains("posix") ? new FileAttribute<?>[0]
                : new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(rights))};
    }

    /**
     * Moves the checked file into place in one step.
     *
     * @param isRight whether {@code file} is the right one now
     */
    void finish(Path unfinished, Path file, BooleanSupplier isRight) throws LibraryException {
        try {
            Files.move(unfinished, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Windows does not replace a file that another server has open, but then that server has put it there
            if (!isRight.getAsBoolean()) {
                throw cannotWrite(e);
            }
        }
    }

    LibraryException cannotWrite(IOException e) {
        return new LibraryException("The folder " + folder + " cannot be written, or the disk is full", e);
    }

    /** What a server that was killed while it wrote has left. Younger files may belong to a server that writes right now. */
    void deleteLeftovers() {
        if (!Files.isDirectory(folder)) {
            return;
        }
        FileTime limit = FileTime.from(Instant.now().minus(LEFTOVER_AGE));
        try (Stream<Path> files = Files.walk(folder.toRealPath())) { // it may be a link, which walk would not follow
            List<Path> unfinished = files.filter(file -> file.getFileName().toString().endsWith(UNFINISHED))
                    .collect(Collectors.toList());
            for (Path file : unfinished) {
                if (Files.getLastModifiedTime(file).compareTo(limit) < 0) {
                    deleteQuietly(file);
                }
            }
        } catch (IOException | UncheckedIOException e) {
            // they only take up space
        }
    }

    static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // only takes up space
        }
    }

    /** @throws LibraryException when no time is left */
    private long remainingMs(Library library) throws LibraryException {
        long remaining = Duration.ofNanos(deadlineNanos - System.nanoTime()).toMillis();
        if (remaining <= 0) {
            throw new LibraryException(library.fileName() + " was not downloaded: it took too long");
        }
        return remaining;
    }

    private static void pause(long ms) throws LibraryException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LibraryException("The download was interrupted", e);
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest = newSha256();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int read; (read = input.read(buffer)) != -1; ) {
                digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    static String sha256(byte[] content) {
        return hex(newSha256().digest(content));
    }

    static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }
}
