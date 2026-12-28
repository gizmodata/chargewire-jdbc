package com.gizmodata.chargewire.jdbc;

import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a certificate the driver refuses is reported as. The message must be on the innermost
 * exception: it is the one tools such as DBeaver show.
 */
class TlsFailuresTest {
  private static final char[] PASSWORD = "changeit".toCharArray();

  @TempDir Path directory;

  @Test
  void anUntrustedCertificateNamesTlsRootCerts() throws Exception {
    Path store = selfSigned("server", "chargewire-jdbc TlsFailuresTest", "-1d", 30);
    String message = refusal(store, "localhost", null, null);
    assertTrue(message.contains("the server's certificate is not trusted."), message);
    assertTrue(message.contains("set tlsRootCerts to a PEM file"), message);
  }

  @Test
  void aCaFileWithoutTheRightCaIsNamed() throws Exception {
    Path store = selfSigned("server", "localhost", "-1d", 30);
    Path other = pem(selfSigned("other", "elsewhere", "-1d", 30), "other");
    String message = refusal(store, "localhost", other, null);
    assertTrue(message.contains("tlsRootCerts (" + other + ") does not have"), message);
  }

  @Test
  void anotherCertificateOfTheSameNameIsNotTrustedEither() throws Exception {
    // Java finds a trusted "CN=localhost", tries its key, and says "Signature does not match."
    Path store = selfSigned("server", "localhost", "-1d", 30);
    Path other = pem(selfSigned("other", "localhost", "-1d", 30), "other");
    String message = refusal(store, "localhost", other, null);
    assertTrue(message.contains("the server's certificate is not trusted"), message);
    assertTrue(message.contains("tlsRootCerts"), message);
  }

  @Test
  void norIsOneOfTheSameNameWithAnotherKindOfKey() throws Exception {
    Path store = selfSigned("server", "localhost", "-1d", 30);
    Path other = pem(selfSigned("other", "localhost", "-1d", 30, "RSA"), "other");
    String message = refusal(store, "localhost", other, null);
    assertTrue(message.contains("the server's certificate is not trusted"), message);
  }

  @Test
  void anExpiredCertificateIsReportedAsExpired() throws Exception {
    Path ca = selfSigned("ca", "test CA", "-20d", 60);
    Path store = signedBy(ca, "-10d", 3);
    String message = refusal(store, "localhost", pem(ca, "ca"), null);
    assertTrue(message.contains("has expired (NotAfter: "), message);
    assertFalse(message.contains("tlsRootCerts"), message);
  }

  @Test
  void aCertificateFromTheFutureIsNotValidYet() throws Exception {
    Path ca = selfSigned("ca", "test CA", "-20d", 60);
    Path store = signedBy(ca, "+10d", 30);
    String message = refusal(store, "localhost", pem(ca, "ca"), null);
    assertTrue(message.contains("is not valid yet (NotBefore: "), message);
  }

  @Test
  void aCertificateForAnotherNameNamesTlsServerName() throws Exception {
    Path store = selfSigned("server", "localhost", "-1d", 30);
    Path ca = pem(store, "server");
    String byAddress = refusal(store, "127.0.0.1", ca, null);
    assertTrue(byAddress.contains("certificate is not for 127.0.0.1."), byAddress);
    assertTrue(byAddress.contains("set tlsServerName"), byAddress);
    String byOption = refusal(store, "localhost", ca, "db.example.com");
    assertTrue(byOption.contains("is not for db.example.com, the name tlsServerName"), byOption);
  }

  @Test
  void aServerWithoutTlsIsNotACertificateProblem() throws Exception {
    // A server without TLS that answers at once.
    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Thread answers =
          new Thread(
              () -> {
                while (true) {
                  try (Socket socket = server.accept()) {
                    socket.getInputStream().read();
                    socket
                        .getOutputStream()
                        .write(
                            "HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                  } catch (IOException e) {
                    if (server.isClosed()) {
                      return;
                    }
                  }
                }
              });
      answers.setDaemon(true);
      answers.start();
      String message = refusal(server.getLocalPort(), "127.0.0.1", null, null);
      assertTrue(message.startsWith("TLS failure with https://127.0.0.1:"), message);
      assertFalse(message.contains("certificate"), message);
    }
  }

  @Test
  void aBrowserSignInWhoseServerStopsAnsweringTimesOut() throws Exception {
    // Answers discovery and the flow, then accepts connections without a TLS handshake.
    SSLContext tls = context(selfSigned("server", "localhost", "-1d", 30));
    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      List<Socket> held = Collections.synchronizedList(new ArrayList<>());
      Thread answers =
          new Thread(
              () -> {
                boolean flow = false;
                while (!server.isClosed()) {
                  try {
                    Socket raw = server.accept();
                    held.add(raw);
                    if (flow) {
                      continue;
                    }
                    SSLSocket socket =
                        (SSLSocket)
                            tls.getSocketFactory().createSocket(raw, null, raw.getPort(), true);
                    socket.setUseClientMode(false);
                    byte[] request = new byte[8192];
                    int read = socket.getInputStream().read(request);
                    if (read < 0) {
                      continue;
                    }
                    flow = request[0] == 'P';
                    String body =
                        flow
                            ? "{\"flow_id\":\"f\",\"poll_secret\":\"s\","
                                + "\"authorize_url\":\"https://idp.invalid/\"}"
                            : "{\"protocol\":\"chargewire\",\"protocol_versions\":[\"1\"],"
                                + "\"capabilities\":[\"oauth_browser\"],"
                                + "\"auth\":{\"oauth_browser\":{\"provider\":\"p\"}}}";
                    socket
                        .getOutputStream()
                        .write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                    + "Connection: close\r\nContent-Length: "
                                    + body.length()
                                    + "\r\n\r\n"
                                    + body)
                                .getBytes(StandardCharsets.US_ASCII));
                    socket.close();
                  } catch (IOException e) {
                    // The client went away, or the test is over.
                  }
                }
              });
      answers.setDaemon(true);
      answers.start();
      Properties properties = new Properties();
      properties.setProperty("disableCertificateVerification", "true");
      properties.setProperty("authType", "oauth_browser");
      properties.setProperty("oauthBrowser", "/usr/bin/true");
      properties.setProperty("connectTimeout", "3000");
      SQLException error =
          assertThrows(
              SQLTimeoutException.class,
              () ->
                  DriverManager.getConnection(
                          "jdbc:chargewire://127.0.0.1:" + server.getLocalPort(), properties)
                      .close());
      assertEquals("HYT01", error.getSQLState(), error.getMessage());
      assertNull(error.getCause());
      for (Socket socket : held) {
        socket.close();
      }
    }
  }

  private String refusal(Path store, String host, Path rootCerts, String serverName)
      throws Exception {
    try (FakeChargewireServer server = new FakeChargewireServer(context(store))) {
      server.route(
          "POST",
          "/v1/auth/token",
          (exchange, request, path) ->
              json(exchange, 200, "{\"access_token\":\"t\",\"expires_in\":3600}"));
      String message = refusal(server.port(), host, rootCerts, serverName);
      assertTrue(server.requests.isEmpty(), "nothing was sent to a server that was refused");
      return message;
    }
  }

  private static String refusal(int port, String host, Path rootCerts, String serverName) {
    Properties properties = new Properties();
    properties.setProperty("user", "joe");
    properties.setProperty("password", "pw");
    // Only these tests' certificates: a developer's key chain may trust a "localhost" of its own.
    if (rootCerts != null) {
      properties.setProperty("tlsRootCerts", rootCerts.toString());
      properties.setProperty("useSystemTrustStore", "false");
    }
    if (serverName != null) {
      properties.setProperty("tlsServerName", serverName);
    }
    SQLException error =
        assertThrows(
            SQLException.class,
            () ->
                DriverManager.getConnection("jdbc:chargewire://" + host + ":" + port, properties)
                    .close());
    assertInstanceOf(SQLNonTransientConnectionException.class, error);
    assertEquals("08001", error.getSQLState());
    assertNull(error.getCause(), "a tool that shows the innermost cause shows this message");
    assertInstanceOf(SSLException.class, error.getSuppressed()[0], "Java's error is kept");
    return error.getMessage();
  }

  private Path selfSigned(String alias, String name, String start, int days) throws Exception {
    return selfSigned(alias, name, start, days, "EC");
  }

  private Path selfSigned(String alias, String name, String start, int days, String keyType)
      throws Exception {
    Path store = directory.resolve(alias + ".p12");
    keytool(
        "-genkeypair",
        "-alias",
        alias,
        "-keyalg",
        keyType,
        "-dname",
        "CN=" + name,
        "-ext",
        "SAN=dns:localhost",
        "-ext",
        "BC:c=ca:true",
        "-startdate",
        start,
        "-validity",
        Integer.toString(days),
        "-keystore",
        store.toString(),
        "-storetype",
        "PKCS12");
    return store;
  }

  /** A certificate for localhost signed by the CA in {@code ca} (alias "ca"). */
  private Path signedBy(Path ca, String start, int days) throws Exception {
    Path store = directory.resolve("server.p12");
    // -signer needs the CA's key in the same store.
    Files.copy(ca, store);
    keytool(
        "-genkeypair",
        "-alias",
        "server",
        "-keyalg",
        "EC",
        "-dname",
        "CN=localhost",
        "-ext",
        "SAN=dns:localhost",
        "-signer",
        "ca",
        "-startdate",
        start,
        "-validity",
        Integer.toString(days),
        "-keystore",
        store.toString(),
        "-storetype",
        "PKCS12");
    keytool("-delete", "-alias", "ca", "-keystore", store.toString());
    return store;
  }

  private Path pem(Path store, String alias) throws Exception {
    Path file = directory.resolve(alias + ".pem");
    keytool(
        "-exportcert",
        "-rfc",
        "-alias",
        alias,
        "-keystore",
        store.toString(),
        "-file",
        file.toString());
    return file;
  }

  private static void keytool(String... arguments) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    command.addAll(List.of(arguments));
    command.addAll(List.of("-storepass", new String(PASSWORD)));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    process.getOutputStream().close();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "keytool did not end");
    assertEquals(0, process.exitValue(), output);
  }

  private static SSLContext context(Path store) throws Exception {
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(store)) {
      keyStore.load(in, PASSWORD);
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(keyStore, PASSWORD);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), null, null);
    return context;
  }
}
