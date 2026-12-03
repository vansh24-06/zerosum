package com.minipay.ledger.reconciliation;

import com.minipay.ledger.common.NotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;

/** The folder where settlement files arrive, one per day. */
@Component
public class SettlementFileStore {

    private final Path dir;

    public SettlementFileStore(@Value("${ledger.settlement.dir:settlement-files}") String dir) {
        this.dir = Path.of(dir);
    }

    public byte[] read(LocalDate date) {
        try {
            return Files.readAllBytes(path(date));
        } catch (NoSuchFileException e) {
            throw new NotFoundException("No settlement file for " + date);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes to a temporary file and renames it, so a reader never sees half a file. */
    public void write(LocalDate date, String csv) {
        try {
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, "incoming", ".tmp");
            try {
                Files.writeString(temp, csv);
                Files.move(temp, path(date), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path path(LocalDate date) {
        return dir.resolve(SettlementFile.fileName(date));
    }
}
