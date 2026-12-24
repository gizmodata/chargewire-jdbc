package com.gizmodata.chargewire.jdbc.client;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Browser sign-ins shared among the process's connections ({@code shareSignIn=true}): connections
 * to the same server, with the same TLS settings and the same {@code signInKey}, use one access
 * token. The first signs in while the others wait; the token is handed out until shortly before it
 * expires, and dropped when the server refuses it. Tokens stay in memory.
 *
 * <p>Internal API.
 */
public final class SharedSignIns {
  /**
   * How long before its expiry a token is no longer handed out, so that who takes it has time to
   * use it; a quarter of the lifetime of a token that lives less than four times this.
   */
  static final Duration MARGIN = Duration.ofMinutes(1);

  private static final Map<List<Object>, Entry> ENTRIES = new ConcurrentHashMap<>();

  private SharedSignIns() {}

  /** A token, and how long it lives. */
  static final class Token {
    final String value;
    final Duration lifetime;

    /** When it was issued at the latest, as {@link System#nanoTime()}. */
    final long issuedNanos;

    Token(String value, Duration lifetime, long issuedNanos) {
      this.value = value;
      this.lifetime = lifetime;
      this.issuedNanos = issuedNanos;
    }

    /** Whether the token may still be handed out; one of unknown lifetime until it is refused. */
    boolean usable(long nowNanos) {
      if (lifetime.isZero() || lifetime.isNegative()) {
        return true;
      }
      Duration quarter = lifetime.dividedBy(4);
      Duration margin = quarter.compareTo(MARGIN) < 0 ? quarter : MARGIN;
      return nowNanos - issuedNanos < lifetime.minus(margin).toNanos();
    }
  }

  /** Signs in through the browser. */
  @FunctionalInterface
  interface SignIn {
    Token run() throws SQLException;
  }

  /** One server's, trust's and key's sign-in. */
  private static final class Entry {
    /** Held by the connection that is signing in. */
    final ReentrantLock signingIn = new ReentrantLock();

    volatile Token token;
  }

  /**
   * What must be the same for two connections to share a sign-in: the server's address and base
   * path, everything that decides whom the connection trusts and which certificate it presents, and
   * the key.
   */
  private static List<Object> key(ConnectionConfig config) {
    return Arrays.asList(
        config.baseUri.getScheme(),
        config.baseUri.getHost().toLowerCase(Locale.ROOT),
        config.baseUri.getPort(),
        // As written: two paths that differ in case can be two servers.
        config.baseUri.getRawPath(),
        config.disableCertificateVerification,
        config.useSystemTrustStore,
        absolute(config.tlsRootCerts),
        absolute(config.trustStore),
        absolute(config.clientCertificate),
        absolute(config.clientKey),
        config.tlsServerName,
        config.signInKey);
  }

  private static Object absolute(java.nio.file.Path path) {
    return path == null ? null : path.toAbsolutePath().normalize();
  }

  /**
   * Returns the shared token, signing in when there is none that is still good.
   *
   * @param config the connection that needs it
   * @param signIn how to sign in
   * @param fresh set to whether this call signed in
   */
  static Token get(ConnectionConfig config, SignIn signIn, boolean[] fresh) throws SQLException {
    List<Object> key = key(config);
    long deadline = System.nanoTime() + config.browserTimeout.toNanos();
    while (true) {
      Entry entry = ENTRIES.computeIfAbsent(key, k -> new Entry());
      try {
        if (!entry.signingIn.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
          throw new SQLTimeoutException(
              "Another connection's browser sign-in, which this one shares, was not completed"
                  + " within "
                  + config.browserTimeout.toSeconds()
                  + " s",
              "HYT00");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException("Interrupted while waiting for the shared sign-in", "HY008", e);
      }
      try {
        if (ENTRIES.get(key) != entry) {
          // Signed out while this one waited: that sign-in is no longer to be used.
          continue;
        }
        Token token = entry.token;
        if (token != null && token.usable(System.nanoTime())) {
          return token;
        }
        token = signIn.run();
        entry.token = token;
        fresh[0] = true;
        return token;
      } finally {
        entry.signingIn.unlock();
      }
    }
  }

  /** Drops a token the server refused, unless another sign-in has replaced it. */
  static void refused(ConnectionConfig config, String token) {
    Entry entry = ENTRIES.get(key(config));
    if (entry != null) {
      Token held = entry.token;
      if (held != null && held.value.equals(token)) {
        entry.token = null;
      }
    }
  }

  /** Drops every shared sign-in: the next connection signs in again. */
  public static void forgetAll() {
    ENTRIES.clear();
  }
}
