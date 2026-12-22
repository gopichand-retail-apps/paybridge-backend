package com.paybridge.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WebhookSignatureService {
  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final String TIMESTAMP_PREFIX = "t=";
  private static final String MAC_PREFIX = "v1=";
  private final byte[] key;

  public WebhookSignatureService(
      @Value("${paybridge.webhook.secret:}") String configuredSecret,
      @Value("${paybridge.require-webhook-secret:false}") boolean requireConfiguredSecret) {
    if (configuredSecret.isBlank() && requireConfiguredSecret) {
      throw new IllegalStateException("PAYBRIDGE_WEBHOOK_SECRET must be configured for this profile");
    }
    if (configuredSecret.isBlank()) {
      key = new byte[32];
      new SecureRandom().nextBytes(key);
    } else {
      key = configuredSecret.getBytes(StandardCharsets.UTF_8);
      if (key.length < 32) {
        throw new IllegalStateException("PAYBRIDGE_WEBHOOK_SECRET must contain at least 32 bytes");
      }
    }
  }

  /** Returns the header value "t=&lt;unix seconds&gt;,v1=&lt;hex HMAC-SHA256 of t + "." + body&gt;". */
  public String sign(byte[] payload, long timestampSeconds) {
    return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(mac(payload, timestampSeconds));
  }

  /** Returns the signed timestamp when the header carries a valid MAC for this body, otherwise empty. */
  public OptionalLong verify(byte[] payload, String header) {
    if (header == null) return OptionalLong.empty();
    String[] parts = header.split(",", -1);
    if (parts.length != 2 || !parts[0].startsWith(TIMESTAMP_PREFIX) || !parts[1].startsWith(MAC_PREFIX)) {
      return OptionalLong.empty();
    }
    try {
      long timestamp = Long.parseLong(parts[0].substring(TIMESTAMP_PREFIX.length()));
      byte[] provided = HexFormat.of().parseHex(parts[1].substring(MAC_PREFIX.length()));
      boolean valid = MessageDigest.isEqual(mac(payload, timestamp), provided);
      return valid ? OptionalLong.of(timestamp) : OptionalLong.empty();
    } catch (IllegalArgumentException exception) {
      return OptionalLong.empty();
    }
  }

  private byte[] mac(byte[] payload, long timestampSeconds) {
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
      mac.update((timestampSeconds + ".").getBytes(StandardCharsets.UTF_8));
      return mac.doFinal(payload);
    } catch (Exception exception) {
      throw new IllegalStateException("Webhook signing is unavailable", exception);
    }
  }
}
