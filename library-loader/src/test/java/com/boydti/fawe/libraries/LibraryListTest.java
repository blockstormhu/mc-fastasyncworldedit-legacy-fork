package com.boydti.fawe.libraries;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LibraryListTest {

    private static final String SHA = TestRepository.repeat("0123456789abcdef", 4);
    private static final String HEADER = LibraryList.HEADER + "\n";

    private static LibraryList withLibrary(String coordinates) throws LibraryException {
        return LibraryList.parse(HEADER + "library " + coordinates + " " + SHA + " 10 class-path\n");
    }

    private static List<Object> content(Library library) {
        return Arrays.asList(library.coordinates(), library.sha256(), library.size(), library.use(), library.unless(), library.relocated());
    }

    @Test
    void readsWhatItWrites() throws Exception {
        LibraryList list = new LibraryList(Collections.singletonMap("org.example.a", "my.lib.a"), Arrays.asList(
                new Library("org.example:a:1.0", SHA, 10, Library.Use.CLASS_PATH, null, SHA),
                new Library("org.example:b:1.0-rc.1:linux-x86_64", SHA, 20, Library.Use.CLASS_PATH, "org.example.b.B$Inner", null),
                new Library("org.example:c:2", SHA, 30, Library.Use.RELOCATOR, null, null),
                new Library("org.example:d:2+build.5", SHA, 40, Library.Use.FILE, null, null)));

        LibraryList read = LibraryList.parse(list.format());
        assertEquals(list.relocations(), read.relocations());
        assertEquals(list.libraries().stream().map(LibraryListTest::content).collect(Collectors.toList()),
                read.libraries().stream().map(LibraryListTest::content).collect(Collectors.toList()));
        assertEquals("org/example/b/1.0-rc.1/b-1.0-rc.1-linux-x86_64.jar", list.libraries().get(1).path());
    }

    @Test
    void ignoresCommentsEmptyLinesAndWindowsLineEnds() throws Exception {
        assertEquals(1, LibraryList.parse(HEADER.replace("\n", "\r\n") + "\r\n# a comment\r\nlibrary a:b:1 " + SHA + " 10 file\r\n").libraries().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "..:evil:1", "a..b:evil:1", ".a:evil:1", "a.:evil:1", "a:..:1", "a:evil:..", "a:evil:1:..", "a:evil:1..2",
            "../../plugins:evil:1", "a/b:evil:1", "a:../../../Evil:1", "a:evil:../../1", "a:evil:1:../x", "a\\b:evil:1", "a:e\\vil:1",
            "a:evil:1:c:d", "a:evil", "a", ":evil:1", "a::1", "a:evil:", "a:evil:1:",
            "https://evil.example/x:evil:1", "a:evil:1?x=y", "a:evil:1#x", "a:%2e%2e:1", "a:evil:1@host", "a:evil\u0000:1", "a:evil\u202e:1", "ä:evil:1"
    })
    void refusesCoordinatesThatAreNotPlainMavenOnes(String coordinates) {
        assertThrows(LibraryException.class, () -> withLibrary(coordinates));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "library a:b:1 SHA 10", "library a:b:1 SHA 0 file", "library a:b:1 SHA -5 file", "library a:b:1 SHA 1e3 file",
            "library a:b:1 SHA 99999999999999999999 file", "library a:b:1 SHA 67108865 file", "library a:b:1 abc 10 file",
            "library a:b:1 SHA 10 run", "library a:b:1 SHA 10 file extra", "library a:b:1 SHA 10 class-path url=https://evil.example/x.jar",
            "library a:b:1 SHA 10 class-path unless=../x", "library a:b:1 SHA 10 class-path unless=a.B unless=a.C",
            "library a:b:1 SHA 10 class-path relocated=xyz", "library a:b:1 SHA 10 file unless=a.B", "library a:b:1 SHA 10 relocator relocated=SHA",
            "library  a:b:1 SHA 10 file", "relocate org.example", "relocate ../a b.c", "relocate org.example a.b c", "repository https://evil.example/"
    })
    void refusesLinesItDoesNotKnow(String line) {
        LibraryException refused = assertThrows(LibraryException.class, () -> LibraryList.parse(HEADER + line.replace("SHA", SHA) + "\n"));
        assertTrue(refused.getMessage().contains("Line 2"), refused.getMessage());
    }

    @Test
    void refusesAnotherFormatAndTheSameLibraryTwice() {
        String library = "library a:b:1 " + SHA + " 10 file\n";
        for (String nothing : Arrays.asList("", "\n", "\r\n", "\n\n\n", " ")) {
            assertThrows(LibraryException.class, () -> LibraryList.parse(nothing));
        }
        assertThrows(LibraryException.class, () -> LibraryList.parse("blockstorm-libraries 2\n" + library));
        assertThrows(LibraryException.class, () -> LibraryList.parse(HEADER + library + library));
        assertThrows(LibraryException.class, () -> LibraryList.parse(HEADER + "relocate a.b c.d\nrelocate a.b e.f\n"));
    }

    @Test
    void limitsNumberSizeAndLength() throws Exception {
        StringBuilder many = new StringBuilder(HEADER);
        for (int i = 0; i < LibraryList.MAX_LIBRARIES; i++) {
            many.append("library a:b").append(i).append(":1 ").append(SHA).append(" 10 file\n");
        }
        assertEquals(LibraryList.MAX_LIBRARIES, LibraryList.parse(many.toString()).libraries().size());
        assertThrows(LibraryException.class, () -> LibraryList.parse(many + "library a:b:1 " + SHA + " 10 file\n"));

        StringBuilder big = new StringBuilder(HEADER);
        for (int i = 0; i < 4; i++) {
            big.append("library a:b").append(i).append(":1 ").append(SHA).append(" 67108864 file\n");
        }
        assertEquals(4, LibraryList.parse(big.toString()).libraries().size());
        assertThrows(LibraryException.class, () -> LibraryList.parse(big + "library a:b:1 " + SHA + " 1 file\n"));

        byte[] endless = (HEADER + TestRepository.repeat("#\n", LibraryList.MAX_LIST_BYTES)).getBytes();
        assertThrows(LibraryException.class, () -> LibraryList.read(new ByteArrayInputStream(endless)));
    }

    @Test
    void leavesOutWhatTheServerHas() throws Exception {
        LibraryList list = LibraryList.parse(HEADER
                + "library a:own:1 " + SHA + " 10 class-path unless=org.example.Missing\n"
                + "library a:server:1 " + SHA + " 10 class-path unless=" + LibraryListTest.class.getName() + "\n");

        assertEquals(Collections.singletonList("a:own:1"), list.neededOn(LibraryListTest.class.getClassLoader()).stream()
                .map(Library::coordinates).collect(Collectors.toList()));
        assertEquals(2, list.neededOn(ClassLoader.getSystemClassLoader().getParent()).size());
    }
}
