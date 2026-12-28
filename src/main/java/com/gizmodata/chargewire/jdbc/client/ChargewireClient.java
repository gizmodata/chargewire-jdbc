package com.gizmodata.chargewire.jdbc.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gizmodata.chargewire.jdbc.ChargewireProblem;
import com.gizmodata.chargewire.jdbc.ChargewireProblemException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;

/**
 * Speaks the Chargewire protocol over {@link HttpClient}: discovery, sign-in, and one method per
 * endpoint.
 *
 * <p>Every error response becomes an {@link SQLException} (see {@link SqlErrors}). Requests that
 * are safe to repeat (reads, deletes, and submissions carrying an {@code Idempotency-Key}) are
 * retried when the connection fails before a response arrives. A token the server refuses with
 * {@code invalid_token} is renewed with the connection's credential and the request repeated once,
 * unless the server said the token was revoked or its principal's credentials changed or were
 * dropped (spec §4.2): signing in again would not help, so that error reaches the application with
 * its reason.
 *
 * <p>A server that is starting again after a stop answers {@code server_resuming} (HTTP 503, with
 * {@code Retry-After}) to any request but discovery: the client waits the {@code Retry-After} (3 s
 * when absent, 1 s to 60 s) and repeats the same request until it gets another answer or {@link
 * ConnectionConfig#resumeTimeout()} has passed since the first {@code server_resuming}. Such a
 * server may hold any answer but discovery's for up to 25 s, so every request but discovery waits
 * at least 30 s for its response whatever the request timeout. A request with a limit of its own
 * stops repeating at that limit, and one whose target cannot outlive a stop (a cancel, freeing a
 * result, ending a session) is not repeated at all (see {@link ResumeLimit}).
 *
 * <p>A close or a cancel never signs in: it goes with the token the client holds, even one due for
 * renewal, and is not repeated with a new token after {@code invalid_token}. A sign-in is a new
 * connection to the server, and one that fronts a stopped server starts it for that (spec §11.2); a
 * session whose token no longer works is gone anyway, so such a close is done.
 *
 * <p>Internal API.
 */
public final class ChargewireClient implements AutoCloseable {
  /** The media type of Arrow IPC streams. */
  public static final String ARROW_STREAM = "application/vnd.apache.arrow.stream";

  private static final String JSON = "application/json";
  private static final int MAX_ERROR_BODY = 1 << 20;

  /** The most partitions a client may ask for (spec §6.10). */
  public static final int MAX_RESULT_PARTITIONS = 256;

  /** How long to poll a statement without long-polling. */
  private static final long SHORT_POLLING_NANOS = Duration.ofMillis(250).toNanos();

  /** The problem a server answers while it starts again after a stop. */
  static final String SERVER_RESUMING = "server_resuming";

  /** How long to wait before repeating a {@code server_resuming} answer without Retry-After. */
  static final Duration DEFAULT_RESUME_RETRY_AFTER = Duration.ofSeconds(3);

  /** The longest wait before repeating a {@code server_resuming} answer, whatever it says. */
  static final Duration MAX_RESUME_RETRY_AFTER = Duration.ofSeconds(60);

  /** The shortest wait: {@code Retry-After: 0} must not turn the retries into a busy loop. */
  static final Duration MIN_RESUME_RETRY_AFTER = Duration.ofSeconds(1);

  /**
   * The shortest time a request waits for its answer: a resuming server may hold any answer but
   * discovery's for up to 25 s before sending it (spec §11.2).
   */
  static final Duration REQUEST_TIMEOUT_FLOOR = Duration.ofSeconds(30);

  /** How often a {@code server_resuming} pause looks whether its statement was cancelled. */
  static final Duration CANCEL_CHECK_INTERVAL = Duration.ofMillis(100);

  /** The clock and pause of the {@code server_resuming} retries; replaced only by tests. */
  private static volatile ResumeClock resumeClock = ResumeClock.SYSTEM;

  /** Renew a token this long before the server says it expires. */
  private static final long TOKEN_MARGIN_NANOS = Duration.ofSeconds(30).toNanos();

  /**
   * The {@code reason}s of an {@code invalid_token} (spec §4.2) or {@code session_ended} (§5.6)
   * after which the client must not sign in again on its own: someone withdrew the access, or the
   * credential no longer works. Any other reason, none, or one this driver does not know, allows
   * one new sign-in.
   */
  private static final Set<String> WITHDRAWN =
      Set.of("token_revoked", "credentials_changed", "principal_dropped");

  private final ConnectionConfig config;

  /** Where the protocol is mounted, and how it is spelled there: set once, by discovery. */
  private volatile URI baseUri;

  private volatile Dialect dialect = Dialect.CURRENT;

  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();
  private final String userAgent;
  private volatile Duration requestTimeout;

  /** The server has answered a request, so its address and useEncryption are right. */
  private volatile boolean answered;

  /** The property that sets how long the client waits for answers while it connects. */
  private String timeoutProperty = "connectTimeout";

  private Set<String> capabilities = Set.of();
  private String serverName;
  private String serverVersion;
  private String browserProvider;

  /** Discovery said {@code "state": "stopped"} (spec §3.1, §11.2). */
  private volatile boolean serverStopped;

  /** Connected without signing in, to a stopped server: the first work signs in. */
  private volatile boolean signInPending;

  private final Object signInLock = new Object();
  private Duration roundTrip = Duration.ZERO;
  private String resultCompression;

  private final Object tokenLock = new Object();
  private String accessToken;
  private long tokenRenewAtNanos;
  private boolean tokenExpires;

  /** The token came from another connection's shared browser sign-in. */
  private volatile boolean tokenReused;

  private ChargewireClient(ConnectionConfig config, String userAgent, Duration requestTimeout)
      throws SQLException {
    this.config = config;
    this.baseUri = config.baseUri;
    this.userAgent = userAgent;
    this.requestTimeout = requestTimeout;
    HttpClient.Builder builder =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER);
    if (config.connectTimeout != null) {
      builder.connectTimeout(config.connectTimeout);
    }
    if (config.useEncryption) {
      try {
        builder.sslContext(TlsContexts.create(config));
      } catch (GeneralSecurityException | IOException e) {
        // Suppressed, not the cause: tools that show the innermost cause then show this message.
        SQLException error =
            new SQLNonTransientConnectionException(
                "Cannot set up TLS: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                "08001");
        error.addSuppressed(e);
        throw error;
      }
    }
    this.http = builder.build();
  }

  /**
   * Connects: reads the server's discovery document and signs in, unless discovery says the server
   * is stopped ({@code "state": "stopped"}, which a stand-in such as a resume holder sends for it):
   * then the client signs in at the first request that does work ({@link #signInIfPending()}),
   * since a sign-in is what starts a stopped server, and a connection pool opens connections that
   * may never be used.
   *
   * @param config where and how to connect
   * @param userAgent the {@code User-Agent} to send
   * @param requestTimeout how long to wait for each response's headers, or {@code null}
   * @return a signed-in client, or one that signs in later for a stopped server
   * @throws SQLException if the server cannot be reached, does not speak Chargewire v1, or refuses
   *     the credential
   */
  public static ChargewireClient connect(
      ConnectionConfig config, String userAgent, Duration requestTimeout) throws SQLException {
    // Until the connection is up, wait for answers no longer than for the TCP connect: opening a
    // connection must not hang on a server that accepts connections but never answers.
    ChargewireClient client =
        new ChargewireClient(
            config, userAgent, requestTimeout != null ? requestTimeout : config.connectTimeout);
    if (requestTimeout != null
        && (config.connectTimeout == null || requestTimeout.compareTo(config.connectTimeout) < 0)) {
      client.timeoutProperty = "networkTimeout";
    }
    try {
      client.discover();
      if (client.serverStopped) {
        client.signInPending = true;
      } else {
        client.signIn();
      }
      return client;
    } catch (SQLException | RuntimeException e) {
      client.close();
      throw e;
    }
  }

  /**
   * Replaces the clock and pause of the {@code server_resuming} retries, for tests.
   *
   * @param clock the clock to use, or {@code null} for the system's
   * @return the clock used until now
   */
  public static ResumeClock setResumeClockForTesting(ResumeClock clock) {
    ResumeClock previous = resumeClock;
    resumeClock = clock == null ? ResumeClock.SYSTEM : clock;
    return previous;
  }

  /**
   * Returns a new JSON object for request bodies.
   *
   * @return an empty object
   */
  public ObjectNode newObject() {
    return mapper.createObjectNode();
  }

  /**
   * Returns the protocol spelling the connection speaks, as discovery found it.
   *
   * @return the dialect
   */
  public Dialect dialect() {
    return dialect;
  }

  /**
   * Returns the connection's configuration.
   *
   * @return the configuration
   */
  public ConnectionConfig config() {
    return config;
  }

  /**
   * Sets how long to wait for each response's headers.
   *
   * @param timeout the timeout, or {@code null} to wait forever
   */
  public void setRequestTimeout(Duration timeout) {
    this.requestTimeout = timeout;
  }

  /**
   * Returns how long the client waits for each response's headers.
   *
   * @return the timeout, or {@code null} for none
   */
  public Duration requestTimeout() {
    return requestTimeout;
  }

  /**
   * Returns whether the server lists an optional capability (spec §3.1).
   *
   * @param capability for example {@code prepared_statements}
   * @return {@code true} if listed
   */
  public boolean hasCapability(String capability) {
    return capabilities.contains(capability);
  }

  /**
   * Returns the server's name from its discovery document.
   *
   * @return the name, or {@code null}
   */
  public String serverName() {
    return serverName;
  }

  /**
   * Returns the server's version from its discovery document.
   *
   * @return the version, or {@code null}
   */
  public String serverVersion() {
    return serverVersion;
  }

  // ---- Discovery and authentication ----

  private void discover() throws SQLException {
    long[] times = new long[2];
    JsonNode doc = discoveryDocument(times);
    if (!dialect.protocol().equals(doc.path("protocol").asText())) {
      throw new SQLNonTransientConnectionException(
          baseUri + " is not a Chargewire server (no \"protocol\": \"chargewire\")", "08001");
    }
    boolean v1 = false;
    for (JsonNode version : doc.path("protocol_versions")) {
      v1 |= "1".equals(version.asText());
    }
    if (!v1) {
      throw new SQLNonTransientConnectionException(
          "The server does not speak Chargewire version 1: " + doc.path("protocol_versions"),
          "08001");
    }
    Set<String> listed = new HashSet<>();
    for (JsonNode capability : doc.path("capabilities")) {
      listed.add(capability.asText());
    }
    capabilities = Set.copyOf(listed);
    serverName = doc.path("server").path("name").asText(null);
    serverVersion = doc.path("server").path("version").asText(null);
    browserProvider = doc.path("auth").path("oauth_browser").path("provider").asText(null);
    // An open value: only "stopped" changes anything, and a server that is serving sends none.
    serverStopped = "stopped".equals(doc.path("state").asText(null));
    roundTrip = Duration.ofNanos(times[1] - times[0]);
    if (IpcCompression.AUTO.equals(config.ipcCompression)
        && roundTrip.compareTo(IpcCompression.FAR_LINK) >= 0) {
      // The first exchange also opened the connection (TCP, and TLS), so it took a round trip or
      // more longer than one; time a second on the open connection before calling the link far.
      try {
        send(timedDiscovery(baseUri, times), timed(times), false, false);
        Duration again = Duration.ofNanos(times[1] - times[0]);
        if (again.compareTo(roundTrip) < 0) {
          roundTrip = again;
        }
      } catch (SQLException e) {
        // Keep the first measurement.
      }
    }
    resultCompression = IpcCompression.codec(config.ipcCompression, capabilities, roundTrip);
  }

  /**
   * Reads the discovery document at the base path. When that answers 404 and the configuration
   * names a fallback dialect, reads it at the fallback's root instead, and if the server there
   * announces that dialect's protocol, the connection speaks it from then on. Otherwise the first
   * error stands.
   */
  private JsonNode discoveryDocument(long[] times) throws SQLException {
    try {
      return json(send(timedDiscovery(baseUri, times), timed(times), true, false), "discovery");
    } catch (SQLException e) {
      Dialect fallback = config.fallback;
      ChargewireProblem problem = ChargewireProblem.of(e);
      if (fallback == null || problem == null || problem.status() != 404) {
        throw notAServer(e, problem);
      }
      URI fallbackUri = baseUri.resolve(fallback.root());
      JsonNode doc;
      try {
        doc =
            json(send(timedDiscovery(fallbackUri, times), timed(times), true, false), "discovery");
      } catch (SQLException ignored) {
        throw notAServer(e, problem);
      }
      if (!fallback.protocol().equals(doc.path("protocol").asText())) {
        throw notAServer(e, problem);
      }
      baseUri = fallbackUri;
      dialect = fallback;
      return doc;
    }
  }

  /** Says what an error page in place of discovery means; any other error stays as it is. */
  private SQLException notAServer(SQLException error, ChargewireProblem problem) {
    if (problem == null || !ChargewireProblem.CLIENT_HTTP_ERROR.equals(problem.code())) {
      return error;
    }
    String answer =
        problem.detail() != null
            ? problem.detail()
            : problem.title() != null ? problem.title() : "HTTP " + problem.status();
    // In the problem itself, not a note after it, so that the innermost exception says it too.
    return SqlErrors.toSqlException(
        new ChargewireProblem(
            problem.status(),
            problem.code(),
            problem.title(),
            baseUri
                + " answered, but not as a Chargewire server does. Check the host and port, and any"
                + " proxy in front of the server: "
                + answer,
            problem.sqlState(),
            problem.requestId(),
            null));
  }

  /** The discovery request, noting in {@code times[0]} when it goes out. */
  private Supplier<HttpRequest.Builder> timedDiscovery(URI target, long[] times) {
    return () -> {
      times[0] = System.nanoTime();
      // Discovery is never held (spec §11.2): a silent server must not stall the connect.
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(target).header("User-Agent", userAgent).GET();
      Duration timeout = requestTimeout;
      if (timeout != null) {
        builder.timeout(timeout);
      }
      return builder;
    };
  }

  /** Reads a body, noting in {@code times[1]} when the response's headers arrived. */
  private static HttpResponse.BodyHandler<byte[]> timed(long[] times) {
    return info -> {
      times[1] = System.nanoTime();
      return HttpResponse.BodyHandlers.ofByteArray().apply(info);
    };
  }

  /**
   * Returns the Arrow compression results are asked in (spec §8.2).
   *
   * @return {@code lz4_frame}, {@code zstd}, or {@code none}
   */
  public String resultCompression() {
    return resultCompression == null ? IpcCompression.NONE : resultCompression;
  }

  /**
   * Returns how long the discovery request took, from sending it to its response's headers: about
   * one network round trip.
   *
   * @return the round trip
   */
  public Duration discoveryRoundTrip() {
    return roundTrip;
  }

  /**
   * Returns whether the client connected without signing in because discovery said the server was
   * stopped, and has not signed in since.
   *
   * @return {@code true} until the first sign-in on such a connection
   */
  public boolean signInPending() {
    return signInPending;
  }

  /**
   * Signs in now if the client connected to a stopped server without signing in; otherwise does
   * nothing. The sign-in starts the server, and waits for it as any request does ({@code
   * server_resuming}); a refused credential fails here as it would have at connect.
   *
   * @throws SQLException if the sign-in fails
   */
  public void signInIfPending() throws SQLException {
    if (!signInPending) {
      return;
    }
    synchronized (signInLock) {
      if (signInPending) {
        signIn();
        signInPending = false;
      }
    }
  }

  private void signIn() throws SQLException {
    ConnectionConfig.Credential credential = config.credential();
    switch (credential) {
      case TOKEN:
        synchronized (tokenLock) {
          accessToken = config.token;
          tokenExpires = false;
        }
        return;
      case PASSWORD:
        if (config.password == null) {
          throw new SQLInvalidAuthorizationSpecException(
              "A password is required with user '" + config.user + "'", "28000");
        }
        requestToken(credential);
        return;
      case SUBJECT_TOKEN:
        requestToken(credential);
        return;
      case CLIENT_CERTIFICATE:
        // Only a server that maps certificates to users offers the grant (spec §4.4).
        if (!hasCapability("mtls_identity")) {
          throw new SQLInvalidAuthorizationSpecException(
              "The server does not offer sign-in with a client certificate (no capability"
                  + " mtls_identity); use authType=password",
              "28000");
        }
        requestToken(credential);
        return;
      case BROWSER:
        if (!hasCapability("oauth_browser")) {
          throw new SQLInvalidAuthorizationSpecException(
              "The server does not offer browser sign-in (no capability oauth_browser); use"
                  + " authType=password",
              "28000");
        }
        if (config.shareSignIn) {
          boolean[] fresh = new boolean[1];
          use(SharedSignIns.get(config, this::browserSignIn, fresh));
          tokenReused = !fresh[0];
        } else {
          use(browserSignIn());
        }
        return;
      default:
        throw new SQLInvalidAuthorizationSpecException(
            "No credentials: set user and password, token, or subjectToken", "28000");
    }
  }

  /** Takes the token of a browser sign-in. */
  private void use(SharedSignIns.Token token) {
    synchronized (tokenLock) {
      accessToken = token.value;
      tokenExpires = !token.lifetime.isZero() && !token.lifetime.isNegative();
      tokenRenewAtNanos = token.issuedNanos + token.lifetime.toNanos() - TOKEN_MARGIN_NANOS;
    }
  }

  /**
   * Signs in again if the server refused a token that another connection's browser sign-in got
   * ({@code shareSignIn}): it may have been revoked since, by a stop of the server for one. This
   * connection has not signed in itself yet, so doing that now is what it would have done without
   * sharing. For the request that opens a connection's first session.
   *
   * @param error the error of that request
   * @return whether the client has another token now, and the request can be sent again
   * @throws SQLException if the sign-in fails
   */
  public boolean signedInAgain(SQLException error) throws SQLException {
    if (!tokenReused || !"invalid_token".equals(ChargewireProblem.codeOf(error))) {
      return false;
    }
    signIn();
    // Whoever signed in now, this connection does not ask the person a second time.
    tokenReused = false;
    return true;
  }

  /**
   * Returns the access token the connection sends, renewed first when it is about to expire and the
   * connection can sign in again by itself.
   *
   * @return the token, or {@code null} before the client has signed in
   * @throws SQLException if renewing it fails
   */
  public String accessToken() throws SQLException {
    return signInPending ? null : currentToken();
  }

  /**
   * Returns whether a text can be a TLS server name: a host name or an IP address.
   *
   * @param name the text
   * @return {@code true} if it can
   */
  public static boolean isTlsServerName(String name) {
    try {
      NamedTlsContext.check(name);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private void requestToken(ConnectionConfig.Credential credential) throws SQLException {
    ObjectNode body = newObject();
    if (credential == ConnectionConfig.Credential.PASSWORD) {
      body.put("grant_type", "password")
          .put("username", config.user)
          .put("password", config.password);
    } else if (credential == ConnectionConfig.Credential.CLIENT_CERTIFICATE) {
      // The credential is the certificate this connection presents; the token is bound to it.
      body.put("grant_type", "client_certificate");
    } else {
      body.put("grant_type", "token_exchange").put("subject_token", config.subjectToken);
    }
    byte[] bytes = bytes(body);
    long now = System.nanoTime();
    HttpResponse<byte[]> response =
        send(
            () ->
                request(uri("/v1/auth/token"))
                    .header("Content-Type", JSON)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)),
            handlerBytes(),
            true,
            false);
    JsonNode doc = json(response, "token");
    String token = doc.path("access_token").asText(null);
    if (token == null || token.isEmpty()) {
      throw new SQLNonTransientConnectionException(
          "The token response has no access_token", "08001");
    }
    long expiresIn = doc.path("expires_in").asLong(0);
    synchronized (tokenLock) {
      accessToken = token;
      tokenExpires = expiresIn > 0;
      tokenRenewAtNanos = now + Duration.ofSeconds(expiresIn).toNanos() - TOKEN_MARGIN_NANOS;
    }
  }

  /**
   * Returns how long a request waits for its answer: the request timeout, but at least {@link
   * #REQUEST_TIMEOUT_FLOOR}, because a resuming server may hold an answer before sending it.
   *
   * @param requestTimeout the connection's request timeout, or {@code null} for none
   * @return the request's timeout, or {@code null} for none
   */
  static Duration heldTimeout(Duration requestTimeout) {
    if (requestTimeout == null) {
      return null;
    }
    return requestTimeout.compareTo(REQUEST_TIMEOUT_FLOOR) < 0
        ? REQUEST_TIMEOUT_FLOOR
        : requestTimeout;
  }

  /**
   * Browser sign-in (spec §4.3): creates a flow, shows its authorize URL, and polls with the flow's
   * secret (in the body, never logged) until the person has signed in.
   */
  private SharedSignIns.Token browserSignIn() throws SQLException {
    HttpResponse<byte[]> created =
        send(
            () -> postJson(uri("/v1/auth/oauth/flows"), "{}".getBytes(StandardCharsets.UTF_8)),
            handlerBytes(),
            true,
            false);
    JsonNode flow = json(created, "browser sign-in");
    String flowId = flow.path("flow_id").asText("");
    String pollSecret = flow.path("poll_secret").asText("");
    String authorizeUrl = flow.path("authorize_url").asText("");
    if (flowId.isEmpty() || pollSecret.isEmpty() || authorizeUrl.isEmpty()) {
      throw SqlErrors.protocolError(
          "The browser sign-in response lacks flow_id, poll_secret or authorize_url");
    }
    long interval = Math.max(1, flow.path("poll_interval_s").asLong(2));
    String what =
        (serverName == null ? "the server" : serverName)
            + (browserProvider == null || browserProvider.isEmpty()
                ? ""
                : " with " + browserProvider);
    BrowserOpener.open(config.browserCommand, authorizeUrl, what, System.err);

    byte[] poll = bytes(newObject().put("poll_secret", pollSecret));
    URI target = uri("/v1/auth/oauth/flows/" + encode(flowId));
    long deadline = System.nanoTime() + config.browserTimeout.toNanos();
    while (true) {
      long now = System.nanoTime();
      HttpResponse<byte[]> response;
      try {
        // Not retried: a poll that completed but whose answer was lost can't be repeated
        // (the token is handed out once).
        response = http.send(postJson(target, poll).build(), handlerBytes());
      } catch (HttpTimeoutException e) {
        // One on a new connection too: the server has answered before.
        throw ConnectionFailures.noAnswer(e, baseUri, "");
      } catch (IOException e) {
        throw connectionError(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException("Interrupted during the browser sign-in", "HY008", e);
      }
      if (response.statusCode() >= 400) {
        ChargewireProblem problem = readProblem(response);
        if ("flow_not_found".equals(problem.code())) {
          SQLException expired =
              new SQLInvalidAuthorizationSpecException(
                  "The browser sign-in expired or was already used; connect again to sign in",
                  "28000",
                  problem.status());
          expired.initCause(new ChargewireProblemException(problem));
          throw expired;
        }
        throw SqlErrors.toSqlException(problem);
      }
      JsonNode doc = json(response, "browser sign-in");
      String state = doc.path("state").asText("");
      if ("complete".equals(state)) {
        String token = doc.path("access_token").asText("");
        if (token.isEmpty()) {
          throw SqlErrors.protocolError("The browser sign-in completed without an access_token");
        }
        return new SharedSignIns.Token(
            token, Duration.ofSeconds(doc.path("expires_in").asLong(0)), now);
      }
      if ("failed".equals(state)) {
        throw failedFlow(doc.path("error"));
      }
      // pending, or a state of a later version: not terminal, so keep polling (spec §12).
      if (System.nanoTime() - deadline > 0) {
        throw new SQLTimeoutException(
            "The browser sign-in was not completed within "
                + config.browserTimeout.toSeconds()
                + " s",
            "HYT00");
      }
      try {
        Thread.sleep(Math.min(Duration.ofSeconds(interval).toMillis(), remainingMillis(deadline)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException("Interrupted during the browser sign-in", "HY008", e);
      }
    }
  }

  /**
   * The error of a failed browser sign-in (spec §4.3.2). Its code arrives inside a {@code 200} poll
   * answer, so the problem has no HTTP status. {@code identity_provider_error} is the server
   * failing to reach the provider; {@code access_denied}, {@code invalid_credentials} and a code
   * this driver does not know (a generic refusal, spec §12) are authorization errors.
   */
  static SQLException failedFlow(JsonNode error) {
    String code = error.path("code").asText("");
    String detail = error.path("detail").asText("");
    String text =
        "The browser sign-in failed"
            + (code.isEmpty() ? "" : " (" + code + ")")
            + (detail.isEmpty() ? "" : ": " + detail);
    if (code.isEmpty()) {
      return new SQLInvalidAuthorizationSpecException(text, "28000");
    }
    boolean providerFailed = "identity_provider_error".equals(code);
    return SqlErrors.toSqlException(
        new ChargewireProblem(0, code, null, text, providerFailed ? "08004" : "28000", null, null));
  }

  private static long remainingMillis(long deadlineNanos) {
    return Math.max(1, Duration.ofNanos(deadlineNanos - System.nanoTime()).toMillis() + 1);
  }

  /**
   * Returns whether the client can get a new access token on its own, with the connection's
   * password, subject token or client certificate.
   *
   * @return {@code false} for a token given as a property or from a browser sign-in
   */
  public boolean canRenewToken() {
    ConnectionConfig.Credential credential = config.credential();
    return credential == ConnectionConfig.Credential.PASSWORD
        || credential == ConnectionConfig.Credential.SUBJECT_TOKEN
        || credential == ConnectionConfig.Credential.CLIENT_CERTIFICATE;
  }

  /**
   * Returns whether a token refused for this {@code reason} may be replaced by signing in again
   * with the same credential (spec §4.2, §5.6).
   *
   * @param reason the problem's {@code reason}, or {@code null}
   * @return {@code false} after {@code token_revoked}, {@code credentials_changed} and {@code
   *     principal_dropped}
   */
  public static boolean mayRenewAfter(String reason) {
    return reason == null || !WITHDRAWN.contains(reason);
  }

  /**
   * Gets a new access token with the connection's credential (after {@code session_ended}).
   *
   * @throws SQLException if the credential cannot be renewed or is refused
   */
  public void renewToken() throws SQLException {
    if (config.credential() == ConnectionConfig.Credential.BROWSER) {
      throw new SQLInvalidAuthorizationSpecException(
          "The access token from the browser sign-in can no longer be used; reconnect to sign in"
              + " again",
          "28000");
    }
    if (!canRenewToken()) {
      throw new SQLInvalidAuthorizationSpecException(
          "The access token can no longer be used and the connection has no credential to get a"
              + " new one; reconnect with a new token",
          "28000");
    }
    requestToken(config.credential());
  }

  private String currentToken() throws SQLException {
    boolean renew;
    synchronized (tokenLock) {
      renew = tokenExpires && System.nanoTime() - tokenRenewAtNanos > 0 && canRenewToken();
    }
    if (renew) {
      renewToken();
    }
    return heldToken();
  }

  /** The token the client holds, renewed or not: for a close or a cancel, which never signs in. */
  private String heldToken() {
    synchronized (tokenLock) {
      return accessToken;
    }
  }

  // ---- Sessions (spec §5) ----

  /**
   * Creates a session.
   *
   * @param options the session options to start with
   * @return the session document
   * @throws SQLException on any error
   */
  public JsonNode createSession(ObjectNode options) throws SQLException {
    byte[] body = bytes(newObject().set("options", options));
    return json(
        send(() -> postJson(uri("/v1/sessions"), body), handlerBytes(), true, true), "session");
  }

  /**
   * Reads a session document.
   *
   * @param sessionId the session
   * @return the session document
   * @throws SQLException on any error, {@code session_not_found} included
   */
  public JsonNode getSession(String sessionId) throws SQLException {
    return getSession(sessionId, null);
  }

  /**
   * Reads a session document, waiting at most a given time for the answer.
   *
   * @param sessionId the session
   * @param timeout how long to wait, or {@code null} for the connection's request timeout
   * @return the session document
   * @throws SQLException on any error, {@code session_not_found} included
   */
  public JsonNode getSession(String sessionId, Duration timeout) throws SQLException {
    return readSession(sessionId, timeout, true);
  }

  /**
   * Reads a session document only to see whether the session is still there, as a connection pool's
   * check does: with the token the client holds, never signing in, before the request or after
   * {@code invalid_token}. A sign-in is a new connection to the server, and one that fronts a
   * stopped server starts it for that (spec §11.2); the check must not start one for nobody.
   *
   * @param sessionId the session
   * @param timeout how long to wait, or {@code null} for the connection's request timeout
   * @return the session document
   * @throws SQLException on any error, {@code session_not_found} and {@code invalid_token} included
   */
  public JsonNode probeSession(String sessionId, Duration timeout) throws SQLException {
    return readSession(sessionId, timeout, false);
  }

  private JsonNode readSession(String sessionId, Duration timeout, boolean mayRenew)
      throws SQLException {
    return json(
        send(
            () -> {
              HttpRequest.Builder builder = request(sessionUri(sessionId, "")).GET();
              if (timeout != null) {
                builder.timeout(timeout);
              }
              return builder;
            },
            handlerBytes(),
            true,
            true,
            timeout == null ? ResumeLimit.UNLIMITED : ResumeLimit.within(timeout),
            mayRenew),
        "session");
  }

  /**
   * Sets session options.
   *
   * @param sessionId the session
   * @param options the options to set
   * @return the response, with {@code options} and perhaps {@code errors}
   * @throws SQLException on any error
   */
  public JsonNode patchSession(String sessionId, ObjectNode options) throws SQLException {
    byte[] body = bytes(newObject().set("options", options));
    return json(
        send(
            () ->
                request(sessionUri(sessionId, ""))
                    .header("Content-Type", JSON)
                    .method("PATCH", HttpRequest.BodyPublishers.ofByteArray(body)),
            handlerBytes(),
            true,
            true),
        "session options");
  }

  /**
   * Ends a session; a session the server no longer has is already ended, and so is one on a server
   * that is resuming: no session survives a stop (spec §11.2), so the request is not repeated. It
   * never signs in: a session whose token no longer works is ended too.
   *
   * @param sessionId the session
   * @throws SQLException on any other error
   */
  public void deleteSession(String sessionId) throws SQLException {
    try {
      sendCleanup(() -> request(sessionUri(sessionId, "")).DELETE());
    } catch (SQLException e) {
      if (!nothingLeftToClose(e, "session_not_found")) {
        throw e;
      }
    }
  }

  /**
   * Commits or rolls back the session's transaction (spec §5.5).
   *
   * @param sessionId the session
   * @param commit {@code true} to commit, {@code false} to roll back
   * @throws SQLException on any error
   */
  public void endTransaction(String sessionId, boolean commit) throws SQLException {
    URI target = sessionUri(sessionId, commit ? "/commit" : "/rollback");
    send(
        () -> request(target).POST(HttpRequest.BodyPublishers.noBody()),
        handlerDiscard(),
        false,
        true);
  }

  // ---- Statements (spec §6, §7) ----

  /** How to submit one statement. */
  public static final class SubmitOptions {
    final long timeoutMillis;
    final boolean async;
    final int resultPartitions;
    final boolean anyOrder;
    final BooleanSupplier cancelled;
    final String queryTag;

    /**
     * Creates submit options for a result in one partition.
     *
     * @param timeoutMillis {@code Chargewire-Statement-Timeout}, or 0 for none
     * @param async submit with {@code respond-async} and expect a status document
     */
    public SubmitOptions(long timeoutMillis, boolean async) {
      this(timeoutMillis, async, 1, false);
    }

    /**
     * Creates submit options.
     *
     * @param timeoutMillis {@code Chargewire-Statement-Timeout}, or 0 for none
     * @param async submit with {@code respond-async} and expect a status document
     * @param resultPartitions {@code Chargewire-Result-Partitions}: the most partitions to read at
     *     once (spec §6.10); 1 asks for none
     * @param anyOrder {@code Chargewire-Result-Order: any}: the rows' order does not matter
     */
    public SubmitOptions(
        long timeoutMillis, boolean async, int resultPartitions, boolean anyOrder) {
      this(timeoutMillis, async, resultPartitions, anyOrder, null, null);
    }

    private SubmitOptions(
        long timeoutMillis,
        boolean async,
        int resultPartitions,
        boolean anyOrder,
        BooleanSupplier cancelled,
        String queryTag) {
      this.timeoutMillis = timeoutMillis;
      this.async = async;
      this.resultPartitions = resultPartitions;
      this.anyOrder = anyOrder;
      this.cancelled = cancelled;
      this.queryTag = queryTag;
    }

    /**
     * Returns these options with a query tag.
     *
     * @param queryTag {@code Chargewire-Query-Tag} as it is sent, or {@code null} for none
     * @return the new options
     */
    public SubmitOptions queryTag(String queryTag) {
      return new SubmitOptions(
          timeoutMillis, async, resultPartitions, anyOrder, cancelled, queryTag);
    }

    /**
     * Returns these options with a check for a cancel: while the server is resuming, the submission
     * stops waiting once the check says the statement was cancelled.
     *
     * @param cancelled whether the statement was cancelled
     * @return the new options
     */
    public SubmitOptions cancelledWhen(BooleanSupplier cancelled) {
      return new SubmitOptions(
          timeoutMillis, async, resultPartitions, anyOrder, cancelled, queryTag);
    }

    /**
     * Returns whether the submission asks for {@code Chargewire-Result-Order: any}.
     *
     * @return {@code true} if the rows' order does not matter
     */
    public boolean anyOrder() {
      return anyOrder;
    }
  }

  /** The answer to a submission: a result stream, or a statement document. */
  public static final class Submission {
    private final StatementDocument document;
    private final ArrowResponse arrow;

    Submission(StatementDocument document, ArrowResponse arrow) {
      this.document = document;
      this.arrow = arrow;
    }

    /**
     * Returns the statement document, for a JSON answer.
     *
     * @return the document, or {@code null} when the result is streaming
     */
    public StatementDocument document() {
      return document;
    }

    /**
     * Returns the streaming result, for an Arrow answer.
     *
     * @return the response, or {@code null} for a JSON answer
     */
    public ArrowResponse arrow() {
      return arrow;
    }

    /**
     * Returns the statement's id.
     *
     * @return the id
     */
    public String statementId() {
      return document != null ? document.statementId() : arrow.statementId();
    }
  }

  /** An Arrow IPC stream in a response body. */
  public static final class ArrowResponse {
    private final InputStream body;
    private final String statementId;
    private final String partitions;
    private final String order;

    ArrowResponse(InputStream body, String statementId) {
      this(body, statementId, null, null);
    }

    ArrowResponse(InputStream body, String statementId, String partitions, String order) {
      this.body = body;
      this.statementId = statementId;
      this.partitions = partitions;
      this.order = order;
    }

    /**
     * Returns the {@code Chargewire-Result-Partitions} header of a streamed result (spec §6.10):
     * how many partitions the result is split into, this response being partition 0.
     *
     * @return the header's value, or {@code null} for a result in one partition
     */
    public String partitions() {
      return partitions;
    }

    /**
     * Returns the {@code Chargewire-Result-Order} header of a streamed result split into
     * partitions.
     *
     * @return {@code interleaved} or {@code any}, or {@code null}
     */
    public String order() {
      return order;
    }

    /**
     * Returns the body. Closing it before the end releases the connection.
     *
     * @return the body
     */
    public InputStream body() {
      return body;
    }

    /**
     * Returns the {@code Chargewire-Statement-Id} the response named.
     *
     * @return the id, or {@code null}
     */
    public String statementId() {
      return statementId;
    }
  }

  /**
   * Submits a statement (spec §6.1).
   *
   * @param sessionId the session
   * @param body {@code {"sql": …, "parameters": …}}
   * @param options timeout and path
   * @return a result stream or a statement document
   * @throws SQLException if the server refuses the statement
   */
  public Submission submit(String sessionId, ObjectNode body, SubmitOptions options)
      throws SQLException {
    byte[] bytes = bytes(body);
    return execute(sessionUri(sessionId, "/statements"), JSON, bytes, options);
  }

  /**
   * Prepares a statement (spec §7.1).
   *
   * @param sessionId the session
   * @param sql the statement
   * @return {@code {prepared_id, parameter_schema, result_schema}}
   * @throws SQLException if the server refuses the statement
   */
  public JsonNode prepare(String sessionId, String sql) throws SQLException {
    byte[] body = bytes(newObject().put("sql", sql));
    return json(
        send(() -> postJson(sessionUri(sessionId, "/prepared"), body), handlerBytes(), false, true),
        "prepared statement");
  }

  /**
   * Executes a prepared statement (spec §7.2).
   *
   * @param sessionId the session
   * @param preparedId the prepared statement
   * @param contentType {@code application/json} or the Arrow stream type
   * @param body the parameters
   * @param options timeout and path
   * @return a result stream or a statement document
   * @throws SQLException if the server refuses the execution
   */
  public Submission executePrepared(
      String sessionId, String preparedId, String contentType, byte[] body, SubmitOptions options)
      throws SQLException {
    URI target = sessionUri(sessionId, "/prepared/" + preparedId + "/execute");
    return execute(target, contentType, body, options);
  }

  /**
   * Closes a prepared statement; one the server no longer has is already closed, and so is one on a
   * server that is resuming (nothing survives a stop) or in a session whose token no longer works.
   *
   * @param sessionId the session
   * @param preparedId the prepared statement
   * @throws SQLException on any other error
   */
  public void closePrepared(String sessionId, String preparedId) throws SQLException {
    try {
      sendCleanup(() -> request(sessionUri(sessionId, "/prepared/" + preparedId)).DELETE());
    } catch (SQLException e) {
      if (!nothingLeftToClose(e, "prepared_not_found")) {
        throw e;
      }
    }
  }

  private Submission execute(URI target, String contentType, byte[] body, SubmitOptions options)
      throws SQLException {
    String idempotencyKey = UUID.randomUUID().toString();
    HttpResponse<InputStream> response =
        send(
            () -> {
              HttpRequest.Builder builder =
                  request(target)
                      .header("Content-Type", contentType)
                      .header("Idempotency-Key", idempotencyKey)
                      .POST(HttpRequest.BodyPublishers.ofByteArray(body));
              if (options.async) {
                builder.header("Accept", JSON).header("Prefer", "respond-async");
              } else {
                builder.header("Accept", ARROW_STREAM);
              }
              if (options.timeoutMillis > 0) {
                builder.header(
                    dialect.header("Statement-Timeout"), Long.toString(options.timeoutMillis));
              }
              if (options.queryTag != null) {
                builder.header(dialect.header("Query-Tag"), options.queryTag);
              }
              if (config.retainResults != null) {
                builder.header(dialect.header("Retain-Result"), config.retainResults.toString());
              }
              if (options.resultPartitions > 1 && hasCapability("result_partitions")) {
                builder.header(
                    dialect.header("Result-Partitions"),
                    Integer.toString(Math.min(options.resultPartitions, MAX_RESULT_PARTITIONS)));
                builder.header(
                    dialect.header("Result-Order"), options.anyOrder ? "any" : "preserve");
              }
              if (followsLocations()) {
                builder.header(dialect.header("Result-Locations"), "remote");
              }
              acceptCompression(builder);
              return builder;
            },
            HttpResponse.BodyHandlers.ofInputStream(),
            true,
            true,
            ResumeLimit.forStatement(options.timeoutMillis, options.cancelled));
    if (isArrow(response)) {
      return new Submission(
          null,
          new ArrowResponse(
              response.body(),
              response.headers().firstValue(dialect.header("Statement-Id")).orElse(null),
              response.headers().firstValue(dialect.header("Result-Partitions")).orElse(null),
              response.headers().firstValue(dialect.header("Result-Order")).orElse(null)));
    }
    return new Submission(statementDocument(readJson(response)), null);
  }

  /**
   * Returns whether the driver reads partitions held by other servers: only from a server with the
   * {@code result_locations} capability (spec §6.2).
   *
   * @return {@code true} if submissions ask for remote locations
   */
  public boolean followsLocations() {
    return hasCapability("result_locations");
  }

  /**
   * Reads a statement's status (spec §6.3).
   *
   * @param sessionId the session
   * @param statementId the statement
   * @param waitSeconds how long the server may hold the answer for a state change, or 0
   * @return the statement document
   * @throws SQLException on any error
   */
  public StatementDocument status(String sessionId, String statementId, int waitSeconds)
      throws SQLException {
    int wait = hasCapability("long_poll") ? waitSeconds : 0;
    URI target = sessionUri(sessionId, "/statements/" + statementId);
    HttpResponse<byte[]> response =
        send(
            () -> {
              HttpRequest.Builder builder = request(target).GET();
              if (wait > 0) {
                builder.header("Prefer", "wait=" + wait);
                Duration timeout = heldTimeout(requestTimeout);
                if (timeout != null) {
                  builder.timeout(timeout.plusSeconds(wait));
                }
              }
              return builder;
            },
            handlerBytes(),
            true,
            true);
    return statementDocument(json(response, "statement"));
  }

  /**
   * Waits until a statement reaches a terminal state, long-polling when the server offers it.
   *
   * @param sessionId the session
   * @param statementId the statement
   * @return the terminal statement document
   * @throws SQLException on any error, or if the waiting thread is interrupted
   */
  public StatementDocument awaitTerminal(String sessionId, String statementId) throws SQLException {
    // Most statements finish within milliseconds, so poll briefly before long-polling: some
    // servers hold a long-poll on a statement that has already finished for its whole wait
    // (spec §6.3 now forbids it). Long-poll waits then grow from a second to pollWait.
    long shortPollsEnd = System.nanoTime() + SHORT_POLLING_NANOS;
    long pauseMillis = 1;
    int wait = 1;
    for (; ; ) {
      boolean longPoll =
          hasCapability("long_poll")
              && config.pollWaitSeconds > 0
              && System.nanoTime() - shortPollsEnd > 0;
      StatementDocument document =
          status(sessionId, statementId, longPoll ? Math.min(wait, config.pollWaitSeconds) : 0);
      if (document.state().isTerminal()) {
        return document;
      }
      if (longPoll) {
        wait = Math.min(wait * 2, config.pollWaitSeconds);
      } else {
        try {
          Thread.sleep(pauseMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new SQLException("Interrupted while waiting for a statement", "HY008", e);
        }
        pauseMillis = Math.min(pauseMillis * 2, 1000);
      }
    }
  }

  /**
   * Fetches a result partition from a batch on (spec §6.4).
   *
   * @param sessionId the session
   * @param statementId the statement
   * @param partition the partition's index
   * @param location the partition's server, or {@code null} for this one
   * @param fromBatch the first batch to send
   * @return the Arrow stream
   * @throws SQLException on any error, {@code result_not_ready} included
   */
  public ArrowResponse result(
      String sessionId, String statementId, int partition, URI location, long fromBatch)
      throws SQLException {
    String path = "/statements/" + statementId + "/result?partition=" + partition;
    if (fromBatch > 0) {
      path += "&from_batch=" + fromBatch;
    }
    URI target =
        location == null
            ? sessionUri(sessionId, path)
            : URI.create(
                trimSlash(checkLocation(location).toString()) + "/v1/sessions/" + sessionId + path);
    HttpResponse<InputStream> response =
        send(
            () -> {
              HttpRequest.Builder builder = request(target).header("Accept", ARROW_STREAM).GET();
              acceptCompression(builder);
              return builder;
            },
            HttpResponse.BodyHandlers.ofInputStream(),
            true,
            true);
    if (!isArrow(response)) {
      discard(response.body());
      throw SqlErrors.protocolError("The result response is not an Arrow stream");
    }
    return new ArrowResponse(response.body(), statementId);
  }

  /**
   * Checks a partition's location before the access token goes there: the driver asked for remote
   * locations, and the location is an absolute HTTP URL that keeps TLS when the connection uses it.
   */
  private URI checkLocation(URI location) throws SQLException {
    if (!followsLocations()) {
      throw SqlErrors.protocolError(
          "The server gave a partition the location "
              + location
              + " though the driver did not send Chargewire-Result-Locations");
    }
    String scheme =
        location.getScheme() == null ? "" : location.getScheme().toLowerCase(Locale.ROOT);
    boolean allowed = "https".equals(scheme) || ("http".equals(scheme) && !config.useEncryption);
    if (!location.isAbsolute() || location.getHost() == null || !allowed) {
      throw SqlErrors.protocolError(
          "A partition's location is not an absolute "
              + (config.useEncryption ? "https" : "http")
              + " URL: "
              + location);
    }
    return location;
  }

  /**
   * Cancels a statement (spec §6.8).
   *
   * @param sessionId the session
   * @param statementId the statement
   * @throws SQLException on any error
   */
  public void cancel(String sessionId, String statementId) throws SQLException {
    URI target = sessionUri(sessionId, "/statements/" + statementId + "/cancel");
    // A statement does not survive a stop, so a cancel is not repeated while the server resumes.
    sendCleanup(() -> request(target).POST(HttpRequest.BodyPublishers.noBody()));
  }

  /**
   * Cancels every statement the session is running or has queued (spec §6.8), for a statement whose
   * id the client does not know yet.
   *
   * @param sessionId the session
   * @throws SQLException on any error
   */
  public void cancelSession(String sessionId) throws SQLException {
    URI target = sessionUri(sessionId, "/cancel");
    sendCleanup(() -> request(target).POST(HttpRequest.BodyPublishers.noBody()));
  }

  /**
   * Tells the server the client is done with a statement (spec §6.8): its result is freed, a query
   * still running is cancelled, and a write runs to its end. One the server no longer has is
   * already done, and so is one in a session whose token no longer works.
   *
   * @param sessionId the session
   * @param statementId the statement
   * @throws SQLException on any other error
   */
  public void deleteStatement(String sessionId, String statementId) throws SQLException {
    try {
      sendCleanup(() -> request(sessionUri(sessionId, "/statements/" + statementId)).DELETE());
    } catch (SQLException e) {
      if (!nothingLeftToClose(e, "statement_not_found")) {
        throw e;
      }
    }
  }

  // ---- Bulk ingest (spec §8) ----

  /**
   * Uploads a file of Arrow rows, repeating the request as any that is safe to repeat.
   *
   * @param sessionId the session
   * @param target the query parameters; {@code null} values are left out
   * @param arrowStream a file holding an Arrow IPC stream
   * @param queryTag {@code Chargewire-Query-Tag} as it is sent, or {@code null}
   * @return how many rows the server wrote
   * @throws SQLException on any error
   */
  public long ingest(
      String sessionId, Map<String, String> target, Path arrowStream, String queryTag)
      throws SQLException {
    String idempotencyKey = UUID.randomUUID().toString();
    URI uri = sessionUri(sessionId, "/ingest" + query(target));
    // Opened per attempt; a file that vanished since is the caller's error, not the connection's.
    IOException[] unreadable = new IOException[1];
    try {
      return ingested(
          send(
              () -> {
                HttpRequest.BodyPublisher body;
                try {
                  body = HttpRequest.BodyPublishers.ofFile(arrowStream);
                } catch (IOException e) {
                  unreadable[0] = e;
                  throw new java.io.UncheckedIOException(e);
                }
                return ingestRequest(uri, idempotencyKey, queryTag).POST(body);
              },
              handlerBytes(),
              true,
              true));
    } catch (java.io.UncheckedIOException e) {
      if (e.getCause() != unreadable[0]) {
        throw e;
      }
      throw new SQLException("Cannot read the file " + arrowStream, "HY000", e.getCause());
    }
  }

  /**
   * Uploads a stream of Arrow rows, once: with the token the client holds, and not repeated for any
   * reason, since the stream can't be read again.
   *
   * @param sessionId the session
   * @param target the query parameters; {@code null} values are left out
   * @param arrowStream an Arrow IPC stream
   * @param queryTag {@code Chargewire-Query-Tag} as it is sent, or {@code null}
   * @return how many rows the server wrote
   * @throws SQLException on any error
   */
  public long ingest(
      String sessionId, Map<String, String> target, InputStream arrowStream, String queryTag)
      throws SQLException {
    URI uri = sessionUri(sessionId, "/ingest" + query(target));
    IOException[] unreadable = new IOException[1];
    InputStream watched = new WatchedStream(arrowStream, unreadable);
    try {
      return ingested(
          send(
              () ->
                  ingestRequest(uri, UUID.randomUUID().toString(), queryTag)
                      .POST(HttpRequest.BodyPublishers.ofInputStream(() -> watched)),
              handlerBytes(),
              false,
              true,
              ResumeLimit.NO_RETRY,
              false));
    } catch (SQLException e) {
      if (unreadable[0] == null) {
        throw e;
      }
      SQLException error =
          new SQLException(
              "Cannot read the Arrow stream: " + unreadable[0].getMessage(),
              "HY000",
              unreadable[0]);
      error.addSuppressed(e);
      throw error;
    }
  }

  /** Remembers why reading the caller's stream failed: the HTTP client reports only that it did. */
  private static final class WatchedStream extends java.io.FilterInputStream {
    private final IOException[] error;

    WatchedStream(InputStream in, IOException[] error) {
      super(in);
      this.error = error;
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } catch (IOException e) {
        error[0] = e;
        throw e;
      }
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      try {
        return super.read(buffer, offset, length);
      } catch (IOException e) {
        error[0] = e;
        throw e;
      }
    }
  }

  /** Without a timeout: Java's counts the upload as well, which takes as long as its rows do. */
  private HttpRequest.Builder ingestRequest(URI uri, String idempotencyKey, String queryTag) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(uri)
            .header("User-Agent", userAgent)
            .header("Content-Type", ARROW_STREAM)
            .header("Idempotency-Key", idempotencyKey);
    if (queryTag != null) {
      builder.header(dialect.header("Query-Tag"), queryTag);
    }
    return builder;
  }

  private long ingested(HttpResponse<byte[]> response) throws SQLException {
    JsonNode rows = json(response, "ingest").path("rows_ingested");
    if (!rows.isIntegralNumber()) {
      throw SqlErrors.protocolError("The server's ingest response has no rows_ingested");
    }
    return rows.asLong();
  }

  /** Query parameters with their {@code ?}; {@code null} values are left out. */
  private static String query(Map<String, String> parameters) {
    StringBuilder query = new StringBuilder();
    for (Map.Entry<String, String> parameter : parameters.entrySet()) {
      if (parameter.getValue() != null) {
        query
            .append(query.length() == 0 ? '?' : '&')
            .append(parameter.getKey())
            .append('=')
            .append(encode(parameter.getValue()));
      }
    }
    return query.toString();
  }

  // ---- Metadata (spec §10) ----

  /**
   * Fetches a metadata result (spec §10).
   *
   * @param sessionId the session
   * @param kind for example {@code tables}
   * @param parameters query parameters; {@code null} values are left out
   * @return the Arrow stream
   * @throws SQLException on any error
   */
  public ArrowResponse metadata(String sessionId, String kind, Map<String, String> parameters)
      throws SQLException {
    URI target = sessionUri(sessionId, "/metadata/" + kind + query(parameters));
    HttpResponse<InputStream> response =
        send(
            () -> request(target).header("Accept", ARROW_STREAM).GET(),
            HttpResponse.BodyHandlers.ofInputStream(),
            true,
            true);
    if (!isArrow(response)) {
      discard(response.body());
      throw SqlErrors.protocolError("The metadata response is not an Arrow stream");
    }
    return new ArrowResponse(response.body(), null);
  }

  /**
   * Reads the server-info document (spec §10).
   *
   * @param sessionId the session
   * @return the document
   * @throws SQLException on any error
   */
  public JsonNode serverInfo(String sessionId) throws SQLException {
    return json(
        send(
            () -> request(sessionUri(sessionId, "/metadata/server-info")).GET(),
            handlerBytes(),
            true,
            true),
        "server info");
  }

  @Override
  public void close() {
    if (http instanceof AutoCloseable) {
      try {
        ((AutoCloseable) http).close();
      } catch (Exception e) {
        // Nothing left to release.
      }
    }
  }

  // ---- HTTP plumbing ----

  /**
   * How long one request may keep repeating while the server answers {@code server_resuming}, on
   * top of {@link ConnectionConfig#resumeTimeout()} (spec §11.2): a request with a time limit of
   * its own (a connection probe, a statement with a query timeout) stops at that limit, a statement
   * stops once it is cancelled, and a request whose target cannot outlive a stop (a cancel, freeing
   * a result, ending a session) is not repeated at all.
   */
  static final class ResumeLimit {
    /** Repeats until {@code resumeTimeout}. */
    static final ResumeLimit UNLIMITED = new ResumeLimit(false, null, null, false);

    /** Never repeats: the first {@code server_resuming} is the answer. */
    static final ResumeLimit NO_RETRY = new ResumeLimit(true, null, null, false);

    final boolean noRetry;
    final Duration within;
    final BooleanSupplier cancelled;
    final boolean statement;

    private ResumeLimit(
        boolean noRetry, Duration within, BooleanSupplier cancelled, boolean statement) {
      this.noRetry = noRetry;
      this.within = within;
      this.cancelled = cancelled;
      this.statement = statement;
    }

    /** Repeats for at most {@code within}, counted from the request's start. */
    static ResumeLimit within(Duration within) {
      return new ResumeLimit(false, within, null, false);
    }

    /**
     * A statement's limit: its query timeout, if any, and its cancel.
     *
     * @param timeoutMillis the query timeout, or 0 for none
     * @param cancelled whether the statement was cancelled, or {@code null}
     */
    static ResumeLimit forStatement(long timeoutMillis, BooleanSupplier cancelled) {
      if (timeoutMillis <= 0 && cancelled == null) {
        return UNLIMITED;
      }
      return new ResumeLimit(
          false, timeoutMillis > 0 ? Duration.ofMillis(timeoutMillis) : null, cancelled, true);
    }

    /** The error once the request's own limit has passed. */
    SQLException expired(ChargewireProblem problem) {
      if (statement) {
        SQLTimeoutException error =
            new SQLTimeoutException(
                "The query timeout passed while the server was resuming: " + problem.message(),
                "HYT00",
                problem.status());
        error.initCause(new ChargewireProblemException(problem));
        return error;
      }
      return SqlErrors.toSqlException(
          problem,
          " (still resuming when the request's own time limit of "
              + within.toMillis()
              + " ms passed)");
    }

    void checkCancelled() throws SQLException {
      if (cancelled != null && cancelled.getAsBoolean()) {
        throw new SQLException(
            "The statement was cancelled while the server was resuming", "57014");
      }
    }

    /** Waits {@code pause}, in short steps when a cancel must end the wait early. */
    void pause(ResumeClock clock, Duration pause) throws InterruptedException {
      if (cancelled == null) {
        clock.sleep(pause);
        return;
      }
      clock.sleep(pause, cancelled, CANCEL_CHECK_INTERVAL);
    }
  }

  private <T> HttpResponse<T> send(
      Supplier<HttpRequest.Builder> builder,
      HttpResponse.BodyHandler<T> handler,
      boolean retryable,
      boolean authenticated)
      throws SQLException {
    return send(builder, handler, retryable, authenticated, ResumeLimit.UNLIMITED);
  }

  private <T> HttpResponse<T> send(
      Supplier<HttpRequest.Builder> builder,
      HttpResponse.BodyHandler<T> handler,
      boolean retryable,
      boolean authenticated,
      ResumeLimit limit)
      throws SQLException {
    return send(builder, handler, retryable, authenticated, limit, true);
  }

  /** Marks an error of a request an earlier attempt of which the server may have carried out. */
  private static final class MayHaveRun extends Exception {
    private static final long serialVersionUID = 1L;

    MayHaveRun(IOException broke) {
      super("An earlier attempt broke before its answer", broke);
    }
  }

  /**
   * Whether a request runs a statement or loads rows: what must not happen twice. (A commit is
   * never sent again.)
   */
  private static boolean changesData(HttpRequest request) {
    return request.headers().firstValue("Idempotency-Key").isPresent();
  }

  /**
   * Returns whether the request that failed because its session is gone may have run all the same:
   * an attempt before the one that was answered broke after it was sent.
   *
   * @param error a request's error
   * @return {@code true} if running it again could do its work twice
   */
  public static boolean mayHaveRun(SQLException error) {
    for (Throwable suppressed : error.getSuppressed()) {
      if (suppressed instanceof MayHaveRun) {
        return true;
      }
    }
    return false;
  }

  /**
   * Sends a close or a cancel: with the token the client holds, never signing in before it or after
   * an {@code invalid_token}, and not repeated while the server resumes. A sign-in to close
   * something would be indistinguishable from a new connection, and would start a stopped server
   * for nobody (spec §11.2).
   */
  private void sendCleanup(Supplier<HttpRequest.Builder> builder) throws SQLException {
    send(builder, handlerDiscard(), true, true, ResumeLimit.NO_RETRY, false);
  }

  /**
   * Whether a close's error means there is nothing left to close: the server no longer has the
   * target ({@code notFoundCode}) or its session, is resuming (nothing survives a stop), or refuses
   * the token (a session whose token no longer works is gone).
   */
  private static boolean nothingLeftToClose(SQLException e, String notFoundCode) {
    String code = ChargewireProblem.codeOf(e);
    return notFoundCode.equals(code)
        || "session_not_found".equals(code)
        || SERVER_RESUMING.equals(code)
        || "invalid_token".equals(code);
  }

  /**
   * Sends a request; {@code mayRenew} says whether it may sign in again for a token due for renewal
   * or refused with {@code invalid_token} (false for closes and cancels).
   */
  private <T> HttpResponse<T> send(
      Supplier<HttpRequest.Builder> builder,
      HttpResponse.BodyHandler<T> handler,
      boolean retryable,
      boolean authenticated,
      ResumeLimit limit,
      boolean mayRenew)
      throws SQLException {
    boolean renewed = false;
    // The break of an earlier attempt that the server may have received.
    IOException broke = null;
    // When the first server_resuming answer arrived, and so when the repeats stop.
    long resumeDeadline = 0;
    boolean resuming = false;
    // The request's own limit on the repeats, counted from now.
    ResumeClock limitClock = resumeClock;
    long limitDeadline = limit.within == null ? 0 : limitClock.nanoTime() + limit.within.toNanos();
    if (authenticated && signInPending) {
      if (!mayRenew) {
        throw new SQLException(
            "Not signed in yet: the connection has not done any work on the stopped server",
            "08003");
      }
      signInIfPending();
    }
    for (int attempt = 1; ; attempt++) {
      HttpRequest.Builder request = builder.get();
      if (authenticated) {
        request.header("Authorization", "Bearer " + (mayRenew ? currentToken() : heldToken()));
      }
      HttpResponse<T> response;
      try {
        response = http.send(request.build(), handler);
      } catch (HttpTimeoutException e) {
        throw connectionError(e);
      } catch (IOException e) {
        if (retryable
            && attempt < config.maxAttempts
            && !(e instanceof SSLException)
            && tlsAlert(e) == null) {
          if (!(e instanceof java.net.ConnectException)) {
            broke = e;
          }
          pause(attempt);
          continue;
        }
        throw connectionError(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException("Interrupted while waiting for the server", "HY008", e);
      }
      answered = true;
      int status = response.statusCode();
      if (status < 400) {
        return response;
      }
      ChargewireProblem problem = readProblem(response);
      if (broke != null
          && ("session_not_found".equals(problem.code()) || "session_ended".equals(problem.code()))
          && changesData(response.request())) {
        SQLException error = SqlErrors.toSqlException(problem);
        error.addSuppressed(new MayHaveRun(broke));
        throw error;
      }
      if (status == 401 && config.shareSignIn && "invalid_token".equals(problem.code())) {
        SharedSignIns.refused(config, heldToken());
      }
      if (status == 503 && SERVER_RESUMING.equals(problem.code())) {
        Duration resumeTimeout = config.resumeTimeout;
        if (resumeTimeout.isZero() || resumeTimeout.isNegative() || limit.noRetry) {
          throw SqlErrors.toSqlException(problem);
        }
        limit.checkCancelled();
        ResumeClock clock = resumeClock;
        long now = clock.nanoTime();
        if (!resuming) {
          resuming = true;
          resumeDeadline = now + resumeTimeout.toNanos();
        }
        long remaining = resumeDeadline - now;
        if (remaining <= 0) {
          throw SqlErrors.toSqlException(
              problem,
              " (still resuming after "
                  + resumeTimeout.toSeconds()
                  + " s of retries; resumeTimeout sets how long the driver waits)");
        }
        if (limit.within != null) {
          long ownRemaining = limitDeadline - now;
          if (ownRemaining <= 0) {
            throw limit.expired(problem);
          }
          remaining = Math.min(remaining, ownRemaining);
        }
        Duration pause = resumeRetryAfter(response);
        if (pause.toNanos() > remaining) {
          pause = Duration.ofNanos(remaining);
        }
        try {
          limit.pause(clock, pause);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new SQLException("Interrupted while waiting for the server to resume", "HY008", e);
        }
        limit.checkCancelled();
        // The server did not take the request: repeat it as it was, without spending an attempt.
        attempt--;
        continue;
      }
      if (status == 401
          && authenticated
          && mayRenew
          && !renewed
          && "invalid_token".equals(problem.code())
          && mayRenewAfter(problem.reason())
          && canRenewToken()) {
        renewToken();
        renewed = true;
        attempt--;
        continue;
      }
      throw SqlErrors.toSqlException(problem);
    }
  }

  /**
   * Returns how long to wait before repeating a request the server answered with {@code
   * server_resuming}: its {@code Retry-After} in seconds, 3 s when absent or not a number, at least
   * 1 s and at most 60 s.
   */
  static Duration resumeRetryAfter(HttpResponse<?> response) {
    String value = response.headers().firstValue("Retry-After").orElse(null);
    return resumeRetryAfter(value);
  }

  static Duration resumeRetryAfter(String retryAfter) {
    long seconds;
    try {
      seconds = retryAfter == null ? -1 : Long.parseLong(retryAfter.trim());
    } catch (NumberFormatException e) {
      seconds = -1;
    }
    if (seconds < 0) {
      return DEFAULT_RESUME_RETRY_AFTER;
    }
    long bounded =
        Math.max(
            MIN_RESUME_RETRY_AFTER.toSeconds(),
            Math.min(seconds, MAX_RESUME_RETRY_AFTER.toSeconds()));
    return Duration.ofSeconds(bounded);
  }

  private SQLException connectionError(IOException e) {
    String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    String alert = tlsAlert(e);
    if (alert != null) {
      // The server refused the client certificate at the handshake (spec §4.4): the refusal it
      // stands for, not a server the driver could not reach.
      SQLException refusal =
          SqlErrors.toSqlException(
              new ChargewireProblem(
                  0,
                  alert,
                  "certificate_revoked".equals(alert)
                      ? "Certificate revoked"
                      : "Certificate required",
                  "The server refused the TLS handshake with " + baseUri + ": " + message,
                  null,
                  null,
                  null));
      refusal.addSuppressed(e);
      return refusal;
    }
    if (e instanceof SSLException) {
      return TlsFailures.toSqlException((SSLException) e, baseUri, config);
    }
    return ConnectionFailures.toSqlException(e, baseUri, config, answered, timeoutProperty);
  }

  /**
   * Returns the problem code a TLS alert from the server stands for: {@code certificate_required}
   * or {@code certificate_revoked}, or {@code null} for any other failure.
   */
  static String tlsAlert(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
      String text = t instanceof SSLException ? t.getMessage() : null;
      if (text != null && text.contains("alert")) {
        if (text.contains("certificate_revoked")) {
          return "certificate_revoked";
        }
        if (text.contains("certificate_required")) {
          return "certificate_required";
        }
      }
    }
    return null;
  }

  private static void pause(int attempt) throws SQLException {
    try {
      Thread.sleep(100L * attempt);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SQLException("Interrupted while retrying a request", "HY008", e);
    }
  }

  private ChargewireProblem readProblem(HttpResponse<?> response) {
    byte[] body;
    Object raw = response.body();
    if (raw instanceof byte[]) {
      body = (byte[]) raw;
    } else if (raw instanceof InputStream) {
      try (InputStream in = (InputStream) raw) {
        body = in.readNBytes(MAX_ERROR_BODY);
      } catch (IOException e) {
        body = new byte[0];
      }
    } else {
      body = new byte[0];
    }
    String requestId = response.headers().firstValue(dialect.header("Request-Id")).orElse(null);
    String contentType = response.headers().firstValue("Content-Type").orElse("");
    if (contentType.toLowerCase(Locale.ROOT).contains("json") && body.length > 0) {
      try {
        JsonNode json = mapper.readTree(body);
        if (json.isObject()) {
          return Problems.parse(json, response.statusCode(), dialect.problemTypePrefix());
        }
      } catch (IOException e) {
        // Not JSON after all; report the raw response below.
      }
    }
    return Problems.fromResponse(
        response.statusCode(), new String(body, StandardCharsets.UTF_8), requestId);
  }

  private HttpRequest.Builder request(URI target) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(target).header("User-Agent", userAgent);
    Duration timeout = heldTimeout(requestTimeout);
    if (timeout != null) {
      builder.timeout(timeout);
    }
    return builder;
  }

  private HttpRequest.Builder postJson(URI target, byte[] body) {
    return request(target)
        .header("Content-Type", JSON)
        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
  }

  /** Asks for the connection's Arrow compression, on every request that can return Arrow. */
  private void acceptCompression(HttpRequest.Builder builder) {
    if (resultCompression != null) {
      builder.header(dialect.header("IPC-Compression"), resultCompression);
    }
  }

  private URI uri(String path) {
    return URI.create(baseUri + path);
  }

  private URI sessionUri(String sessionId, String path) {
    return URI.create(baseUri + "/v1/sessions/" + sessionId + path);
  }

  private static String trimSlash(String text) {
    return text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static boolean isArrow(HttpResponse<?> response) {
    return response
        .headers()
        .firstValue("Content-Type")
        .map(type -> type.toLowerCase(Locale.ROOT).startsWith(ARROW_STREAM))
        .orElse(false);
  }

  private static HttpResponse.BodyHandler<byte[]> handlerBytes() {
    return HttpResponse.BodyHandlers.ofByteArray();
  }

  /**
   * Discards a successful response's body but keeps an error's, so that the server's problem
   * document (its code, SQLSTATE and detail, {@code server_resuming} among them) is read.
   */
  private static HttpResponse.BodyHandler<byte[]> handlerDiscard() {
    return info ->
        info.statusCode() >= 400
            ? HttpResponse.BodySubscribers.ofByteArray()
            : HttpResponse.BodySubscribers.replacing(new byte[0]);
  }

  private byte[] bytes(JsonNode node) throws SQLException {
    try {
      return mapper.writeValueAsBytes(node);
    } catch (IOException e) {
      throw new SQLException("Cannot encode a request: " + e.getMessage(), "HY000", e);
    }
  }

  private JsonNode json(HttpResponse<byte[]> response, String what) throws SQLException {
    try {
      JsonNode node = mapper.readTree(response.body());
      if (node == null || !node.isObject()) {
        throw new IOException("not a JSON object");
      }
      return node;
    } catch (IOException e) {
      if ("discovery".equals(what)) {
        throw SqlErrors.protocolError(
            baseUri
                + " answered, but not as a Chargewire server does (its answer is not a JSON object); another"
                + " web server may be using that port. Check the host and port"
                + (config.useEncryption
                    ? "."
                    : "; if the server uses TLS, set useEncryption=true."),
            e);
      }
      throw SqlErrors.protocolError(
          "The server's " + what + " response is not valid JSON: " + e.getMessage(), e);
    }
  }

  private JsonNode readJson(HttpResponse<InputStream> response) throws SQLException {
    try (InputStream in = response.body()) {
      JsonNode node = mapper.readTree(in);
      if (node == null || !node.isObject()) {
        throw new IOException("not a JSON object");
      }
      return node;
    } catch (IOException e) {
      throw SqlErrors.protocolError(
          "The server's statement response is not valid JSON: " + e.getMessage(), e);
    }
  }

  private StatementDocument statementDocument(JsonNode json) throws SQLException {
    try {
      return StatementDocument.parse(json, dialect.problemTypePrefix());
    } catch (IllegalArgumentException e) {
      throw SqlErrors.protocolError(e.getMessage(), e);
    }
  }

  private static void discard(InputStream body) {
    try (InputStream in = body) {
      in.transferTo(java.io.OutputStream.nullOutputStream());
    } catch (IOException e) {
      // The body is being thrown away anyway.
    }
  }
}
