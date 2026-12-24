package com.gizmodata.chargewire.jdbc;

import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.json;
import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.problem;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Bulk ingest (spec §8) against a scripted server: what is sent, and when it is sent again. */
class BulkIngestTest {
  private static final byte[] ROWS = "arrow rows".getBytes(StandardCharsets.UTF_8);
  private static final String INGEST = "/v1/sessions/[^/]+/ingest";

  private final FakeChargewireServer server;
  @TempDir Path temp;

  BulkIngestTest() throws Exception {
    server = new FakeChargewireServer();
    server.capabilities = "[\"ingest\"]";
    server.route(
        "POST", INGEST, (exchange, request, path) -> json(exchange, 200, "{\"rows_ingested\":7}"));
  }

  @AfterEach
  void close() {
    server.close();
  }

  private ChargewireConnection connect() throws SQLException {
    return DriverManager.getConnection(server.url("")).unwrap(ChargewireConnection.class);
  }

  private Path file() throws IOException {
    return Files.write(temp.resolve("rows.arrows"), ROWS);
  }

  /** Answers the first ingest with a problem, or by breaking the connection for {@code null}. */
  private void failOnce(int status, String code) {
    AtomicInteger calls = new AtomicInteger();
    server.route(
        "POST",
        INGEST,
        (exchange, request, path) -> {
          if (calls.incrementAndGet() > 1) {
            json(exchange, 200, "{\"rows_ingested\":7}");
          } else if (code == null) {
            exchange.close();
          } else {
            problem(exchange, status, code, "");
          }
        });
  }

  @Test
  void theTargetAndTheRowsAreSent() throws Exception {
    try (ChargewireConnection connection = connect()) {
      connection.setQueryTag("{\"load\":1}");
      BulkIngest ingest =
          connection
              .bulkIngest("a b&c")
              .catalog("lake")
              .schema("s")
              .mode(BulkIngest.Mode.REPLACE)
              .temporary(true);
      assertEquals(7, ingest.load(file()));
      assertEquals(7, connection.bulkIngest("t").load(new ByteArrayInputStream(ROWS)));
    }
    List<FakeChargewireServer.Request> sent = server.requests("POST", INGEST);
    assertEquals(
        "table=a%20b%26c&catalog=lake&schema=s&mode=replace&temporary=true", sent.get(0).query);
    assertEquals("table=t&mode=create_append", sent.get(1).query);
    for (FakeChargewireServer.Request request : sent) {
      assertArrayEquals(ROWS, request.body);
      assertEquals("application/vnd.apache.arrow.stream", request.header("Content-Type"));
      assertEquals("{\"load\":1}", request.header("Chargewire-Query-Tag"));
    }
  }

  @Test
  void aFileIsSentAgainUnderTheSameKey() throws Exception {
    failOnce(0, null);
    try (ChargewireConnection connection = connect()) {
      assertEquals(7, connection.bulkIngest("t").load(file()));
    }
    failOnce(401, "invalid_token");
    try (ChargewireConnection connection = connect()) {
      assertEquals(7, connection.bulkIngest("t").load(file()));
    }
    List<FakeChargewireServer.Request> sent = server.requests("POST", INGEST);
    assertEquals(4, sent.size());
    for (int i = 0; i < 4; i += 2) {
      assertEquals(
          sent.get(i).header("Idempotency-Key"), sent.get(i + 1).header("Idempotency-Key"));
      assertArrayEquals(ROWS, sent.get(i + 1).body);
    }
  }

  @Test
  void aStreamIsNeverSentTwice() throws Exception {
    for (String code :
        new String[] {null, "invalid_token", "server_resuming", "session_not_found"}) {
      failOnce("server_resuming".equals(code) ? 503 : 401, code);
      int before = server.requests("POST", INGEST).size();
      try (ChargewireConnection connection = connect()) {
        assertThrows(
            SQLException.class,
            () -> connection.bulkIngest("t").load(new ByteArrayInputStream(ROWS)),
            code);
      }
      assertEquals(before + 1, server.requests("POST", INGEST).size(), code);
    }
  }

  @Test
  void aLostSessionIsReplacedBeforeAStreamIsRead() throws Exception {
    try (ChargewireConnection connection = connect()) {
      connection.getTransactionState();
      server.route(
          "GET",
          "/v1/sessions/s1",
          (exchange, request, path) -> problem(exchange, 404, "session_not_found", ""));
      assertEquals(7, connection.bulkIngest("t").load(new ByteArrayInputStream(ROWS)));
    }
    assertEquals(0, server.requests("POST", "/v1/sessions/s1/ingest").size());
    assertEquals(1, server.requests("POST", "/v1/sessions/s2/ingest").size());
  }

  @Test
  void aStreamThatCannotBeReadSaysSoAndIsClosed() throws Exception {
    AtomicBoolean closed = new AtomicBoolean();
    InputStream broken =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("disk gone");
          }

          @Override
          public void close() {
            closed.set(true);
          }
        };
    try (ChargewireConnection connection = connect()) {
      SQLException error =
          assertThrows(SQLException.class, () -> connection.bulkIngest("t").load(broken));
      assertEquals("Cannot read the Arrow stream: disk gone", error.getMessage());
      assertTrue(closed.get());
      assertFalse(connection.isClosed());
    }
  }

  @Test
  void aServerWithoutTheCapabilityIsNotSentTheRows() throws Exception {
    server.capabilities = "[]";
    try (ChargewireConnection connection = connect()) {
      assertThrows(
          SQLFeatureNotSupportedException.class, () -> connection.bulkIngest("t").load(file()));
    }
    assertEquals(0, server.requests("POST", INGEST).size());
  }
}
