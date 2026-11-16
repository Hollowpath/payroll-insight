package com.portfolio.hrpayroll.payroll.document;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * A private directory on the local disk. A write goes to a temporary file in the target's own directory, is flushed to disk
 * ({@code fsync}) and only then moved into place atomically, so a crash can leave a stray {@code .tmp} file but never a
 * half-written document at a real key. Keys are validated so nothing can escape the root. The directory is created on first
 * write, never at startup.
 */
@Component
public class LocalDocumentStore implements DocumentStore {
    static final Pattern KEY = Pattern.compile("^[0-9a-f-]{36}/[0-9a-f-]{36}\\.pdf$");
    static final Pattern ANY_KEY = Pattern.compile("^[0-9a-f-]{36}/[0-9a-f-]{36}\\.pdf(\\.[0-9a-f-]{36}\\.tmp)?$");

    private final Path root;

    public LocalDocumentStore(@Value("${hrpayroll.documents.root:./data/documents}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    private Path resolve(String key, boolean allowTemp) {
        if (key == null || !(allowTemp ? ANY_KEY : KEY).matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid document key.");
        }
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("Invalid document key.");
        }
        return p;
    }

    @Override
    public void write(String key, byte[] bytes) throws IOException {
        Path target = resolve(key, false);
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            throw new FileAlreadyExistsException(key);
        }
        Path temp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) ch.write(buf);
                ch.force(true);
            }
            if (Files.exists(target)) {
                throw new FileAlreadyExistsException(key);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // a leftover temporary file is collected by the janitor
            }
            throw e;
        }
        try (FileChannel dir = FileChannel.open(target.getParent(), StandardOpenOption.READ)) {
            dir.force(true); // best effort: not supported for directories on every platform
        } catch (IOException | UnsupportedOperationException ignored) {
            // the file itself is already durable
        }
    }

    @Override
    public byte[] read(String key) throws IOException {
        return Files.readAllBytes(resolve(key, false));
    }

    @Override
    public boolean exists(String key) {
        return Files.isRegularFile(resolve(key, false));
    }

    @Override
    public List<StoredFile> list() throws IOException {
        List<StoredFile> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (Stream<Path> walk = Files.walk(root, 2)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String key = root.relativize(p).toString().replace('\\', '/');
                if (ANY_KEY.matcher(key).matches()) {
                    out.add(new StoredFile(key, Files.getLastModifiedTime(p).toInstant()));
                }
            }
        }
        return out;
    }

    @Override
    public void delete(String key) throws IOException {
        Files.deleteIfExists(resolve(key, true));
    }
}
