package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.document.LocalDocumentStore;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The local private store: durable atomic publish, no overwrite, no escape from its root, crash leftovers never visible as documents. */
class LocalDocumentStoreTest {
    @TempDir Path root;

    String key() {
        return UUID.randomUUID() + "/" + UUID.randomUUID() + ".pdf";
    }

    @Test
    void writesReadsAndNeverOverwritesAKey() throws IOException {
        LocalDocumentStore s = new LocalDocumentStore(root.toString());
        String k = key();
        s.write(k, new byte[] {1, 2, 3});
        assertThat(s.exists(k)).isTrue();
        assertThat(s.read(k)).containsExactly(1, 2, 3);
        assertThrows(FileAlreadyExistsException.class, () -> s.write(k, new byte[] {9}));
        assertThat(s.read(k)).containsExactly(1, 2, 3);                        // untouched
        try (var files = Files.list(root.resolve(k).getParent())) {
            assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));   // no temp file left behind
        }
        assertThat(s.list()).extracting(LocalDocumentStore.StoredFile::key).containsExactly(k);
    }

    @Test
    void aCrashedWriteLeavesOnlyATempFileThatIsNeverADocument() throws IOException {
        LocalDocumentStore s = new LocalDocumentStore(root.toString());
        String k = key();
        Path dir = root.resolve(k).getParent();
        Files.createDirectories(dir);
        Path temp = dir.resolve(k.substring(37) + "." + UUID.randomUUID() + ".tmp");     // what a crash between temp write and publish leaves
        Files.write(temp, new byte[] {7});
        assertThat(s.exists(k)).isFalse();
        assertThrows(IOException.class, () -> s.read(k));
        assertThat(s.list()).hasSize(1);                                               // visible to the janitor, but not under the real key
        assertThat(s.list().get(0).key()).endsWith(".tmp");
        s.write(k, new byte[] {1});                                                    // a retry still publishes cleanly
        assertThat(s.read(k)).containsExactly(1);
    }

    @Test
    void refusesKeysThatCouldEscapeTheRoot() {
        LocalDocumentStore s = new LocalDocumentStore(root.toString());
        for (String bad : new String[] {"../x.pdf", "a/../../b.pdf", "/etc/passwd", "x.pdf", UUID.randomUUID() + "/..", null, ""}) {
            assertThrows(IllegalArgumentException.class, () -> s.write(bad, new byte[] {1}));
            assertThrows(IllegalArgumentException.class, () -> s.read(bad));
        }
    }
}
