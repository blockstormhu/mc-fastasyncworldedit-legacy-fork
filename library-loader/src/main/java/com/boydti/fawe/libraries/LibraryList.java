package com.boydti.fawe.libraries;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The libraries a jar needs but does not contain. The build writes the list into the jar, {@link LibraryTool} says how.
 * <p>
 * The updater reads it from jars that somebody else may have made, so everything in it is checked here: it can name
 * nothing but files of a Maven repository, and only a limited number and size of them.
 */
public final class LibraryList {

    public static final String RESOURCE = "META-INF/blockstorm/libraries.txt";

    static final String HEADER = "blockstorm-libraries 1";
    static final int MAX_LIST_BYTES = 256 * 1024;
    static final int MAX_LIBRARIES = 200;
    static final long MAX_LIBRARY_BYTES = 64L * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 256L * 1024 * 1024;

    // no empty part and no part of dots only, so the path made of them cannot leave its folder
    private static final String NAME = "[A-Za-z0-9_-][A-Za-z0-9_+-]*(\\.[A-Za-z0-9_+-]+)*";
    private static final Pattern COORDINATES = Pattern.compile(
            "[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*:" + NAME + ":" + NAME + "(:" + NAME + ")?");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SIZE = Pattern.compile("[1-9][0-9]{0,11}");
    private static final Pattern JAVA_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+");
    private static final int MAX_LINE = 1000;

    private final Map<String, String> relocations;
    private final List<Library> libraries;

    public LibraryList(Map<String, String> relocations, List<Library> libraries) {
        this.relocations = Collections.unmodifiableMap(new LinkedHashMap<>(relocations));
        this.libraries = Collections.unmodifiableList(new ArrayList<>(libraries));
    }

    public Map<String, String> relocations() {
        return relocations;
    }

    public List<Library> libraries() {
        return libraries;
    }

    /** @return {@code null} if this plugin's jar has no list, because its libraries are inside */
    static LibraryList ofThisJar() throws LibraryException {
        try (InputStream input = LibraryList.class.getResourceAsStream("/" + RESOURCE)) {
            return input == null ? null : read(input);
        } catch (IOException e) {
            throw new LibraryException("The plugin's jar cannot be read", e);
        }
    }

    public static LibraryList read(InputStream input) throws IOException, LibraryException {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int read; (read = input.read(buffer)) != -1; ) {
            content.write(buffer, 0, read);
            if (content.size() > MAX_LIST_BYTES) {
                throw new LibraryException("The list of libraries is too long");
            }
        }
        return parse(new String(content.toByteArray(), StandardCharsets.UTF_8));
    }

    static LibraryList parse(String text) throws LibraryException {
        String[] lines = text.split("\r?\n", -1); // without -1 there is no first line in a text of nothing but line breaks
        if (!lines[0].equals(HEADER)) {
            throw new LibraryException("The list of libraries is damaged, or made for a newer version");
        }

        Map<String, String> relocations = new LinkedHashMap<>();
        List<Library> libraries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long totalBytes = 0;

        for (int i = 1; i < lines.length; i++) {
            if (lines[i].codePoints().allMatch(Character::isWhitespace) || lines[i].startsWith("#")) {
                continue;
            }
            String[] fields = lines[i].length() > MAX_LINE ? new String[0] : lines[i].split(" ");
            boolean valid = false;

            if (fields.length == 3 && fields[0].equals("relocate") && matches(JAVA_NAME, fields[1], fields[2])) {
                valid = relocations.put(fields[1], fields[2]) == null;
            } else if (fields.length >= 5 && fields[0].equals("library")) {
                Library library = library(fields);
                valid = library != null && seen.add(library.coordinates());
                if (valid) {
                    libraries.add(library);
                    totalBytes += library.size();
                }
            }

            if (!valid) {
                throw new LibraryException("Line " + (i + 1) + " of the list of libraries is not valid");
            }
            if (libraries.size() > MAX_LIBRARIES || totalBytes > MAX_TOTAL_BYTES) {
                throw new LibraryException("The list names more than " + MAX_LIBRARIES + " libraries or more than "
                        + MAX_TOTAL_BYTES / 1024 / 1024 + " MB");
            }
        }
        return new LibraryList(relocations, libraries);
    }

    /** {@code library <coordinates> <sha256> <size> <use> [unless=<class>] [relocated=<fingerprint>]} */
    private static Library library(String[] fields) {
        if (!matches(COORDINATES, fields[1]) || !matches(SHA256, fields[2]) || !matches(SIZE, fields[3])
                || Long.parseLong(fields[3]) > MAX_LIBRARY_BYTES) {
            return null;
        }

        Library.Use use = null;
        for (Library.Use known : Library.Use.values()) {
            if (name(known).equals(fields[4])) {
                use = known;
            }
        }

        String unless = null;
        String relocated = null;
        for (int i = 5; i < fields.length; i++) {
            String[] option = fields[i].split("=", 2);
            if (option[0].equals("unless") && unless == null && option.length == 2 && matches(JAVA_NAME, option[1])) {
                unless = option[1];
            } else if (option[0].equals("relocated") && relocated == null && option.length == 2 && matches(SHA256, option[1])) {
                relocated = option[1];
            } else {
                return null;
            }
        }
        boolean optionsFit = use == Library.Use.CLASS_PATH || unless == null && relocated == null;
        return use == null || !optionsFit ? null
                : new Library(fields[1], fields[2], Long.parseLong(fields[3]), use, unless, relocated);
    }

    String format() {
        StringBuilder text = new StringBuilder(HEADER).append('\n');
        relocations.forEach((from, to) -> text.append("relocate ").append(from).append(' ').append(to).append('\n'));
        for (Library library : libraries) {
            text.append("library ").append(library.coordinates()).append(' ').append(library.sha256()).append(' ')
                    .append(library.size()).append(' ').append(name(library.use()))
                    .append(library.unless() == null ? "" : " unless=" + library.unless())
                    .append(library.relocated() == null ? "" : " relocated=" + library.relocated())
                    .append('\n');
        }
        return text.toString();
    }

    /** Everything except what the server itself has. {@code server} must not see plugins: one of them may have it today and be gone tomorrow. */
    public List<Library> neededOn(ClassLoader server) {
        return libraries.stream()
                .filter(library -> library.unless() == null
                        || server.getResource(library.unless().replace('.', '/') + ".class") == null)
                .collect(Collectors.toList());
    }

    private static String name(Library.Use use) {
        return use.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static boolean matches(Pattern pattern, String... texts) {
        for (String text : texts) {
            if (!pattern.matcher(text).matches()) {
                return false;
            }
        }
        return true;
    }
}
