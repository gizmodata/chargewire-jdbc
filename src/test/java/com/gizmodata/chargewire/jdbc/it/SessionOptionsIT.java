package com.gizmodata.chargewire.jdbc.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.gizmodata.chargewire.jdbc.BulkIngest;
import com.gizmodata.chargewire.jdbc.ChargewireConnection;
import com.gizmodata.chargewire.jdbc.ChargewireDriver;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Bulk ingest, attached sessions, session setup and the TLS server name on a real server. */
class SessionOptionsIT {
  @TempDir Path temp;

  /** Rows (i, name) as an Arrow IPC stream, which is what the server's results are. */
  private static byte[] rows(long first, int count) throws Exception {
    return new RawChargewire(SharedServer.get())
        .arrowStream(
            "SELECT i, CASE WHEN i % 5 > 0 THEN 'row ' || i END AS name FROM range("
                + first
                + ", "
                + (first + count)
                + ") t(i)");
  }

  private static ChargewireConnection connect(String options) throws SQLException {
    return SharedServer.connect(options).unwrap(ChargewireConnection.class);
  }

  private static String value(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      assertTrue(rows.next());
      return rows.getString(1);
    }
  }

  private static void run(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  // ---- Bulk ingest ----

  @Test
  void everyModeDoesWhatItSays() throws Exception {
    try (ChargewireConnection connection = connect("")) {
      Path file = Files.write(temp.resolve("rows.arrows"), rows(0, 30));
      BulkIngest ingest = connection.bulkIngest("Bulk \"modes\"");
      assertThrows(SQLException.class, () -> ingest.mode(BulkIngest.Mode.APPEND).load(file));
      assertEquals(30, ingest.mode(BulkIngest.Mode.CREATE).load(file));
      assertThrows(SQLException.class, () -> ingest.mode(BulkIngest.Mode.CREATE).load(file));
      assertEquals(30, ingest.mode(BulkIngest.Mode.APPEND).load(file));
      assertEquals(
          10,
          ingest.mode(BulkIngest.Mode.CREATE_APPEND).load(new ByteArrayInputStream(rows(100, 10))));
      String summary =
          "SELECT count(*) || ' ' || count(name) || ' ' || sum(i) FROM \"Bulk \"\"modes\"\"\"";
      // Twice 0..29 (6 of each without a name), and 100..109 (2 without).
      assertEquals("70 56 1915", value(connection, summary));
      assertEquals(30, ingest.mode(BulkIngest.Mode.REPLACE).load(file));
      assertEquals("30 24 435", value(connection, summary));
      run(connection, "DROP TABLE \"Bulk \"\"modes\"\"\"");
    }
  }

  @Test
  void anIngestIsPartOfTheTransaction() throws Exception {
    try (ChargewireConnection connection = connect("")) {
      run(connection, "CREATE OR REPLACE TABLE bulk_tx (i BIGINT, name VARCHAR)");
      connection.setAutoCommit(false);
      connection.bulkIngest("bulk_tx").load(new ByteArrayInputStream(rows(0, 10)));
      assertEquals("10", value(connection, "SELECT count(*) FROM bulk_tx"));
      connection.rollback();
      assertEquals("0", value(connection, "SELECT count(*) FROM bulk_tx"));
      connection.bulkIngest("bulk_tx").load(new ByteArrayInputStream(rows(0, 10)));
      connection.commit();
      connection.setAutoCommit(true);
      assertEquals("10", value(connection, "SELECT count(*) FROM bulk_tx"));
      run(connection, "DROP TABLE bulk_tx");
    }
  }

  @Test
  void aTemporaryTableIsThisSessionsAlone() throws Exception {
    try (ChargewireConnection connection = connect("");
        Connection other = connect("")) {
      connection
          .bulkIngest("bulk_temp")
          .temporary(true)
          .load(new ByteArrayInputStream(rows(0, 10)));
      assertEquals("10", value(connection, "SELECT count(*) FROM bulk_temp"));
      assertThrows(SQLException.class, () -> value(other, "SELECT count(*) FROM bulk_temp"));
    }
  }

  @Test
  void rowsThatAreNotArrowAreRefusedAndTheConnectionStillWorks() throws Exception {
    try (ChargewireConnection connection = connect("")) {
      assertThrows(
          SQLException.class,
          () ->
              connection
                  .bulkIngest("bulk_bad")
                  .load(new ByteArrayInputStream("not arrow at all".getBytes("UTF-8"))));
      assertEquals("1", value(connection, "SELECT 1"));
      assertThrows(SQLException.class, () -> value(connection, "SELECT count(*) FROM bulk_bad"));
    }
  }

  /** What bulk ingest is for: the same rows, much faster than as a batch of INSERTs. */
  @Test
  void aBulkIngestBeatsABatchOfInserts() throws Exception {
    int count = 20_000;
    byte[] rows = rows(0, count);
    try (ChargewireConnection connection = connect("")) {
      run(connection, "CREATE OR REPLACE TABLE bulk_batch (i BIGINT, name VARCHAR)");
      run(connection, "CREATE OR REPLACE TABLE bulk_ingest (i BIGINT, name VARCHAR)");
      long start = System.nanoTime();
      try (PreparedStatement insert =
          connection.prepareStatement("INSERT INTO bulk_batch VALUES (?, ?)")) {
        for (long i = 0; i < count; i++) {
          insert.setLong(1, i);
          insert.setString(2, i % 5 == 0 ? null : "row " + i);
          insert.addBatch();
        }
        insert.executeBatch();
      }
      long batch = System.nanoTime() - start;
      start = System.nanoTime();
      assertEquals(
          count, connection.bulkIngest("bulk_ingest").load(new ByteArrayInputStream(rows)));
      long bulk = System.nanoTime() - start;
      System.out.printf(
          "BENCH %d rows: executeBatch %d ms, bulkIngest %d ms%n",
          count, batch / 1_000_000, bulk / 1_000_000);
      assertEquals(
          "0",
          value(connection, "SELECT count(*) FROM (FROM bulk_batch EXCEPT ALL FROM bulk_ingest)"));
      assertEquals(Integer.toString(count), value(connection, "SELECT count(*) FROM bulk_ingest"));
      assertTrue(bulk < batch, "bulk " + bulk + " ns, batch " + batch + " ns");
      run(connection, "DROP TABLE bulk_batch");
      run(connection, "DROP TABLE bulk_ingest");
    }
  }

  // ---- Attaching ----

  @Test
  void aSessionIsHandedFromOneConnectionToAnother() throws Exception {
    ChargewireServer server = SharedServer.get();
    String id;
    String token;
    try (ChargewireConnection first = connect("closeSessionOnRelease=false")) {
      run(first, "CREATE TEMP TABLE handed AS SELECT 42 AS answer");
      first.setAutoCommit(false);
      run(first, "INSERT INTO handed VALUES (43)");
      id = first.getSessionId();
      token = first.getAccessToken();
    }
    Properties properties = new Properties();
    properties.setProperty("useEncryption", "false");
    properties.setProperty("token", token);
    properties.setProperty("sessionId", id);
    try (ChargewireConnection second =
        DriverManager.getConnection(server.url(""), properties)
            .unwrap(ChargewireConnection.class)) {
      assertEquals(id, second.getSessionId());
      assertFalse(second.getAutoCommit());
      assertEquals("85", value(second, "SELECT sum(answer) FROM handed"));
      second.rollback();
      assertEquals("42", value(second, "SELECT sum(answer) FROM handed"));
      second.setCloseSessionOnRelease(true);
    }
    SQLException error =
        assertThrows(
            SQLException.class, () -> DriverManager.getConnection(server.url(""), properties));
    assertEquals("08003", error.getSQLState(), error.getMessage());
  }

  @Test
  void aSessionEndedElsewhereClosesAnAttachedConnection() throws Exception {
    try (ChargewireConnection owner = connect("")) {
      try (ChargewireConnection attached = connect("sessionId=" + owner.getSessionId())) {
        assertEquals("1", value(attached, "SELECT 1"));
        owner.close();
        SQLException error = assertThrows(SQLException.class, () -> value(attached, "SELECT 1"));
        assertEquals("08003", error.getSQLState(), error.getMessage());
        assertTrue(attached.isClosed());
      }
    }
  }

  // ---- Setup and tags ----

  @Test
  void theSetupRunsInEachSession() throws Exception {
    ChargewireServer server = SharedServer.get();
    try (Connection connection =
        new ChargewireDriver()
            .connect(
                server.url(""),
                server.properties(),
                session -> {
                  session.execute("SELECT 'rows nobody reads' FROM range(100000)");
                  session.execute("SET SESSION TimeZone = 'Asia/Tokyo'");
                  session.execute("CREATE SCHEMA IF NOT EXISTS setup_it");
                  session.execute("USE setup_it");
                })) {
      assertEquals("Asia/Tokyo", value(connection, "SELECT current_setting('TimeZone')"));
      assertEquals("setup_it", connection.getSchema());
    }
    SQLException error =
        assertThrows(
            SQLException.class,
            () ->
                new ChargewireDriver()
                    .connect(
                        server.url(""),
                        server.properties(),
                        session -> session.execute("SELECT no_such_column")));
    assertTrue(error.getMessage().startsWith("Setting up session"), error.getMessage());
  }

  @Test
  void aRealServerTakesAQueryTag() throws Exception {
    try (ChargewireConnection connection = connect("")) {
      connection.setQueryTag("{\"job\": \"caf\u00e9\"}");
      assertEquals("1", value(connection, "SELECT 1"));
      connection.setQueryTag(null);
      assertNull(connection.getQueryTag());
      assertEquals("1", value(connection, "SELECT 1"));
    }
  }

  // ---- TLS server name ----

  @Test
  void theTlsServerNameServesEveryConnectionPartitionsIncluded() throws Exception {
    // The certificate is for wrong.example alone, and the URL says 127.0.0.1.
    try (ChargewireServer server =
        ChargewireServer.start(
            true,
            "--tls-cert",
            TlsIT.cert("wrong-host.pem"),
            "--tls-key",
            TlsIT.cert("wrong-host-key.pem"))) {
      Properties properties = server.properties();
      properties.setProperty("tlsRootCerts", TlsIT.cert("ca.pem"));
      assertThrows(
          SQLException.class, () -> DriverManager.getConnection(server.url(""), properties));
      properties.setProperty("tlsServerName", "wrong.example");
      properties.setProperty("resultPartitions", "4");
      try (Connection connection = DriverManager.getConnection(server.url(""), properties);
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT i FROM range(1000000) t(i)")) {
        long sum = 0;
        while (rows.next()) {
          sum += rows.getLong(1);
        }
        assertEquals(499999500000L, sum);
      }
    }
  }
}
