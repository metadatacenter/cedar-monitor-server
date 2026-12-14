package org.metadatacenter.cedar.monitor;

import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReleaseImpactReportTest {
  @TempDir Path temp;

  private static String digest(String text) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  @Test
  void requiresReviewedProjectionEvenIfFileDigestMatches() throws Exception {
    String fixture = Files.readString(Path.of(ResourceHelpers.resourceFilePath("release-impact.json")));
    assertEquals("01cff101f4db46221955c27b309e76fb9ec559f0b3056e0e2bc00b330ea50019", digest(fixture));
    long now = Instant.now().getEpochSecond();
    String fresh = fixture.replace("1800000000", Long.toString(now));
    Path file = temp.toRealPath().resolve("report.json");
    for (String invalid : List.of(
        fixture.replace("1800000000", Long.toString(now - 8 * 86400L)),
        fixture.replace("1800000000", Long.toString(now + 3600)),
        fresh.replace("EXAMPLE", "<script>"),
        fresh.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
        fresh.replace("\"fields\":25", "\"fields\":27"),
        fresh.replace("\"fields\":25", "\"fields\":21").replace("\"membership\":5", "\"membership\":1"),
        fresh.replace("\"fields\":25", "\"fields\":25,\"fields\":25"),
        fresh.replace("\"fields\":25", "\"fields\":25,\"instance\":0"),
        fresh.replace("\"fields\":25", "\"fields\":25.8"),
        fresh + " ".repeat(4096), fresh + "{}", "{}", "null")) {
      assertNotEquals(fresh, invalid);
      Files.writeString(file, invalid);
      assertNull(ReleaseImpactReport.read(file.toString(), digest(invalid)));
    }
    Files.writeString(file, fresh);
    assertNull(ReleaseImpactReport.read(file.toString(), "a".repeat(64)));
    var link = Files.createSymbolicLink(temp.resolve("link"), file);
    assertNull(ReleaseImpactReport.read(link.toString(), digest(fresh)));
    String hidden = fresh.replaceFirst("\"counts\":\\{[^}]+},", "");
    Files.writeString(file, hidden);
    var view = ReleaseImpactReport.read(file.toString(), digest(hidden));
    assertNotNull(view);
    assertNull(view.counts());
  }
}
