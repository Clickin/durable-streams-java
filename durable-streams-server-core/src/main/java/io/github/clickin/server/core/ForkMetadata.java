package io.github.clickin.server.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Only the lineage needs separate storage: each fork owns its data and stream configuration. */
final class ForkMetadata {
    record Origin(URI source, long offset, long subOffset) {}

    private final Object[] createLocks = Stream.generate(Object::new).limit(256).toArray();
    private final Map<URI, Origin> origins = new ConcurrentHashMap<>();
    private final Map<URI, Set<URI>> children = new ConcurrentHashMap<>();
    private final Path file;

    ForkMetadata(Path baseDir) {
        file = baseDir == null ? null : baseDir.resolve("forks.tsv");
        if (file == null || Files.notExists(file)) return;
        try (var reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\t");
                if (fields.length != 4) throw new IOException("Invalid fork metadata");
                add(URI.create(fields[0]), new Origin(URI.create(fields[1]),
                        Long.parseLong(fields[2]), Long.parseLong(fields[3])));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Object createLock(URI url) {
        return createLocks[Math.floorMod(url.hashCode(), createLocks.length)];
    }

    boolean related(URI url) {
        return origins.containsKey(url) || children.containsKey(url);
    }

    Origin origin(URI url) {
        return origins.get(url);
    }

    Set<URI> children(URI url) {
        return children.getOrDefault(url, Set.of());
    }

    void add(URI url, Origin origin) {
        origins.put(url, origin);
        children.computeIfAbsent(origin.source(), ignored -> new HashSet<>()).add(url);
    }

    void remove(URI url) {
        Origin origin = origins.remove(url);
        Set<URI> siblings = children.get(origin.source());
        siblings.remove(url);
        if (siblings.isEmpty()) children.remove(origin.source());
    }

    void save() throws IOException {
        if (file == null) return;
        Path temp = Files.createTempFile(file.getParent(), "forks", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                for (var entry : origins.entrySet()) {
                    Origin origin = entry.getValue();
                    // URI syntax excludes literal tabs and newlines.
                    writer.write(entry.getKey() + "\t" + origin.source() + "\t" + origin.offset() + "\t" + origin.subOffset());
                    writer.newLine();
                }
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
