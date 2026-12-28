package com.boydti.fawe.libraries;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LibraryStoreTest {

    private static final byte[] CONTENT = TestRepository.repeat("the right content of the library", 5000).getBytes();

    @TempDir
    Path folder;
    private TestRepository central;
    private final List<String> log = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        central = new TestRepository();
    }

    @AfterEach
    void stop() {
        central.close();
    }

    private LibraryStore store() {
        return store(Duration.ofSeconds(30));
    }

    private LibraryStore store(Duration limit) {
        return new LibraryStore(folder, limit, log::add, central.url(), 1, 1);
    }

    private String refused(LibraryStore store, Library library) throws IOException {
        String message = assertThrows(LibraryException.class, () -> store.fetch(library)).getMessage();
        assertFalse(store.has(library));
        assertEquals(Collections.emptyList(), files(), "nothing may be left behind");
        return message;
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).collect(Collectors.toList());
        }
    }

    /** Java asks the proxy selector for the way to an address, so this one sees the address, and nothing goes out. */
    @Test
    void productionAsksOnlyMavenCentralOverHttpsAndNotForLong() {
        Library library = TestRepository.library("org.example:good:1.0", CONTENT);
        ProxySelector before = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                throw new IllegalStateException(uri.toString());
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException e) {
                // nothing is ever connected
            }
        });
        try {
            LibraryStore store = new LibraryStore(folder, LibraryLoader.TIME_LIMIT, log::add);
            String asked = assertThrows(RuntimeException.class, () -> store.fetch(library)).getMessage();
            assertTrue(asked.endsWith("https://repo1.maven.org/maven2/org/example/good/1.0/good-1.0.jar"), asked);

            LibraryStore noTime = new LibraryStore(folder, Duration.ZERO, log::add);
            assertTrue(assertThrows(LibraryException.class, () -> noTime.fetch(library)).getMessage().contains("too long"));
        } finally {
            ProxySelector.setDefault(before);
        }
        assertEquals(Duration.ofMinutes(5), LibraryLoader.TIME_LIMIT);
    }

    /** Windows does not replace a file that another server has open. */
    @Test
    void acceptsTheFileOfAnotherServerWhenItsOwnCannotBeMoved() throws Exception {
        Path file = folder.resolve("library.jar");
        Path gone = store().unfinished(file);

        store().finish(gone, file, () -> true);

        assertTrue(assertThrows(LibraryException.class, () -> store().finish(gone, file, () -> false)).getMessage().contains("cannot be written"));
    }

    @Test
    void downloadsOnceAndTellsNothingAboutTheServer() throws Exception {
        Library library = central.put("org.example:good:1.0", CONTENT);

        Path file = store().fetch(library);
        assertEquals(folder.resolve("org/example/good/1.0/good-1.0.jar"), file);
        assertArrayEquals(CONTENT, Files.readAllBytes(file));

        store().fetch(library);
        assertEquals(Collections.singletonList("org/example/good/1.0/good-1.0.jar"), central.requests);
        assertEquals(Collections.singletonList("plugin-library-loader"), central.userAgents);
        assertEquals(Collections.singletonList(file), files());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 100_000})
    void replacesAFileThatIsNotTheRightOne(int length) throws Exception {
        Library library = central.put("org.example:good:1.0", CONTENT);
        Path file = store().fetch(library);
        byte[] changed = CONTENT.clone();
        changed[17]++;
        Files.write(file, length == 1 ? changed : Arrays.copyOf(CONTENT, length));

        assertFalse(store().has(library));
        assertArrayEquals(CONTENT, Files.readAllBytes(store().fetch(library)));
        assertTrue(log.get(0).contains("damaged or was changed"), log.toString());
    }

    /** For example of another user. What cannot be read is not checked, so it is not the right one either. */
    @Test
    void replacesAFileThatItCannotRead() throws Exception {
        assumeTrue(folder.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Library library = central.put("org.example:good:1.0", CONTENT);
        Path file = store().fetch(library);
        Files.setPosixFilePermissions(file, Collections.emptySet());
        assumeFalse(Files.isReadable(file), "root reads everything");

        assertFalse(store().has(library));
        assertArrayEquals(CONTENT, Files.readAllBytes(store().fetch(library)));
    }

    @Test
    void refusesAnotherContentOfTheSameLength() throws Exception {
        Library library = central.put("org.example:evil:1.0", CONTENT);
        byte[] evil = CONTENT.clone();
        evil[17]++;
        central.answer(library, exchange -> {
            exchange.sendResponseHeaders(200, evil.length);
            exchange.getResponseBody().write(evil);
        });

        assertTrue(refused(store(), library).contains("checksum"));
        assertEquals(1, central.requests.size(), "asking again does not help");
    }

    @Test
    void stopsWhenMoreComesThanItShould() throws Exception {
        Library library = TestRepository.library("org.example:endless:1.0", CONTENT);
        AtomicInteger sent = new AtomicInteger();
        central.answer(library, exchange -> {
            exchange.sendResponseHeaders(200, 0);
            for (int i = 0; i < 1000; i++) {
                exchange.getResponseBody().write(new byte[1024 * 1024]);
                sent.incrementAndGet();
            }
        });

        assertTrue(refused(store(), library).contains("larger"));
        assertTrue(sent.get() < 100, "read on for " + sent + " MB");
    }

    @Test
    void doesNotFollowARedirect() throws Exception {
        Library library = TestRepository.library("org.example:moved:1.0", CONTENT);
        Library elsewhere = central.put("org.example:elsewhere:1.0", CONTENT);
        central.answer(library, exchange -> {
            exchange.getResponseHeaders().add("Location", central.url() + elsewhere.path());
            exchange.sendResponseHeaders(302, -1);
        });

        assertTrue(refused(store(), library).contains("another address"));
        assertEquals(Collections.singletonList(library.path()), central.requests);
    }

    @Test
    void doesNotAskAgainForAFileThatIsNotThere() throws Exception {
        assertTrue(refused(store(), TestRepository.library("org.example:missing:1.0", CONTENT)).contains("404"));
        assertEquals(1, central.requests.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    void triesAgainWhenTheServerIsBusy(int status) throws Exception {
        Library library = central.put("org.example:busy:1.0", CONTENT);
        AtomicInteger requests = new AtomicInteger();
        central.answer(library, exchange -> {
            if (requests.incrementAndGet() < 3) {
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(200, CONTENT.length);
                exchange.getResponseBody().write(CONTENT);
            }
        });

        assertArrayEquals(CONTENT, Files.readAllBytes(store().fetch(library)));
    }

    @Test
    void givesUpAfterThreeTriesWithGrowingPauses() throws Exception {
        Library library = TestRepository.library("org.example:down:1.0", CONTENT);
        List<Long> times = new ArrayList<>();
        central.answer(library, exchange -> {
            times.add(System.nanoTime());
            exchange.sendResponseHeaders(503, -1);
        });

        String message = refused(new LibraryStore(folder, Duration.ofSeconds(30), log::add, central.url(), 50, 300), library);

        assertTrue(message.contains("could not be downloaded") && message.contains("503"), message);
        assertEquals(3, times.size());
        assertTrue(times.get(1) - times.get(0) >= 50_000_000 && times.get(2) - times.get(1) >= 300_000_000, times.toString());
    }

    @Test
    void refusesHalfAFile() throws Exception {
        Library library = TestRepository.library("org.example:half:1.0", CONTENT);
        central.answer(library, exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(CONTENT, 0, CONTENT.length / 2);
        });

        assertTrue(refused(store(), library).contains("could not be downloaded"));
        assertEquals(3, central.requests.size());
    }

    @Test
    void saysSoWhenNobodyAnswers() throws Exception {
        int unused;
        try (ServerSocket socket = new ServerSocket(0)) {
            unused = socket.getLocalPort();
        }
        LibraryStore offline = new LibraryStore(folder, Duration.ofSeconds(30), log::add, "http://127.0.0.1:" + unused + "/", 1, 1);

        String message = refused(offline, TestRepository.library("org.example:offline:1.0", CONTENT));
        assertTrue(message.contains("offline-1.0.jar could not be downloaded from 127.0.0.1") && message.contains("ConnectException"), message);
    }

    @Test
    void stopsWaitingForASilentServer() throws Exception {
        Library library = TestRepository.library("org.example:silent:1.0", CONTENT);
        central.answer(library, exchange -> sleep(60_000));

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> refused(store(Duration.ofMillis(300)), library));
    }

    @Test
    void stopsWaitingForAServerThatSendsAFewBytesAtATime() {
        Library library = TestRepository.library("org.example:slow:1.0", CONTENT);
        central.answer(library, exchange -> {
            exchange.sendResponseHeaders(200, CONTENT.length);
            OutputStream body = exchange.getResponseBody();
            for (byte part : CONTENT) {
                body.write(part);
                body.flush();
                sleep(20);
            }
        });

        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertTrue(refused(store(Duration.ofMillis(400)), library).contains("too long")));
    }

    @Test
    void saysSoWhenTheFolderCannotBeWritten() throws Exception {
        Library library = central.put("org.example:good:1.0", CONTENT);
        Path notAFolder = Files.write(folder.resolve("file"), new byte[1]);
        LibraryStore store = new LibraryStore(notAFolder, Duration.ofSeconds(30), log::add, central.url(), 1, 1);

        String message = assertThrows(LibraryException.class, () -> store.fetch(library)).getMessage();
        assertTrue(message.contains(notAFolder + " cannot be written, or the disk is full"), message);
        assertEquals(1, central.requests.size(), "asking again does not help");
    }

    /** The usual way to give several servers one folder. Before Java 20, {@code createDirectories} does not like links. */
    @Test
    void theFoldersCanBeLinks() throws Exception {
        Library library = central.put("org.example:good:1.0", CONTENT);
        Path shared = Files.createDirectories(folder.resolve("shared/libraries"));
        try {
            Files.createSymbolicLink(folder.resolve("libraries"), shared);
            Files.createSymbolicLink(folder.resolve("Example"), folder.resolve("shared"));
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "no links here: " + e);
        }

        for (String name : Arrays.asList("libraries", "Example/libraries", "Example/new")) {
            Path file = new LibraryStore(folder.resolve(name), Duration.ofSeconds(30), log::add, central.url(), 1, 1).fetch(library);
            assertArrayEquals(CONTENT, Files.readAllBytes(file));
        }
        assertEquals(2, central.requests.size(), "the first two are the same folder");

        Path old = Files.write(shared.resolve("old" + LibraryStore.UNFINISHED), new byte[10]);
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
        new LibraryStore(folder.resolve("libraries"), Duration.ofSeconds(30), log::add, central.url(), 1, 1).deleteLeftovers();
        assertFalse(Files.exists(old));
    }

    @Test
    void manyServersCanFillOneFolderAtTheSameTime() throws Exception {
        List<Library> libraries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            libraries.add(central.put("org.example:shared" + i + ":1.0", (i + new String(CONTENT)).getBytes()));
        }
        ExecutorService servers = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> started = new ArrayList<>();
            for (int server = 0; server < 8; server++) {
                started.add(servers.submit(() -> {
                    LibraryStore store = new LibraryStore(folder, Duration.ofSeconds(30), line -> { }, central.url(), 1, 1);
                    for (Library library : libraries) {
                        assertEquals(library.sha256(), LibraryStore.sha256(store.fetch(library)));
                    }
                    return null;
                }));
            }
            for (Future<?> server : started) {
                server.get();
            }
        } finally {
            servers.shutdownNow();
        }
        assertEquals(5, files().size());
    }

    @Test
    void removesOnlyOldLeftovers() throws Exception {
        Library library = central.put("org.example:good:1.0", CONTENT);
        Path file = store().fetch(library);
        Path old = Files.write(store().unfinished(file), new byte[10]);
        Path young = Files.write(store().unfinished(file), new byte[10]);
        FileTime longAgo = FileTime.from(Instant.now().minus(Duration.ofDays(2)));
        Files.setLastModifiedTime(old, longAgo);
        Files.setLastModifiedTime(file, longAgo);

        store().deleteLeftovers();

        assertFalse(Files.exists(old));
        assertTrue(Files.exists(young), "another server may be writing it");
        assertTrue(Files.exists(file));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
