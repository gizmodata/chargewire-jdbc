package com.gizmodata.chargewire.jdbc;

import static com.gizmodata.chargewire.jdbc.FakeChargewireServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One browser sign-in for several connections ({@code shareSignIn}). */
class SharedSignInTest {
  private final FakeChargewireServer server = browserServer();
  private volatile int lifetime = 3600;

  /** A server whose every sign-in flow completes at its second poll, with a token of its own. */
  private FakeChargewireServer browserServer() {
    try {
      FakeChargewireServer fake = new FakeChargewireServer();
      fake.capabilities = "[\"oauth_browser\"]";
      AtomicInteger flows = new AtomicInteger();
      AtomicInteger polls = new AtomicInteger();
      fake.route(
          "POST",
          "/v1/auth/oauth/flows",
          (exchange, request, path) ->
              json(
                  exchange,
                  201,
                  "{\"flow_id\":\"f"
                      + flows.incrementAndGet()
                      + "\",\"poll_secret\":\"p\",\"authorize_url\":\"https://idp.example/\","
                      + "\"poll_interval_s\":1}"));
      fake.route(
          "POST",
          "/v1/auth/oauth/flows/(f[0-9]+)",
          (exchange, request, path) ->
              json(
                  exchange,
                  200,
                  polls.incrementAndGet() % 2 == 1
                      ? "{\"state\":\"pending\"}"
                      : "{\"state\":\"complete\",\"access_token\":\"browser-"
                          + path.group(1)
                          + "\",\"expires_in\":"
                          + lifetime
                          + "}"));
      return fake;
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @BeforeEach
  @AfterEach
  void forget() {
    ChargewireDriver.forgetSharedSignIns();
  }

  @AfterEach
  void close() {
    server.close();
  }

  private static String url(FakeChargewireServer server, String options) {
    return "jdbc:chargewire://127.0.0.1:"
        + server.port()
        + "?useEncryption=false&authType=oauth_browser&oauthBrowser=none&"
        + options;
  }

  private static ChargewireConnection connect(FakeChargewireServer server, String options)
      throws SQLException {
    return DriverManager.getConnection(url(server, options)).unwrap(ChargewireConnection.class);
  }

  private String token(String options) throws SQLException {
    try (ChargewireConnection connection = connect(server, options)) {
      return connection.getAccessToken();
    }
  }

  private static int signIns(FakeChargewireServer server) {
    return server.requests("POST", "/v1/auth/oauth/flows").size();
  }

  @Test
  void connectionsOpenedTogetherShareOneSignIn() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<String>> tokens = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        tokens.add(pool.submit(() -> token("shareSignIn=true")));
      }
      for (Future<String> token : tokens) {
        assertEquals("browser-f1", token.get());
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, signIns(server));
  }

  @Test
  void nothingIsSharedUnlessAskedForOrUnderAnotherKeyOrTrust() throws Exception {
    assertEquals("browser-f1", token("shareSignIn=true"));
    assertEquals("browser-f2", token("shareSignIn=false"));
    assertEquals("browser-f3", token("shareSignIn=true&signInKey=alice"));
    assertEquals("browser-f4", token("shareSignIn=true&useSystemTrustStore=false"));
    assertEquals("browser-f1", token("shareSignIn=true"));
    assertEquals("browser-f3", token("shareSignIn=true&signInKey=alice"));
    try (FakeChargewireServer other = browserServer()) {
      connect(other, "shareSignIn=true").close();
      assertEquals(1, signIns(other), "another server got its own sign-in");
      for (FakeChargewireServer.Request request : other.requests) {
        String authorization = String.valueOf(request.header("Authorization"));
        assertTrue(List.of("null", "Bearer browser-f1").contains(authorization), authorization);
      }
    }
  }

  @Test
  void forgettingSignsTheNextConnectionIn() throws Exception {
    try (ChargewireConnection open = connect(server, "shareSignIn=true")) {
      ChargewireDriver.forgetSharedSignIns();
      assertEquals("browser-f2", token("shareSignIn=true"));
      assertEquals("browser-f1", open.getAccessToken());
    }
  }

  @Test
  void aTokenAboutToExpireIsNotHandedOn() throws Exception {
    lifetime = 2;
    assertEquals("browser-f1", token("shareSignIn=true"));
    assertEquals("browser-f1", token("shareSignIn=true"));
    Thread.sleep(1600);
    assertEquals("browser-f2", token("shareSignIn=true"));
  }

  @Test
  void aSharedTokenTheServerRefusesIsReplacedOnce() throws Exception {
    assertEquals("browser-f1", token("shareSignIn=true"));
    server.revokedTokens.add("browser-f1");
    assertEquals("browser-f2", token("shareSignIn=true"));
    assertEquals("browser-f2", token("shareSignIn=true"));
    server.revokedTokens.add("browser-f2");
    server.revokedTokens.add("browser-f3");
    SQLException error =
        assertThrows(SQLException.class, () -> connect(server, "shareSignIn=true"));
    assertEquals("token_revoked", ChargewireProblem.of(error).reason());
    assertEquals(3, signIns(server), "one new sign-in, not a loop");
  }

  @Test
  void aConnectionOpenedBeforeTheStopDoesNotSignInAgain() throws Exception {
    try (ChargewireConnection connection = connect(server, "shareSignIn=true")) {
      server.revokedTokens.add("browser-f1");
      SQLException error =
          assertThrows(SQLException.class, () -> connection.createStatement().execute("a"));
      assertEquals("token_revoked", ChargewireProblem.of(error).reason());
      assertEquals(1, signIns(server));
    }
    assertEquals("browser-f2", token("shareSignIn=true"), "the refused token was dropped");
  }

  /**
   * A stop revokes the tokens issued until then. Without sharing, a connection signs in for itself
   * at its first work, so it can never find its own token revoked by an earlier stop; with it, it
   * can, and then signs in once more.
   */
  @Test
  void theFirstWorkOnAStoppedServerNeverFailsForATokenFromBeforeTheStop() throws Exception {
    token("shareSignIn=true");
    token("shareSignIn=false");
    server.revokedTokens.addAll(List.of("browser-f1", "browser-f2"));
    server.state = "stopped";
    server.route(
        "POST",
        "/v1/sessions/[^/]+/statements",
        (exchange, request, path) ->
            json(
                exchange,
                200,
                FakeChargewireServer.document("q", "succeeded", "{\"kind\":\"update\"}")));
    for (String option : List.of("shareSignIn=false", "shareSignIn=true")) {
      int before = signIns(server);
      try (Connection connection = connect(server, option)) {
        assertEquals(before, signIns(server), "connecting to a stopped server signs nobody in");
        connection.createStatement().execute("a");
        assertEquals(before + 1, signIns(server), option);
      }
    }
  }

  @Test
  void onlyABrowserSignInIsShared() {
    SQLInvalidAuthorizationSpecException error =
        assertThrows(
            SQLInvalidAuthorizationSpecException.class,
            () -> DriverManager.getConnection(server.url("shareSignIn=true")));
    assertTrue(error.getMessage().contains("authType=oauth_browser"), error.getMessage());
    assertThrows(
        SQLInvalidAuthorizationSpecException.class, () -> connect(server, "signInKey=alice"));
  }
}
