package com.gizmodata.chargewire.jdbc.client;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;

/**
 * Says why a server could not be reached, and what to check. Java's exception is attached as
 * suppressed, not as the cause: many tools (DBeaver among them) show only the innermost cause,
 * which here is a bare {@code ClosedChannelException} or {@code EOF reached while reading}.
 */
final class ConnectionFailures {
  private ConnectionFailures() {}

  /**
   * Returns the error for a request that got no answer, for a reason other than TLS.
   *
   * @param answered whether this server has answered the connection before, so that its address and
   *     {@code useEncryption} are known to be right
   * @param timeoutProperty the property that sets how long the driver waited
   */
  static SQLException toSqlException(
      IOException error,
      URI baseUri,
      ConnectionConfig config,
      boolean answered,
      String timeoutProperty) {
    String waits = " (" + timeoutProperty + " sets how long the driver waits).";
    if (error instanceof HttpConnectTimeoutException) {
      return with(
          new SQLNonTransientConnectionException(
              "Timed out connecting to "
                  + baseUri
                  + (answered
                      ? ". Check that the server is still running."
                      : ". Check the host and port, and that no firewall is in the way" + waits),
              "08001"),
          error);
    }
    if (error instanceof HttpTimeoutException) {
      return noAnswer(
          error,
          baseUri,
          answered ? "" : ". Check that the host and port are the server's" + waits);
    }
    if (error instanceof ConnectException) {
      return with(
          new SQLNonTransientConnectionException(
              "Cannot connect to " + baseUri + ": " + unreachable(error, baseUri, answered),
              "08001"),
          error);
    }
    return with(
        new SQLTransientConnectionException(
            "Connection to " + baseUri + " failed: " + broken(error, config, answered), "08006"),
        error);
  }

  /** Returns the error for a request the server took and never answered. */
  static SQLException noAnswer(IOException error, URI baseUri, String advice) {
    return with(
        new SQLTimeoutException(
            "Timed out waiting for the server's response from " + baseUri + advice, "HYT01"),
        error);
  }

  private static String unreachable(IOException error, URI baseUri, boolean answered) {
    String technical = error.getMessage() == null ? "" : " [" + error.getMessage() + "]";
    String proxy = proxy(baseUri);
    if (proxy != null) {
      // Java's error is the same whether the proxy or the server is the one it could not reach.
      return "Java is set to use the proxy "
          + proxy
          + " for it, and the connection failed. Check that the proxy is right and running, and"
          + " that the server's host and port are right."
          + technical;
    }
    for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException) {
        return "the host name "
            + baseUri.getHost()
            + " was not found. Check its spelling, and that this computer is on the network (or"
            + " VPN) that knows it.";
      }
    }
    return "nothing accepted the connection. Check that the server is "
        + (answered ? "still running." : "running, and that the host and port are right.")
        + technical;
  }

  /** The proxy the JDK's client uses for the server (its default selector's), or {@code null}. */
  private static String proxy(URI baseUri) {
    try {
      ProxySelector selector = ProxySelector.getDefault();
      if (selector == null) {
        return null;
      }
      for (Proxy proxy : selector.select(baseUri)) {
        if (proxy.type() == Proxy.Type.HTTP && proxy.address() instanceof InetSocketAddress) {
          InetSocketAddress address = (InetSocketAddress) proxy.address();
          return address.getHostString() + ":" + address.getPort();
        }
      }
    } catch (RuntimeException e) {
      // A selector of the application's own; it must not hide the connection's error.
    }
    return null;
  }

  private static String broken(IOException error, ConnectionConfig config, boolean answered) {
    // Java quotes what the server sent, which for a TLS server is binary.
    String technical =
        error.getMessage() == null
            ? error.getClass().getSimpleName()
            : error.getMessage().replaceAll("[\\p{Cntrl}\\uFFFD]+", "?");
    if (answered) {
      return "the connection broke before the server's answer. [" + technical + "]";
    }
    return (config.useEncryption
            ? "the server did not answer as a Chargewire server does. Check the host and port."
            : "the server did not answer an unencrypted request. If it uses TLS, set"
                + " useEncryption=true; otherwise check the host and port.")
        + " ["
        + technical
        + "]";
  }

  private static SQLException with(SQLException error, IOException java) {
    error.addSuppressed(java);
    return error;
  }
}
