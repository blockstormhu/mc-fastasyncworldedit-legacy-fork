package com.boydti.fawe.libraries;

/** One library of a plugin, exactly as the plugin's build resolved it. */
public final class Library {

    public enum Use {
        /** The plugin finds its classes. */
        CLASS_PATH,
        /** Only needed to rename the packages of the others. */
        RELOCATOR,
        /** Only kept as a file, the plugin opens it itself: {@link LibraryLoader#open}. */
        FILE
    }

    private final String coordinates;
    private final String sha256;
    private final long size;
    private final Use use;
    private final String unless;
    private final String relocated;

    /**
     * @param coordinates {@code group:artifact:version}, or {@code group:artifact:version:classifier}
     * @param sha256      checksum of the file on Maven Central
     * @param size        its length in bytes
     * @param unless      a class; a server that has it brings this library itself. {@code null}: no server does
     * @param relocated   fingerprint of the library once its packages are renamed. {@code null}: it is used as it is
     */
    public Library(String coordinates, String sha256, long size, Use use, String unless, String relocated) {
        this.coordinates = coordinates;
        this.sha256 = sha256;
        this.size = size;
        this.use = use;
        this.unless = unless;
        this.relocated = relocated;
    }

    public String coordinates() {
        return coordinates;
    }

    public String sha256() {
        return sha256;
    }

    public long size() {
        return size;
    }

    public Use use() {
        return use;
    }

    public String unless() {
        return unless;
    }

    public String relocated() {
        return relocated;
    }

    /** {@code group:artifact} */
    String module() {
        String[] parts = coordinates.split(":");
        return parts[0] + ":" + parts[1];
    }

    String fileName() {
        String[] parts = coordinates.split(":");
        return parts[1] + "-" + parts[2] + (parts.length > 3 ? "-" + parts[3] : "") + ".jar";
    }

    /** Where the file is, on Maven Central and in the plugin's folder: {@code org/yaml/snakeyaml/2.7/snakeyaml-2.7.jar}. */
    String path() {
        String[] parts = coordinates.split(":");
        return parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + fileName();
    }
}
