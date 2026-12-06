package com.paybridge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class WebhookSignatureServiceTest {
  private static final String SECRET = "a".repeat(32);
  private static final byte[] BODY = "{\"eventId\":\"safe-event\"}".getBytes(StandardCharsets.UTF_8);
  private static final long SIGNED_AT = 1_700_000_000L;

  private final WebhookSignatureService signer = new WebhookSignatureService(SECRET, true);

  @Test
  void signsTheTimestampDotBodyAndReportsTheTimestampInTheHeader() throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((SIGNED_AT + ".").getBytes(StandardCharsets.UTF_8));
    String expected = "t=" + SIGNED_AT + ",v1=" + HexFormat.of().formatHex(mac.doFinal(BODY));

    assertEquals(expected, signer.sign(BODY, SIGNED_AT));
  }

  @Test
  void verifyReturnsTheSignedTimestampOnlyWhenTheMacMatchesTheBodyAndTheTimestamp() {
    String header = signer.sign(BODY, SIGNED_AT);

    assertEquals(OptionalLong.of(SIGNED_AT), signer.verify(BODY, header));
    assertTrue(signer.verify("{\"eventId\":\"other\"}".getBytes(StandardCharsets.UTF_8), header).isEmpty());
    String movedTimestamp = header.replace("t=" + SIGNED_AT, "t=" + (SIGNED_AT + 1));
    assertTrue(signer.verify(BODY, movedTimestamp).isEmpty());
    assertTrue(new WebhookSignatureService("b".repeat(32), true).verify(BODY, header).isEmpty());
  }

  @Test
  void rejectsMalformedMissingAndLegacyHeadersWithoutThrowing() {
    String mac = signer.sign(BODY, SIGNED_AT).substring(("t=" + SIGNED_AT + ",v1=").length());

    assertTrue(signer.verify(BODY, null).isEmpty());
    assertTrue(signer.verify(BODY, "").isEmpty());
    assertTrue(signer.verify(BODY, "sha256=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "v1=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "x=" + SIGNED_AT + ",v1=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT + ",x=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT).isEmpty());
    assertTrue(signer.verify(BODY, "t=abc,v1=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT + ",v1=not-hex").isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT + ",v1=" + mac + "00").isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT + ",v1=" + mac + ",v1=" + mac).isEmpty());
    assertTrue(signer.verify(BODY, "t=" + SIGNED_AT + ",t=" + SIGNED_AT + ",v1=" + mac).isEmpty());
    assertFalse(signer.verify(BODY, "t=" + SIGNED_AT + ",v1=" + mac).isEmpty());
  }

  @Test
  void reportsWhenTheHmacProviderIsUnavailable() {
    try (MockedStatic<Mac> provider = mockStatic(Mac.class)) {
      provider.when(() -> Mac.getInstance("HmacSHA256"))
          .thenThrow(new NoSuchAlgorithmException("HmacSHA256"));

      IllegalStateException exception =
          assertThrows(IllegalStateException.class, () -> signer.sign(new byte[] { 1 }, SIGNED_AT));

      assertEquals("Webhook signing is unavailable", exception.getMessage());
      assertInstanceOf(NoSuchAlgorithmException.class, exception.getCause());
    }
  }
}
