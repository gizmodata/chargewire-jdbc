package com.gizmodata.chargewire.jdbc;

import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.document;
import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.json;
import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.problem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Query tags, attaching to a session, setting sessions up, retries and session replacement, against
 * a scripted server.
 */
class SessionOptionsTest {
  private final FakeChargewireServer server;

  SessionOptionsTest() throws Exception {
    server = new FakeChargewireServer();
    server.capabilities = "[\"transactions\"]";
    server.route(
        "POST",
        "/v1/sessions/[^/]+/statements",
        (exchange, request, path) ->
            json(
                exchange,
                200,
                document("q1", "succeeded", "{\"kind\":\"update\",\"rows_affected\":1}")));
    server.route(
        "DELETE",
        "/v1/sessions/[^/]+/statements/q1",
        (exchange, request, path) -> FakeChargewireServer.empty(exchange, 204));
  }

  @AfterEach
  void close() {
    server.close();
  }

  private ChargewireConnection connect(String options) throws SQLException {
    return DriverManager.getConnection(server.url(options)).unwrap(ChargewireConnection.class);
  }

  private List<FakeChargewireServer.Request> statements() {
    return server.requests("POST", "/v1/sessions/[^/]+/statements");
  }

  private static void run(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  // ---- Query tags ----

  @Test
  void aQueryTagGoesWithEveryStatementInAsciiAndCompact() throws Exception {
    try (ChargewireConnection connection =
        connect("queryTag=%7B%22job%22:%20%22caf%C3%A9%22,%20%22n%22:%201.50%7D")) {
      run(connection, "a");
      try (PreparedStatement prepared = connection.prepareStatement("b ?")) {
        prepared.setInt(1, 1);
        prepared.execute();
        prepared.setInt(1, 2);
        prepared.addBatch();
        prepared.executeBatch();
      }
      try (ChargewireStatement statement =
          connection.createStatement().unwrap(ChargewireStatement.class)) {
        statement.setQueryTag("{\"own\":true}");
        statement.execute("d");
        statement.setQueryTag(null);
        statement.execute("e");
      }
      connection.setQueryTag("");
      assertNull(connection.getQueryTag());
      run(connection, "f");
    }
    String tag = "{\"job\":\"caf\\u00e9\",\"n\":1.50}";
    List<String> sent =
        statements().stream()
            .map(request -> String.valueOf(request.header("Chargewire-Query-Tag")))
            .toList();
    assertEquals(List.of(tag, tag, tag, "{\"own\":true}", "null", "null"), sent);
  }

  @Test
  void aTagKeepsWhatItsStringsSay() throws Exception {
    assertEquals(
        "{\"a b\":\" x \\\" , \\\\\",\"e\":\"\\ud83d\\ude00\\u007f\"}",
        QueryTags.normalize("{ \"a b\" : \" x \\\" , \\\\\" ,\n \"e\" : \"\uD83D\uDE00\u007f\" }"));
    assertNull(QueryTags.normalize(null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"[1]", "\"text\"", "{", "{} {}", "null", " ", "{\"a\":1}\r\nX: y"})
  void anythingButAJsonObjectIsRefusedAsATag(String tag) {
    SQLException error = assertThrows(SQLException.class, () -> QueryTags.normalize(tag));
    assertEquals("A query tag must be a JSON object", error.getMessage());
  }

  @Test
  void aTagMayBe4096BytesAsSent() throws Exception {
    String longest = "{\"a\":\"" + "x".repeat(4096 - 8) + "\"}";
    assertEquals(4096, QueryTags.normalize(longest).length());
    String tooLong = longest.replaceFirst("x", "xx");
    SQLException error = assertThrows(SQLException.class, () -> QueryTags.normalize(tooLong));
    assertTrue(error.getMessage().endsWith("this one is 4097"), error.getMessage());
  }

  @Test
  void aBadTagFailsTheConnectBeforeAnythingIsSent() {
    assertThrows(SQLException.class, () -> connect("queryTag=nightly"));
    assertEquals(0, server.requests.size());
  }

  // ---- Attaching to a session ----

  private void sessionDocument(String transaction, boolean autocommit) {
    server.route(
        "GET",
        "/v1/sessions/theirs",
        (exchange, request, path) ->
            json(
                exchange,
                200,
                "{\"session_id\":\"theirs\",\"options\":{\"catalog\":\"cat\",\"schema\":\"s\","
                    + "\"autocommit\":"
                    + autocommit
                    + ",\"duckdb_arrow_lossless_conversion\":false},\"transaction\":\""
                    + transaction
                    + "\"}"));
  }

  @Test
  void attachingWorksInTheSessionAndLeavesIt() throws Exception {
    sessionDocument("open", false);
    server.route(
        "POST",
        "/v1/sessions/theirs/commit",
        (exchange, request, path) -> FakeChargewireServer.empty(exchange, 204));
    try (ChargewireConnection connection = connect("sessionId=theirs")) {
      assertEquals("theirs", connection.getSessionId());
      assertFalse(connection.getAutoCommit());
      assertEquals("s", connection.getSchema());
      assertFalse(connection.isCloseSessionOnRelease());
      run(connection, "a");
      connection.commit();
    }
    assertEquals(0, server.requests("POST", "/v1/sessions").size(), "no session was opened");
    assertEquals(0, server.requests("PATCH", ".*").size(), "nothing was set on it");
    assertEquals(0, server.requests("DELETE", "/v1/sessions/[^/]+").size(), "it was left");
    assertEquals(1, server.requests("POST", "/v1/sessions/theirs/commit").size());
  }

  @Test
  void closeSessionOnReleaseDecidesWhoEndsTheSession() throws Exception {
    sessionDocument("none", true);
    connect("sessionId=theirs&closeSessionOnRelease=true").close();
    assertEquals(1, server.requests("DELETE", "/v1/sessions/theirs").size());
    connect("closeSessionOnRelease=false").close();
    assertEquals(0, server.requests("DELETE", "/v1/sessions/s1").size());
    try (ChargewireConnection connection = connect("")) {
      connection.setCloseSessionOnRelease(false);
    }
    assertEquals(0, server.requests("DELETE", "/v1/sessions/s2").size());
    connect("").close();
    assertEquals(1, server.requests("DELETE", "/v1/sessions/s3").size());
  }

  @Test
  void aSessionThatIsLeftKeepsNothingOfTheConnections() throws Exception {
    server.capabilities = "[\"prepared_statements\"]";
    server.route(
        "POST",
        "/v1/sessions/s1/prepared",
        (exchange, request, path) -> json(exchange, 201, "{\"prepared_id\":\"p1\"}"));
    server.route(
        "POST",
        "/v1/sessions/s1/prepared/p1/execute",
        (exchange, request, path) ->
            json(
                exchange,
                200,
                document("q1", "succeeded", "{\"kind\":\"update\",\"rows_affected\":1}")));
    ChargewireConnection connection = connect("closeSessionOnRelease=false");
    connection.prepareStatement("INSERT INTO t VALUES (1)").execute();
    connection.close();
    assertEquals(1, server.requests("DELETE", "/v1/sessions/s1/prepared/p1").size());
  }

  @Test
  void aSessionTheServerDoesNotHaveIsNotReplacedByANewOne() {
    server.route(
        "GET",
        "/v1/sessions/gone",
        (exchange, request, path) -> problem(exchange, 404, "session_not_found", ""));
    SQLException error = assertThrows(SQLException.class, () -> connect("sessionId=gone"));
    assertEquals("08003", error.getSQLState());
    assertTrue(error.getMessage().startsWith("Cannot attach to session gone"), error.getMessage());
    assertEquals(0, server.requests("POST", "/v1/sessions").size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"sessionId=theirs", "sessionReconnect=false"})
  void aSessionThatMustNotBeReplacedClosesTheConnection(String options) throws Exception {
    sessionDocument("none", true);
    server.route(
        "POST",
        "/v1/sessions/[^/]+/statements",
        (exchange, request, path) -> problem(exchange, 404, "session_not_found", ""));
    int before = server.sessions.get();
    try (ChargewireConnection connection = connect(options)) {
      int opened = server.sessions.get() - before;
      SQLException error = assertThrows(SQLException.class, () -> run(connection, "a"));
      assertEquals("08003", error.getSQLState());
      assertTrue(error.getMessage().contains("session_not_found"), error.getMessage());
      assertTrue(connection.isClosed());
      assertEquals(opened, server.sessions.get() - before, "no replacement was opened");
    }
    assertEquals(1, statements().size(), "the statement was not sent again");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "..", ".", "a/b", "a%3Fb", "a%20b"})
  void onlyAnIdIsASessionId(String id) {
    SQLException error = assertThrows(SQLException.class, () -> connect("sessionId=" + id));
    assertTrue(error.getMessage().contains("sessionId"), error.getMessage());
    assertEquals(0, server.requests.size());
  }

  @Test
  void whatIsSetOnlyOnANewSessionIsRefused() {
    for (String option : List.of("catalog", "schema")) {
      SQLException error =
          assertThrows(SQLException.class, () -> connect("sessionId=theirs&" + option + "=x"));
      assertTrue(error.getMessage().contains("remove " + option), error.getMessage());
    }
  }

  @Test
  void aStoppedServerIsNotStartedToAttach() {
    server.state = "stopped";
    SQLNonTransientConnectionException error =
        assertThrows(SQLNonTransientConnectionException.class, () -> connect("sessionId=theirs"));
    assertTrue(error.getMessage().contains("the server is stopped"), error.getMessage());
    assertEquals(0, server.tokens.get());
  }

  @Test
  void theAccessTokenCanBeHandedOn() throws Exception {
    try (ChargewireConnection connection = connect("")) {
      assertEquals("t1", connection.getAccessToken());
    }
    server.state = "stopped";
    try (ChargewireConnection connection = connect("")) {
      assertNull(connection.getAccessToken());
      assertEquals(1, server.tokens.get(), "reading it does not sign in");
    }
  }

  // ---- Setting sessions up ----

  private ChargewireConnection connect(String options, SessionSetup setup) throws SQLException {
    return (ChargewireConnection) new ChargewireDriver().connect(server.url(options), null, setup);
  }

  @Test
  void everySessionIsSetUpBeforeAnythingElseRunsThere() throws Exception {
    AtomicBoolean lost = new AtomicBoolean();
    server.route(
        "POST",
        "/v1/sessions/s1/statements",
        (exchange, request, path) -> {
          if (lost.get()) {
            problem(exchange, 404, "session_not_found", "");
          } else {
            json(exchange, 200, document("q1", "succeeded", "{\"kind\":\"update\"}"));
          }
        });
    try (ChargewireConnection connection = connect("", session -> session.execute("SET a = 1"))) {
      connection.getTransactionState();
      lost.set(true);
      run(connection, "INSERT");
      assertEquals("s2", connection.getSessionId());
    }
    List<String> ran =
        statements().stream()
            .map(request -> request.path.replaceAll(".*/(s[0-9])/.*", "$1 ") + request.body())
            .toList();
    assertEquals(
        List.of(
            "s1 {\"sql\":\"SET a = 1\"}",
            "s1 {\"sql\":\"INSERT\"}",
            "s2 {\"sql\":\"SET a = 1\"}",
            "s2 {\"sql\":\"INSERT\"}"),
        ran);
  }

  @Test
  void aSessionWhoseSetupFailsIsEndedAndNotUsed() {
    server.route(
        "POST",
        "/v1/sessions/s1/statements",
        (exchange, request, path) -> problem(exchange, 400, "sql_error", ""));
    SQLException error =
        assertThrows(
            SQLException.class, () -> connect("", session -> session.execute("SET a = 1")));
    assertTrue(error.getMessage().startsWith("Setting up session s1 failed"), error.getMessage());
    assertEquals(1, server.requests("DELETE", "/v1/sessions/s1").size());
  }

  @Test
  void aReplacementWhoseSetupFailsIsTriedAgainByTheNextStatement() throws Exception {
    AtomicBoolean lost = new AtomicBoolean();
    server.route(
        "POST",
        "/v1/sessions/(s1|s2)/statements",
        (exchange, request, path) -> {
          if (!lost.get()) {
            json(exchange, 200, document("q1", "succeeded", "{\"kind\":\"update\"}"));
          } else if ("s1".equals(path.group(1))) {
            problem(exchange, 404, "session_not_found", "");
          } else {
            problem(exchange, 400, "sql_error", "");
          }
        });
    try (ChargewireConnection connection = connect("", session -> session.execute("SET a = 1"))) {
      connection.getTransactionState();
      lost.set(true);
      SQLException error = assertThrows(SQLException.class, () -> run(connection, "INSERT"));
      assertTrue(error.getMessage().startsWith("Setting up session s2"), error.getMessage());
      assertEquals(1, server.requests("DELETE", "/v1/sessions/s2").size());
      assertThrows(SQLException.class, () -> run(connection, "INSERT"));
      assertEquals("s3", connection.getSessionId());
      run(connection, "INSERT");
    }
    assertEquals(
        "{\"sql\":\"SET a = 1\"}",
        server.requests("POST", "/v1/sessions/s3/statements").get(0).body());
  }

  @Test
  void aStoppedServersSessionIsSetUpByTheFirstWork() throws Exception {
    server.state = "stopped";
    AtomicInteger setups = new AtomicInteger();
    try (ChargewireConnection connection = connect("", session -> setups.incrementAndGet())) {
      assertEquals(0, setups.get());
      run(connection, "a");
      run(connection, "b");
      assertEquals(1, setups.get());
    }
  }

  @Test
  void anAttachedSessionIsNotSetUp() throws Exception {
    sessionDocument("none", true);
    connect("sessionId=theirs", session -> session.execute("SET a = 1")).close();
    assertEquals(0, statements().size());
  }

  // ---- Retries ----

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 4})
  void maxAttemptsBoundsHowOftenABrokenRequestIsSent(int attempts) throws Exception {
    server.route(
        "POST", "/v1/sessions/s1/statements", (exchange, request, path) -> exchange.close());
    // 4 is the default.
    String options = attempts == 4 ? "" : "maxAttempts=" + attempts;
    try (ChargewireConnection connection = connect(options)) {
      SQLException error = assertThrows(SQLException.class, () -> run(connection, "a"));
      assertTrue(error.getSQLState().startsWith("08"), error.getSQLState());
    }
    // The JDK's client may repeat a request once by itself on a connection it had reused, so count
    // the submissions the driver made by their number of requests, not above it.
    int sent = statements().size();
    assertTrue(sent >= attempts && sent <= attempts + 1, attempts + " attempts sent " + sent);
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "101", "x"})
  void maxAttemptsIsChecked(String value) {
    SQLException error = assertThrows(SQLException.class, () -> connect("maxAttempts=" + value));
    assertTrue(error.getMessage().contains("maxAttempts"), error.getMessage());
  }

  // ---- What was lost with a session, and what may have run ----

  private static void autocommitOff(FakeChargewireServer server, ChargewireConnection connection)
      throws SQLException {
    server.route(
        "PATCH",
        "/v1/sessions/[^/]+",
        (exchange, request, path) ->
            json(exchange, 200, "{\"options\":{\"autocommit\":false},\"errors\":{}}"));
    connection.setAutoCommit(false);
  }

  /** Session s1 is lost, and its first replacement cannot be opened. */
  private void loseTheSessionAndOneReplacement() {
    server.route(
        "POST",
        "/v1/sessions/s1/(statements|commit)",
        (exchange, request, path) -> problem(exchange, 404, "session_not_found", ""));
    server.route(
        "GET",
        "/v1/sessions/s1",
        (exchange, request, path) -> problem(exchange, 404, "session_not_found", ""));
    server.route(
        "POST",
        "/v1/sessions/s[2-9]/commit",
        (exchange, request, path) -> FakeChargewireServer.empty(exchange, 204));
    AtomicInteger creates = new AtomicInteger();
    server.route(
        "POST",
        "/v1/sessions",
        (exchange, request, path) -> {
          if (creates.incrementAndGet() == 1) {
            problem(exchange, 500, "internal", "");
          } else {
            json(
                exchange,
                201,
                "{\"session_id\":\"s2\",\"options\":{\"catalog\":\"cat\",\"schema\":\"main\","
                    + "\"autocommit\":false},\"transaction\":\"open\"}");
          }
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLostTransactionIsReportedAlsoAfterAFailedReplacement(boolean byCommit) throws Exception {
    try (ChargewireConnection connection = connect("")) {
      autocommitOff(server, connection);
      run(connection, "INSERT 1");
      loseTheSessionAndOneReplacement();
      if (byCommit) {
        assertThrows(SQLException.class, connection::commit);
      } else {
        assertThrows(SQLException.class, connection::getSchema);
      }
      SQLException error =
          assertThrows(
              SQLException.class,
              () -> {
                if (byCommit) {
                  connection.commit();
                } else {
                  run(connection, "INSERT 2");
                }
              });
      assertEquals("08007", error.getSQLState(), error.getMessage());
      assertEquals(0, server.requests("POST", "/v1/sessions/s2/(statements|commit)").size());
      connection.commit();
    }
  }

  /** The first request to a path breaks after it arrived, and then its session is gone. */
  private void breakThenLose(String path) {
    AtomicInteger calls = new AtomicInteger();
    server.route(
        "POST",
        "/v1/sessions/s1/" + path,
        (exchange, request, matcher) -> {
          if (calls.incrementAndGet() == 1) {
            exchange.close();
          } else {
            problem(exchange, 404, "session_not_found", "");
          }
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"statements", "ingest"})
  void whatMayHaveRunIsNotRunAgain(String kind) throws Exception {
    server.capabilities = "[\"transactions\",\"ingest\"]";
    breakThenLose(kind);
    java.nio.file.Path rows = java.nio.file.Files.createTempFile("rows", ".arrows");
    try (ChargewireConnection connection = connect("")) {
      connection.getTransactionState();
      SQLException error =
          assertThrows(
              SQLNonTransientConnectionException.class,
              () -> {
                if ("ingest".equals(kind)) {
                  connection.bulkIngest("t").load(rows);
                } else {
                  run(connection, "INSERT");
                }
              });
      assertEquals("08007", error.getSQLState(), error.getMessage());
      assertTrue(error.getMessage().contains("cannot tell whether it ran"), error.getMessage());
      assertEquals(2, server.requests("POST", "/v1/sessions/s1/" + kind).size());
      assertEquals(0, server.requests("POST", "/v1/sessions/s2/" + kind).size());
      run(connection, "SELECT");
      assertEquals("s2", connection.getSessionId(), "the connection works on");
    } finally {
      java.nio.file.Files.delete(rows);
    }
  }

  @Test
  void attachingDoesNotMakeASessionReadOnly() throws Exception {
    sessionDocument("none", true);
    SQLException error =
        assertThrows(SQLException.class, () -> connect("sessionId=theirs&readOnly=true"));
    assertTrue(error.getMessage().contains("is not read-only"), error.getMessage());
    assertEquals(0, server.requests("PATCH", ".*").size());
    assertEquals(0, server.requests("DELETE", "/v1/sessions/[^/]+").size());
  }
}
