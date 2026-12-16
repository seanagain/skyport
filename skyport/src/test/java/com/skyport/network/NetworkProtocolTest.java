package com.skyport.network;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Guards ModNetworking.PROTOCOL_VERSION - the tag that decides whether a
 * player's copy of Skyport can talk to the server's.
 *
 * What makes a server-only update safe is that this tag only changes when
 * the messages do. Forgetting to bump it is invisible right up until a player
 * with the older pack opens a screen and it crashes - which is exactly what
 * happened silently at 1.0.2 and again at 1.1.0. Nothing checked, so this does.
 *
 * It works from the source rather than from the bytes: every line of the
 * serialization code (anything touching the buffer, called `buf` by
 * convention, which is enforced below), every payload file in full, and the
 * constant list of every enum sent by ordinal. Those are boiled down to a
 * fingerprint and compared with the one recorded for the current protocol
 * version. Comments and spacing do not count, so documenting a payload
 * never trips it.
 *
 * It errs toward false alarms - a renamed local variable in a read method
 * changes the fingerprint without changing a byte. That is the cheap way to
 * be wrong: read the change, and if nothing on the wire moved, record the
 * new fingerprint against the SAME version. The expensive way to be wrong is
 * the one this exists to stop.
 */
class NetworkProtocolTest {

    /**
     * The fingerprint each protocol version was released with. Never edit an
     * old entry - add one when the version moves.
     */
    private static final Map<String, String> RELEASED = Map.of(
            // Identical on the wire to 1.1.0 (checked by diffing every
            // serializer against the v1.1.0 tag when this test was written).
            "1", "707f3b5223b94a68"
    );

    @Test
    void theProtocolVersionMovesWhenTheMessagesDo() throws IOException {
        String fingerprint = fingerprint(sourceRoot());
        String recorded = RELEASED.get(ModNetworking.PROTOCOL_VERSION);

        if (recorded == null) {
            fail("No fingerprint is recorded for PROTOCOL_VERSION \""
                    + ModNetworking.PROTOCOL_VERSION + "\". Add this to RELEASED in "
                    + "NetworkProtocolTest:\n    \"" + ModNetworking.PROTOCOL_VERSION
                    + "\", \"" + fingerprint + "\"");
        }
        assertEquals(recorded, fingerprint,
                "The network messages changed but PROTOCOL_VERSION did not.\n"
                + "Players with the old jar would join and then crash or misread a screen.\n"
                + "  - If bytes on the wire changed: bump PROTOCOL_VERSION in ModNetworking,\n"
                + "    and add to RELEASED: \"<new version>\", \"" + fingerprint + "\"\n"
                + "    This release then needs a pack update.\n"
                + "  - If nothing on the wire changed (a rename, a refactor), replace the\n"
                + "    fingerprint for \"" + ModNetworking.PROTOCOL_VERSION + "\" with \""
                + fingerprint + "\".");
    }

    /**
     * A writer that names its buffer anything but `buf` would be invisible to
     * the line filter above, so a new serializer could change the format
     * without moving the fingerprint. Cheaper to insist on the name than to
     * parse Java.
     */
    @Test
    void everyBufferIsCalledBuf() throws IOException {
        Pattern parameter = Pattern.compile("FriendlyByteBuf\\s+(\\w+)\\s*[,)]");
        List<String> offenders = new ArrayList<>();
        for (Path file : javaFiles(sourceRoot())) {
            Matcher m = parameter.matcher(stripComments(Files.readString(file)));
            while (m.find()) {
                if (!m.group(1).equals("buf")) offenders.add(file.getFileName() + ": " + m.group(1));
            }
        }
        assertTrue(offenders.isEmpty(),
                "Name these FriendlyByteBuf parameters `buf`, or NetworkProtocolTest cannot see them: "
                + offenders);
    }

    // ---- fingerprinting ----

    private static final Pattern ENUM_ON_WIRE = Pattern.compile("readEnum\\(\\s*([\\w.]+)\\.class");

    static String fingerprint(Path root) throws IOException {
        // Sorted, so the order files come off the disk cannot matter.
        Map<String, String> parts = new TreeMap<>();
        TreeSet<String> enums = new TreeSet<>();
        Map<String, String> allSources = new TreeMap<>();

        for (Path file : javaFiles(root)) {
            String name = root.relativize(file).toString().replace('\\', '/');
            String source = stripComments(Files.readString(file));
            allSources.put(name, source);
            if (!source.contains("FriendlyByteBuf") && !source.contains("StreamCodec")) continue;

            if (name.startsWith("network/") && name.endsWith("Payload.java")) {
                // Payload files are nothing but their format - take all of it.
                parts.put(name, normalise(source));
            } else {
                // Elsewhere only the lines that touch the wire.
                StringBuilder lines = new StringBuilder();
                for (String line : source.split("\n")) {
                    if (line.matches(".*\\bbuf\\b.*") || line.contains("FriendlyByteBuf")
                            || line.contains("StreamCodec")) {
                        lines.append(normalise(line)).append('\n');
                    }
                }
                parts.put(name, lines.toString());
            }
            Matcher m = ENUM_ON_WIRE.matcher(source);
            while (m.find()) {
                String qualified = m.group(1);
                enums.add(qualified.substring(qualified.lastIndexOf('.') + 1));
            }
        }

        // Enums travel as their ordinal, so their constants - in order - are
        // part of the format: adding one in the middle changes what every
        // later number means.
        for (String enumName : enums) {
            parts.put("enum " + enumName, enumConstants(enumName, allSources));
        }

        StringBuilder all = new StringBuilder();
        parts.forEach((k, v) -> all.append("## ").append(k).append('\n').append(v).append('\n'));
        return sha256(all.toString()).substring(0, 16);
    }

    private static String enumConstants(String enumName, Map<String, String> sources) {
        Pattern declaration = Pattern.compile("\\benum\\s+" + enumName + "\\b[^{]*\\{([^;}]*)");
        List<String> found = new ArrayList<>();
        for (String source : sources.values()) {
            Matcher m = declaration.matcher(source);
            while (m.find()) found.add(normalise(m.group(1)));
        }
        if (found.size() != 1) {
            // Matched by simple name, so two enums sharing one would leave it
            // fingerprinting whichever came first - possibly the wrong one.
            fail("Enum " + enumName + " is sent over the network and has " + found.size()
                    + " declarations by that name; expected exactly one.");
        }
        return found.get(0);
    }

    private static Path sourceRoot() {
        // Gradle runs tests from the module directory; an IDE may use the
        // repository root instead.
        for (Path candidate : List.of(Path.of("src/main/java/com/skyport"),
                Path.of("skyport/src/main/java/com/skyport"))) {
            if (Files.isDirectory(candidate)) return candidate;
        }
        fail("Cannot find Skyport's source from " + Path.of("").toAbsolutePath());
        return null;
    }

    private static List<Path> javaFiles(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String stripComments(String source) {
        String noBlocks = source.replace("\r", "").replaceAll("(?s)/\\*.*?\\*/", "");
        return noBlocks.replaceAll("(?m)//.*$", "");
    }

    private static String normalise(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String sha256(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
