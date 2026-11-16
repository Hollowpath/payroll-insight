package com.portfolio.hrpayroll.payroll.document;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * Private object storage for issued payslip PDFs (plan section 9). Keys are {@code {documentId}/{attemptToken}.pdf}; a key is
 * written once and never overwritten. Later adapters (S3) implement the same contract; nothing here is publicly addressable.
 */
public interface DocumentStore {
    /** Writes the bytes durably and publishes them atomically at the key; throws if the key already exists. */
    void write(String key, byte[] bytes) throws IOException;

    byte[] read(String key) throws IOException;

    boolean exists(String key);

    /** Every stored file, including leftover temporary files from a crashed write (their keys end in {@code .tmp}). */
    List<StoredFile> list() throws IOException;

    void delete(String key) throws IOException;

    record StoredFile(String key, Instant lastModified) {}
}
