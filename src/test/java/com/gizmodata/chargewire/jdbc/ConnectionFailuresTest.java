package com.gizmodata.chargewire.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every way a connection commonly fails, and what the user reads. Each message names the server or
 * the option to look at, and is also the innermost exception's: DBeaver and others show only that.
 */
class ConnectionFailuresTest {
  private static final String PLAIN = "useEncryption=false";
  private static final String TLS = "useEncryption=true";

  @TempDir Path directory;
  private final List<AutoCloseable> opened = Collections.synchronizedList(new ArrayList<>());

  @AfterEach
  void close() throws Exception {
    for (AutoCloseable each : opened) {
      each.close();
    }
  }

  @Test
  void aServerThatIsDown() throws Exception {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = socket.getLocalPort();
    }
    for (String encryption : List.of(PLAIN, TLS)) {
      String message = failure("08001", "127.0.0.1:" + port, encryption);
      assertHas(message, "Cannot connect to ", "127.0.0.1:" + port, "the server is running");
    }
  }

  @Test
  void aHostNameThatDoesNotExist() {
    String message = failure("08001", "no-such-host.invalid:31337", PLAIN);
    assertHas(message, "Cannot connect to ", "the host name no-such-host.invalid was not found");
  }

  @Test
  void nothingAnswersInTime() throws Exception {
    String host = "127.0.0.1:" + listen(null, false);
    String overTls = failure("08001", host, TLS, "connectTimeout=500");
    assertHas(overTls, "Timed out connecting to ", host, "connectTimeout");
    String plain = failure("HYT01", host, PLAIN, "connectTimeout=500");
    assertHas(plain, "Timed out waiting for the server's response", host, "connectTimeout");
  }

  @Test
  void aServerThatHangsUpMayWantTls() throws Exception {
    String host = "127.0.0.1:" + listen("", true);
    String message = failure("08006", host, PLAIN);
    assertHas(message, "Connection to ", host, "set useEncryption=true", "host and port");
  }

  @Test
  void aTlsServerThatAnswersAPlainRequestWithAnAlert() throws Exception {
    String host = "127.0.0.1:" + listen("\u0015\u0003\u0001\u0000\u0002\u0002F\r\n\r\n", true);
    String message = failure("08006", host, PLAIN);
    assertHas(message, host, "set useEncryption=true");
    assertTrue(message.chars().noneMatch(Character::isISOControl), "binary in: " + message);
  }

  @Test
  void aServerWithoutTls() throws Exception {
    String host = "127.0.0.1:" + listen(http("400 Bad Request", ""), true);
    String message = failure("08001", host, TLS);
    assertHas(message, "TLS failure with ", host, "without TLS", "useEncryption=false");
  }

  @Test
  void anotherWebServer() throws Exception {
    String page = "127.0.0.1:" + listen(http("200 OK", "<html></html>"), true);
    String message = failure("08P01", page, PLAIN);
    assertHas(message, page, "not as a Chargewire server", "host and port");
    assertFalse(message.contains("StreamReadFeature"), message);
    String missing = "127.0.0.1:" + listen(http("404 Not Found", "<html></html>"), true);
    assertHas(
        failure(null, missing, PLAIN), "HTTP 404", missing, "not as a Chargewire", "host and port");
    String moved =
        "127.0.0.1:" + listen(http("301 Moved Permanently\r\nLocation: https://x/", ""), true);
    assertHas(failure("08P01", moved, PLAIN), moved, "set useEncryption=true");
  }

  @Test
  void aCertificateOrKeyFileThatCannotBeUsed() throws Exception {
    Path missing = directory.resolve("missing.pem");
    Path text = Files.writeString(directory.resolve("notes.txt"), "not a certificate");
    Path binary = Files.write(directory.resolve("key.der"), new byte[] {48, (byte) 0x82, 1, 2});
    for (String option : List.of("tlsRootCerts", "clientCertificate")) {
      String with = option.equals("tlsRootCerts") ? TLS : "clientKey=" + text;
      assertFile(option, missing, "does not exist", with);
      assertFile(option, directory, "is a folder", with);
      assertFile(option, text, "nothing but certificates", with);
      assertFile(option, binary, "nothing but certificates", with);
    }
    Path certificate = Path.of(getClass().getResource("/certs/client.pem").toURI());
    String with = "clientCertificate=" + certificate;
    assertFile("clientKey", missing, "does not exist", with);
    assertFile("clientKey", binary, "has no PEM private key", with);
    Path damaged =
        Files.writeString(
            directory.resolve("damaged.pem"),
            "-----BEGIN PRIVATE KEY-----\nabcde\n-----END PRIVATE KEY-----\n");
    assertFile("clientKey", damaged, "is damaged", with);
    assertFile("trustStore", missing, "does not exist", TLS);
    assertFile("trustStore", directory, "is a folder", TLS);
    assertFile("trustStore", text, "cannot be opened", TLS);
    Path empty = Files.createFile(directory.resolve("empty.p12"));
    assertFile("trustStore", empty, "cannot be opened", TLS);
  }

  @Test
  void aKeyGivenInPlaceOfItsPathIsNotRepeated() {
    String key = "-----BEGIN PRIVATE KEY-----\nc2VjcmV0\n-----END PRIVATE KEY-----";
    String message = failure("08001", "127.0.0.1:1", TLS, "clientKey=" + key);
    assertHas(message, "Invalid value for clientKey", "path of a file");
    assertFalse(message.contains("c2VjcmV0"), message);
  }

  @Test
  void anErrorPageInJson() throws Exception {
    String host = "127.0.0.1:" + listen(json("404 Not Found", "{\"error\":\"nope\"}"), true);
    String message = failure(null, host, PLAIN);
    assertHas(message, host, "not as a Chargewire", "404");
    assertFalse(message.contains("null"), message);
  }

  @Test
  void theTimeoutThatEndedTheWaitIsNamed() throws Exception {
    String host = "127.0.0.1:" + listen(null, false);
    String message = failure("HYT01", host, PLAIN, "networkTimeout=500", "connectTimeout=60000");
    assertHas(message, host, "(networkTimeout sets how long");
  }

  @Test
  void aProxyIsNamed() throws Exception {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = socket.getLocalPort();
    }
    ProxySelector saved = ProxySelector.getDefault();
    // For this name only: tests that run beside this one use the default selector too.
    ProxySelector.setDefault(
        new ProxySelector() {
          @Override
          public List<Proxy> select(URI uri) {
            return "db.invalid".equals(uri.getHost())
                ? List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", port)))
                : saved.select(uri);
          }

          @Override
          public void connectFailed(URI uri, SocketAddress address, IOException e) {}
        });
    try {
      String message = failure("08001", "db.invalid:31337", PLAIN);
      assertHas(message, "db.invalid:31337", "the proxy 127.0.0.1:" + port);
    } finally {
      ProxySelector.setDefault(saved);
    }
  }

  @Test
  void aConnectionThatBreaksLaterDoesNotBlameTheSettings() throws Exception {
    FakeChargewireServer server = new FakeChargewireServer();
    Properties properties = properties(PLAIN);
    try (Connection connection =
        DriverManager.getConnection("jdbc:chargewire://127.0.0.1:" + server.port(), properties)) {
      server.close();
      SQLException error =
          assertThrows(SQLException.class, () -> connection.createStatement().execute("SELECT 1"));
      assertHas(error.getMessage(), "127.0.0.1:" + server.port());
      assertFalse(error.getMessage().contains("useEncryption"), error.getMessage());
      assertInnermost(error);
    }
  }

  private void assertFile(String option, Path file, String problem, String other) {
    String message = failure("08001", "127.0.0.1:1", TLS, option + "=" + file, other);
    assertHas(message, "Cannot set up TLS: the " + option + " file " + file, problem);
  }

  private static String failure(String sqlState, String host, String... options) {
    SQLException error =
        assertThrows(
            SQLException.class,
            () ->
                DriverManager.getConnection("jdbc:chargewire://" + host, properties(options))
                    .close());
    if (sqlState != null) {
      assertEquals(sqlState, error.getSQLState(), error.getMessage());
    }
    assertInnermost(error);
    assertFalse(error.getMessage().matches("(?s).*\\bnull\\b.*"), error.getMessage());
    return error.getMessage();
  }

  private static void assertInnermost(SQLException error) {
    Throwable innermost = error;
    while (innermost.getCause() != null) {
      innermost = innermost.getCause();
    }
    if (innermost != error) {
      assertTrue(innermost instanceof ChargewireProblemException, innermost.toString());
      assertEquals(error.getMessage(), innermost.getMessage());
    }
  }

  private static Properties properties(String... options) {
    Properties properties = new Properties();
    properties.setProperty("user", "joe");
    properties.setProperty("password", "pw");
    for (String option : options) {
      int equals = option.indexOf('=');
      properties.setProperty(option.substring(0, equals), option.substring(equals + 1));
    }
    return properties;
  }

  private static void assertHas(String message, String... parts) {
    for (String part : parts) {
      assertTrue(message.contains(part), "\"" + part + "\" is not in: " + message);
    }
  }

  private static String json(String status, String body) {
    return http(status, body).replace("text/html", "application/json");
  }

  private static String http(String status, String body) {
    return "HTTP/1.1 "
        + status
        + "\r\nContent-Type: text/html\r\nConnection: close\r\n"
        + "Content-Length: "
        + body.length()
        + "\r\n\r\n"
        + body;
  }

  /** Accepts connections and gives each this answer, or none at all when {@code null}. */
  private int listen(String answer, boolean hangUp) throws IOException {
    ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    opened.add(server);
    Thread thread =
        new Thread(
            () -> {
              while (!server.isClosed()) {
                try {
                  Socket socket = server.accept();
                  opened.add(socket);
                  if (hangUp) {
                    socket.getInputStream().read(new byte[8192]);
                    socket.getOutputStream().write(answer.getBytes(StandardCharsets.ISO_8859_1));
                    socket.close();
                  }
                } catch (IOException e) {
                  // The client went away, or the test is over.
                }
              }
            });
    thread.setDaemon(true);
    thread.start();
    return server.getLocalPort();
  }
}
