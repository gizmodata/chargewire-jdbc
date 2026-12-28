package com.gizmodata.chargewire.jdbc.client;

import java.net.URI;
import java.security.InvalidKeyException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertPathValidatorException.BasicReason;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.PKIXReason;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import javax.net.ssl.SSLException;

/** Says what is wrong with a TLS connection, and which option changes it, in the user's words. */
final class TlsFailures {
  private TlsFailures() {}

  /**
   * Returns the error for a TLS failure. Java's exception is attached as suppressed, not as the
   * cause: many tools (DBeaver among them) show only the innermost cause, which for a certificate
   * is a fragment such as {@code NotAfter: Sun Dec 27 15:29:29 EST 2026} or {@code Signature does
   * not match.}
   */
  static SQLException toSqlException(SSLException error, URI baseUri, ConnectionConfig config) {
    String technical =
        error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    String explanation = explain(error, baseUri, config);
    SQLException result =
        new SQLNonTransientConnectionException(
            "TLS failure with "
                + baseUri
                + ": "
                + (explanation == null ? technical : explanation + " [" + technical + "]"),
            "08001");
    result.addSuppressed(error);
    return result;
  }

  /**
   * Returns the explanation of a certificate the driver refused, or of a server without TLS, or
   * {@code null}.
   */
  private static String explain(Throwable error, URI baseUri, ConnectionConfig config) {
    if (isNotTls(error.getMessage())) {
      return "the server answered without TLS. Check the port; if the server is meant to run without"
          + " TLS, set useEncryption=false (the password is then sent unencrypted).";
    }
    // Dates first: they are the innermost cause, under exceptions that also mean "not trusted".
    for (Throwable t = error; t != null; t = next(t)) {
      if (t instanceof CertificateExpiredException) {
        return "the server's certificate, or a CA certificate it relies on, has expired ("
            + t.getMessage()
            + "). Renew it on the server.";
      }
      if (t instanceof CertificateNotYetValidException) {
        return "the server's certificate, or a CA certificate it relies on, is not valid yet ("
            + t.getMessage()
            + "). Check the clocks of this computer and the server.";
      }
    }
    for (Throwable t = error; t != null; t = next(t)) {
      if (t instanceof CertPathValidatorException) {
        // Other reasons (revoked, a weak algorithm, a certificate that is no CA) are not a missing
        // CA, and trusting one more would be the wrong advice.
        CertPathValidatorException.Reason reason = ((CertPathValidatorException) t).getReason();
        // An InvalidKeyException: a trusted certificate has the signer's name, but another kind of
        // key (RSA for EC, say), so the signature could not even be tried.
        return reason == BasicReason.INVALID_SIGNATURE
                || reason == PKIXReason.NO_TRUST_ANCHOR
                || t.getCause() instanceof InvalidKeyException
            ? untrusted(config)
            : null;
      }
      if (t instanceof CertPathBuilderException && next(t) == null) {
        return untrusted(config);
      }
      if (t instanceof CertificateException && isNameMismatch(t.getMessage())) {
        return config.tlsServerName != null
            ? "the server's certificate is not for "
                + config.tlsServerName
                + ", the name tlsServerName sets."
            : "the server's certificate is not for "
                + baseUri.getHost()
                + ". Connect with a name the certificate is for, or set tlsServerName to it.";
      }
    }
    return null;
  }

  private static String untrusted(ConnectionConfig config) {
    String fix =
        "set tlsRootCerts to a PEM file with the CA certificate that signed it (for a self-signed"
            + " certificate, the certificate itself).";
    if (config.tlsRootCerts != null) {
      return "the server's certificate is not trusted: tlsRootCerts ("
          + config.tlsRootCerts
          + ") does not have the CA certificate that signed it. If you trust this server, "
          + fix;
    }
    return "the server's certificate is not trusted. If the server uses a private CA or a"
        + " self-signed certificate, "
        + fix;
  }

  /** The JDK has no exception type or reason for a host name mismatch, only these messages. */
  private static boolean isNameMismatch(String message) {
    return message != null
        && (message.startsWith("No name matching ")
            || message.startsWith("No subject alternative "));
  }

  /** Nor for an answer that is no TLS record: "[Unsupported or u]nrecognized SSL message". */
  private static boolean isNotTls(String message) {
    return message != null
        && message.toLowerCase(java.util.Locale.ROOT).contains("unrecognized ssl message");
  }

  private static Throwable next(Throwable t) {
    return t.getCause() == t ? null : t.getCause();
  }
}
