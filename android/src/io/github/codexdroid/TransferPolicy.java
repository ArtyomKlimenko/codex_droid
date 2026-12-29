package io.github.codexdroid;

import java.io.IOException;
import java.security.GeneralSecurityException;
import javax.net.ssl.SSLKeyException;
import javax.net.ssl.SSLPeerUnverifiedException;

/** Bounded retries for idempotent byte ranges only, including a short SSH reconnect. */
final class TransferPolicy {
  private static final long[] DELAYS = {350, 750, 1500, 3000};

  static boolean identityFailure(Throwable cause) {
    // A socket reset during the TLS handshake also surfaces as an SSLException.
    for (int i = 0; i < 12 && cause != null; i++, cause = cause.getCause()) {
      if (cause instanceof GeneralSecurityException
          || cause instanceof SSLPeerUnverifiedException
          || cause instanceof SSLKeyException) return true;
    }
    return false;
  }

  static long retryDelay(IOException error, int status, int failedAttempt, long elapsed) {
    if (failedAttempt >= DELAYS.length
        || elapsed >= 25000
        || identityFailure(error)
        || (status > 0 && status < 500)) return -1;
    return DELAYS[failedAttempt];
  }

  private TransferPolicy() {}
}
