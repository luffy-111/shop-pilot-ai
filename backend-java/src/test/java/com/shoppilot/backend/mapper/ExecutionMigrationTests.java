package com.shoppilot.backend.mapper;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;
import static org.assertj.core.api.Assertions.*;

class ExecutionMigrationTests {
    @Test void v001RemainsByteIdenticalAndV002OnlyAddsTheApprovedColumn() throws Exception {
        Path migrations=Path.of("../database/migrations");
        byte[] initial=Files.readAllBytes(migrations.resolve("V001__initial_schema.sql"));
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(initial))).isEqualTo("2c9e45dc92b12970a6deaa26bd0e98b77e69ba7d8eb3ef642ff7ab38b579c9d0");
        String source=new String(initial,java.nio.charset.StandardCharsets.UTF_8);
        assertThat(Pattern.compile("CREATE TABLE ").matcher(source).results().count()).isEqualTo(10);
        assertThat(Pattern.compile("FOREIGN KEY").matcher(source).results().count()).isEqualTo(10);
        assertThat(Pattern.compile("CONSTRAINT ck_").matcher(source).results().count()).isEqualTo(38);
        String change=Files.readString(migrations.resolve("V002__add_execution_source.sql")).replaceAll("\\s+"," ").trim();
        assertThat(change).isEqualTo("ALTER TABLE agent_execution ADD COLUMN execution_source VARCHAR(32) NULL DEFAULT NULL, ALGORITHM=INSTANT;");
        assertThat(change).doesNotContain("USE ", "IF NOT EXISTS", "UPDATE ", "CREATE INDEX", "DROP ");
    }
}
