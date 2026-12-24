package com.gizmodata.chargewire.jdbc.client;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Everything a {@link ChargewireClient} needs to reach and sign in to a server, already validated.
 *
 * <p>Internal API: applications configure the driver with {@link
 * com.gizmodata.chargewire.jdbc.ChargewireProperty} keys instead.
 */
public final class ConnectionConfig {
  /** How the client proves who it is. */
  public enum Credential {
    /** {@code password} grant with a user name and password. */
    PASSWORD,
    /** A pre-issued access token, sent as is. */
    TOKEN,
    /** {@code token_exchange} grant with an identity-provider token. */
    SUBJECT_TOKEN,
    /** {@code client_certificate} grant: the mutual-TLS client certificate (spec §4.4). */
    CLIENT_CERTIFICATE,
    /** Browser sign-in with the server's identity provider (spec §4.3). */
    BROWSER,
    /** No credential: only unauthenticated endpoints work. */
    NONE
  }

  final URI baseUri;
  final Dialect fallback;
  final String user;
  final String password;
  final String token;
  final String subjectToken;
  final boolean clientCertificateGrant;
  final boolean browserSignIn;
  final String browserCommand;
  final Duration browserTimeout;
  final boolean useEncryption;
  final boolean disableCertificateVerification;
  final boolean useSystemTrustStore;
  final Path tlsRootCerts;
  final Path trustStore;
  final String trustStorePassword;
  final Path clientCertificate;
  final Path clientKey;
  final Duration connectTimeout;
  final Duration resumeTimeout;
  final String ipcCompression;
  final Boolean retainResults;
  final boolean async;
  final int pollWaitSeconds;
  final int resultPartitions;
  final boolean anyOrder;
  final int maxAttempts;
  final String tlsServerName;
  final boolean shareSignIn;
  final String signInKey;

  /**
   * Returns a host name without one final dot: {@code db.example.com.} (fully qualified) names the
   * same host as {@code db.example.com}, but Java's TLS stack refuses an SNI name with a trailing
   * dot ({@code IllegalArgumentException}), so the driver connects to the name without it, and the
   * URI, SNI and the certificate check all use that name. Node's fetch, Go's net/http and the
   * Chargewire C++ client (2.2.2) accept the dotted form.
   */
  static String withoutFinalDot(String host) {
    return host.length() > 1 && host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
  }

  private ConnectionConfig(Builder builder) {
    String scheme = builder.useEncryption ? "https" : "http";
    int port = builder.port > 0 ? builder.port : builder.useEncryption ? 443 : 80;
    String host =
        builder.host.contains(":") ? "[" + builder.host + "]" : withoutFinalDot(builder.host);
    String basePath =
        builder.basePath.endsWith("/")
            ? builder.basePath.substring(0, builder.basePath.length() - 1)
            : builder.basePath;
    this.baseUri = URI.create(scheme + "://" + host + ":" + port + basePath);
    this.fallback = builder.fallback;
    this.user = builder.user;
    this.password = builder.password;
    this.token = builder.token;
    this.subjectToken = builder.subjectToken;
    this.clientCertificateGrant = builder.clientCertificateGrant;
    this.browserSignIn = builder.browserSignIn;
    this.browserCommand = builder.browserCommand;
    this.browserTimeout = builder.browserTimeout;
    this.useEncryption = builder.useEncryption;
    this.disableCertificateVerification = builder.disableCertificateVerification;
    this.useSystemTrustStore = builder.useSystemTrustStore;
    this.tlsRootCerts = builder.tlsRootCerts;
    this.trustStore = builder.trustStore;
    this.trustStorePassword = builder.trustStorePassword;
    this.clientCertificate = builder.clientCertificate;
    this.clientKey = builder.clientKey;
    this.connectTimeout = builder.connectTimeout;
    this.resumeTimeout = builder.resumeTimeout;
    this.ipcCompression = builder.ipcCompression;
    this.retainResults = builder.retainResults;
    this.async = builder.async;
    this.pollWaitSeconds = builder.pollWaitSeconds;
    this.resultPartitions = builder.resultPartitions;
    this.anyOrder = builder.anyOrder;
    this.maxAttempts = builder.maxAttempts;
    this.tlsServerName = builder.tlsServerName;
    this.shareSignIn = builder.shareSignIn;
    this.signInKey = builder.signInKey;
  }

  /**
   * Returns the user name, if the connection signs in with a password.
   *
   * @return the user name, or {@code null}
   */
  public String user() {
    return user;
  }

  /**
   * Returns which credential the connection uses: the browser or the client certificate when the
   * configuration asks for that sign-in; otherwise a token wins over a subject token, which wins
   * over a user name and password.
   *
   * @return the credential kind
   */
  public Credential credential() {
    if (browserSignIn) {
      return Credential.BROWSER;
    }
    if (clientCertificateGrant) {
      return Credential.CLIENT_CERTIFICATE;
    }
    if (token != null) {
      return Credential.TOKEN;
    }
    if (subjectToken != null) {
      return Credential.SUBJECT_TOKEN;
    }
    if (user != null) {
      return Credential.PASSWORD;
    }
    return Credential.NONE;
  }

  /**
   * Returns how long a request the server answers with {@code server_resuming} is repeated.
   *
   * @return the resume deadline; {@link Duration#ZERO} repeats nothing
   */
  public Duration resumeTimeout() {
    return resumeTimeout;
  }

  /**
   * Returns whether statements are submitted asynchronously and polled.
   *
   * @return {@code true} for the submit, poll and fetch path
   */
  public boolean async() {
    return async;
  }

  /**
   * Returns the {@code Chargewire-Retain-Result} preference.
   *
   * @return {@code true} or {@code false} to ask, {@code null} to let the server decide
   */
  public Boolean retainResults() {
    return retainResults;
  }

  /**
   * Returns how many partitions of a result to read at once (spec §6.10).
   *
   * @return 1 (results in one partition) to 256
   */
  public int resultPartitions() {
    return resultPartitions;
  }

  /**
   * Returns whether results may come back in any order when they are split into partitions.
   *
   * @return {@code true} for {@code resultOrder=any}
   */
  public boolean anyOrder() {
    return anyOrder;
  }

  /** Builds a {@link ConnectionConfig}. */
  public static final class Builder {
    private String host;
    private int port = -1;
    private String basePath = Dialect.CURRENT.root();
    private Dialect fallback;
    private String user;
    private String password;
    private String token;
    private String subjectToken;
    private boolean clientCertificateGrant;
    private boolean browserSignIn;
    private String browserCommand;
    private Duration browserTimeout = Duration.ofSeconds(300);
    private boolean useEncryption = true;
    private boolean disableCertificateVerification;
    private boolean useSystemTrustStore = true;
    private Path tlsRootCerts;
    private Path trustStore;
    private String trustStorePassword;
    private Path clientCertificate;
    private Path clientKey;
    private Duration connectTimeout = Duration.ofSeconds(30);
    private Duration resumeTimeout = Duration.ofSeconds(600);
    private String ipcCompression = IpcCompression.NONE;
    private Boolean retainResults;
    private boolean async;
    private int pollWaitSeconds = 10;
    private int resultPartitions = 32;
    private boolean anyOrder;
    private int maxAttempts = 4;
    private String tlsServerName;
    private boolean shareSignIn;
    private String signInKey;

    /**
     * Sets the host and port.
     *
     * @param host host name or IP address (IPv6 without brackets)
     * @param port port, or a negative number for the scheme's default
     * @return this builder
     */
    public Builder address(String host, int port) {
      this.host = host;
      this.port = port;
      return this;
    }

    /**
     * Sets where the protocol is mounted.
     *
     * @param basePath a path starting with {@code /}
     * @return this builder
     */
    public Builder basePath(String basePath) {
      this.basePath = basePath.startsWith("/") ? basePath : "/" + basePath;
      return this;
    }

    /**
     * Sets the dialect to try, at its own root on the same host and port, when discovery at the
     * base path answers 404; {@code null} (the default) for none.
     *
     * @param fallback the earlier dialect, or {@code null}
     * @return this builder
     */
    public Builder fallback(Dialect fallback) {
      this.fallback = fallback;
      return this;
    }

    /**
     * Sets the credentials; any of them may be {@code null}.
     *
     * @param user user name for the password grant
     * @param password password for the password grant
     * @param token an access token to send as is
     * @param subjectToken an identity-provider token to exchange
     * @return this builder
     */
    public Builder credentials(String user, String password, String token, String subjectToken) {
      this.user = user;
      this.password = password;
      this.token = token;
      this.subjectToken = subjectToken;
      return this;
    }

    /**
     * Signs in with the {@code client_certificate} grant (spec §4.4) instead of the credentials.
     *
     * @param clientCertificateGrant {@code true} to sign in with the TLS client certificate
     * @return this builder
     */
    public Builder clientCertificateGrant(boolean clientCertificateGrant) {
      this.clientCertificateGrant = clientCertificateGrant;
      return this;
    }

    /**
     * Signs in through the browser with the server's identity provider (spec §4.3) instead of the
     * credentials.
     *
     * @param command the command that opens the sign-in page (the URL is its last argument), {@code
     *     none} to print the URL, or {@code null} for the system's browser
     * @param timeout how long to wait for the person to sign in
     * @return this builder
     */
    public Builder browserSignIn(String command, Duration timeout) {
      this.browserSignIn = true;
      this.browserCommand = command;
      this.browserTimeout = timeout;
      return this;
    }

    /**
     * Sets the TLS options.
     *
     * @param useEncryption {@code false} for plain HTTP
     * @param disableCertificateVerification accept any certificate and host name
     * @param useSystemTrustStore trust the JDK's and the operating system's CAs
     * @param tlsRootCerts PEM file of extra CAs, or {@code null}
     * @param trustStore trust store file of extra CAs, or {@code null}
     * @param trustStorePassword the trust store's password, or {@code null}
     * @param clientCertificate PEM client certificate for mutual TLS, or {@code null}
     * @param clientKey PEM private key for mutual TLS, or {@code null}
     * @return this builder
     */
    public Builder tls(
        boolean useEncryption,
        boolean disableCertificateVerification,
        boolean useSystemTrustStore,
        Path tlsRootCerts,
        Path trustStore,
        String trustStorePassword,
        Path clientCertificate,
        Path clientKey) {
      this.useEncryption = useEncryption;
      this.disableCertificateVerification = disableCertificateVerification;
      this.useSystemTrustStore = useSystemTrustStore;
      this.tlsRootCerts = tlsRootCerts;
      this.trustStore = trustStore;
      this.trustStorePassword = trustStorePassword;
      this.clientCertificate = clientCertificate;
      this.clientKey = clientKey;
      return this;
    }

    /**
     * Sets the connect timeout.
     *
     * @param connectTimeout how long to wait for TCP and TLS, and for answers while connecting;
     *     {@code null} waits forever
     * @return this builder
     */
    public Builder connectTimeout(Duration connectTimeout) {
      this.connectTimeout = connectTimeout;
      return this;
    }

    /**
     * Sets how long to keep repeating a request the server answers with {@code server_resuming}
     * (the server is starting again after a stop): each repeat waits the answer's {@code
     * Retry-After}.
     *
     * @param resumeTimeout the deadline, counted from the first such answer; {@link Duration#ZERO}
     *     (or {@code null}) reports the first one at once
     * @return this builder
     */
    public Builder resumeTimeout(Duration resumeTimeout) {
      this.resumeTimeout = resumeTimeout == null ? Duration.ZERO : resumeTimeout;
      return this;
    }

    /**
     * Sets how statements run and results travel.
     *
     * @param ipcCompression the Arrow compression to ask results in: one of {@link
     *     IpcCompression#SETTINGS}
     * @param retainResults the {@code Chargewire-Retain-Result} preference, or {@code null}
     * @param async submit, poll and fetch instead of streaming in one request
     * @param pollWaitSeconds seconds each status long-poll may wait
     * @return this builder
     */
    public Builder execution(
        String ipcCompression, Boolean retainResults, boolean async, int pollWaitSeconds) {
      this.ipcCompression = ipcCompression;
      this.retainResults = retainResults;
      this.async = async;
      this.pollWaitSeconds = pollWaitSeconds;
      return this;
    }

    /**
     * Sets how results are read (spec §6.10).
     *
     * @param resultPartitions the most partitions of a result to read at once; 1 for none
     * @param anyOrder the rows of a split result may come back in any order
     * @return this builder
     */
    public Builder partitions(int resultPartitions, boolean anyOrder) {
      this.resultPartitions = resultPartitions;
      this.anyOrder = anyOrder;
      return this;
    }

    /**
     * Sets how many times a request that is safe to repeat is sent when the connection breaks.
     *
     * @param maxAttempts the number, the first time included; 1 repeats nothing
     * @return this builder
     */
    public Builder maxAttempts(int maxAttempts) {
      this.maxAttempts = maxAttempts;
      return this;
    }

    /**
     * Sets the name the server's certificate must be for, also sent as SNI.
     *
     * @param tlsServerName a host name or IP address, or {@code null} for the URL's host
     * @return this builder
     */
    public Builder tlsServerName(String tlsServerName) {
      this.tlsServerName = tlsServerName;
      return this;
    }

    /**
     * Shares the browser sign-in with this process's other connections to the server.
     *
     * @param key only connections with the same key share one; {@code null} is a key too
     * @return this builder
     */
    public Builder shareSignIn(String key) {
      this.shareSignIn = true;
      this.signInKey = key;
      return this;
    }

    /**
     * Builds the configuration.
     *
     * @return the configuration
     */
    public ConnectionConfig build() {
      if (host == null || host.isEmpty()) {
        throw new IllegalStateException("host is required");
      }
      return new ConnectionConfig(this);
    }
  }
}
