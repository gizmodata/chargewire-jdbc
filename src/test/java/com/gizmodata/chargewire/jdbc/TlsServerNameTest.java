package com.gizmodata.chargewire.jdbc;

import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsExchange;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code tlsServerName} against a fake whose certificate is for {@code localhost} and {@code
 * 127.0.0.1}: which name is sent, and which one the certificate is checked against.
 */
class TlsServerNameTest {
  private final FakeChargewireServer server;
  private final List<String> namesSent = new CopyOnWriteArrayList<>();

  TlsServerNameTest() throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(Path.of(cert("server.p12")))) {
      store.load(in, "changeit".toCharArray());
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, "changeit".toCharArray());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), null, null);
    server = new FakeChargewireServer(context);
    server.route(
        "POST",
        "/v1/auth/token",
        (exchange, request, path) -> {
          ExtendedSSLSession session =
              (ExtendedSSLSession) ((HttpsExchange) exchange).getSSLSession();
          namesSent.add(
              session.getRequestedServerNames().stream()
                  .map(name -> ((SNIHostName) name).getAsciiName())
                  .toList()
                  .toString());
          json(exchange, 200, "{\"access_token\":\"t\",\"expires_in\":3600}");
        });
  }

  private static String cert(String name) {
    return Path.of("src", "test", "resources", "certs", name).toAbsolutePath().toString();
  }

  @AfterEach
  void close() {
    server.close();
  }

  private void connect(String host, String options) throws SQLException {
    DriverManager.getConnection(
            "jdbc:chargewire://"
                + host
                + ":"
                + server.port()
                + "?user=joe&password=pw&tlsRootCerts="
                + cert("ca.pem")
                + options)
        .close();
  }

  @Test
  void theNameIsSentAndTheCertificateCheckedAgainstIt() throws Exception {
    connect("127.0.0.1", "&tlsServerName=localhost");
    assertEquals(List.of("[localhost]"), namesSent);
  }

  @Test
  void anAddressIsCheckedAndNeverSentAsSni() throws Exception {
    connect("localhost", "&tlsServerName=127.0.0.1");
    assertEquals(List.of("[]"), namesSent);
  }

  @ParameterizedTest
  @ValueSource(strings = {"db.example.com", "10.0.0.1", "localhost.example.com"})
  void aCertificateForTheUrlsHostAloneIsRefused(String name) {
    SQLException error =
        assertThrows(SQLException.class, () -> connect("127.0.0.1", "&tlsServerName=" + name));
    assertEquals("08001", error.getSQLState(), error.getMessage());
    assertTrue(server.requests.isEmpty(), "nothing was sent to a server that is not " + name);
  }

  @Test
  void trustIsStillChecked() {
    SQLException error =
        assertThrows(
            SQLException.class,
            () ->
                DriverManager.getConnection(
                    "jdbc:chargewire://127.0.0.1:"
                        + server.port()
                        + "?user=joe&password=pw&tlsServerName=localhost&tlsRootCerts="
                        + cert("other-ca.pem")));
    assertEquals("08001", error.getSQLState(), error.getMessage());
    assertTrue(server.requests.isEmpty());
  }

  @Test
  void withVerificationOffTheNameIsStillSent() throws Exception {
    connect("127.0.0.1", "&tlsServerName=db.example.com&disableCertificateVerification=true");
    assertEquals(List.of("[db.example.com]"), namesSent);
  }

  @ParameterizedTest
  @ValueSource(strings = {"a b", "exa_mple..com", "https://localhost", "localhost:443"})
  void anythingButANameIsRefused(String name) {
    SQLException error =
        assertThrows(
            SQLException.class,
            () -> connect("127.0.0.1", "&tlsServerName=" + name.replace(" ", "%20")));
    assertTrue(error.getMessage().contains("tlsServerName"), error.getMessage());
  }

  @Test
  void plainHttpHasNoServerName() {
    SQLException error =
        assertThrows(
            SQLException.class,
            () ->
                DriverManager.getConnection(
                    "jdbc:chargewire://127.0.0.1:1?useEncryption=false&tlsServerName=localhost"));
    assertTrue(error.getMessage().contains("needs useEncryption=true"), error.getMessage());
  }
}
