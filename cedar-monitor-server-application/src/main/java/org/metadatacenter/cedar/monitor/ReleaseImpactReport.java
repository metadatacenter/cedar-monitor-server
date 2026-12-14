package org.metadatacenter.cedar.monitor;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

/** Reads only operator-approved bytes. No paths, run identifiers or counts come from HTTP. */
public final class ReleaseImpactReport {
  private ReleaseImpactReport() {}

  private static final int LIMIT = 4096;
  private static final JsonMapper MAPPER = JsonMapper.builder()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
      .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
      .build();

  public record Counts(int templates, int fields, int membership, int metadataOrPath,
                       int unchanged, int pinned, int unresolved) {
    boolean valid() {
      long total = 0;
      for (int cell : List.of(membership, metadataOrPath, unchanged, pinned, unresolved)) {
        if (cell != 0 && cell < 5) return false;
        total += cell;
      }
      return templates >= 5 && fields >= templates && total == fields;
    }
  }

  /** Deliberately omits identifiers for the corpus and research run. */
  public record View(int schemaVersion, long generatedAt, String source, String policy,
                     String before, String after, boolean inventoryComplete, @Nullable Counts counts) {}

  private record Document(int schemaVersion, long generatedAt, String source, String policy,
                          String before, String after, String run, String corpus, String manifestSha256,
                          String fieldsSha256, String evaluationsSha256, boolean inventoryComplete,
                          @Nullable Counts counts) {
    @Nullable View validated(long now) {
      if (schemaVersion != 1 || generatedAt > now || generatedAt < now - 7 * 86400L
          || source == null || !source.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
          || !("DESCENDANTS".equals(policy) || "INCLUSIVE".equals(policy))
          || before == null || before.equals(after) || (counts != null && !counts.valid())) return null;
      for (String digest : new String[]{before, after, run, corpus, manifestSha256, fieldsSha256, evaluationsSha256}) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) return null;
      }
      return new View(schemaVersion, generatedAt, source, policy, before, after, inventoryComplete, counts);
    }
  }

  public static @Nullable View read(String file, String expectedDigest) {
    if (file.isBlank() || !expectedDigest.matches("[a-f0-9]{64}")) return null;
    try {
      Path path = Path.of(file);
      if (!path.isAbsolute() || !path.equals(path.normalize()) || !path.equals(path.toRealPath())
          || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > LIMIT) return null;
      byte[] bytes;
      try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
        bytes = input.readNBytes(LIMIT + 1);
      }
      if (bytes.length > LIMIT || !expectedDigest.equals(
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) return null;
      var tree = MAPPER.readTree(bytes);
      if (tree == null || !tree.path("inventoryComplete").isBoolean()
          || !tree.path("source").isTextual() || !tree.path("before").isTextual()
          || !tree.path("after").isTextual()) return null;
      if (tree.has("counts") && (!tree.path("counts").isObject() || tree.path("counts").size() != 7)) return null;
      return MAPPER.treeToValue(tree, Document.class).validated(Instant.now().getEpochSecond());
    } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException | SecurityException ex) {
      // Report absence, removal, expiry, invalid configuration and damaged input are indistinguishable.
      return null;
    }
  }
}
