<p align="center">
  <a href="https://github.com/gizmodata/chargewire">
    <img src="docs/assets/chargewire-jdbc-banner.svg" alt="Chargewire JDBC: one jar, Java 17+, no gRPC. By GizmoData." width="100%">
  </a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/JDBC-4.2-red.svg?logo=openjdk" alt="JDBC 4.2">
  <img src="https://img.shields.io/badge/Java-17%2B-orange.svg?logo=openjdk" alt="Java 17+">
  <a href="https://github.com/gizmodata/chargewire"><img src="https://img.shields.io/badge/protocol-Chargewire-31a8db.svg" alt="Chargewire protocol"></a>
  <img src="https://img.shields.io/badge/JVM%20flags-none%20needed-brightgreen.svg" alt="No JVM flags needed">
  <img src="https://img.shields.io/badge/gRPC-not%20needed-lightgrey.svg" alt="No gRPC">
  <a href="https://github.com/gizmodata/hardcharger"><img src="https://img.shields.io/badge/tested%20with-Hardcharger-f15a24.svg" alt="Tested with Hardcharger"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-brightgreen.svg" alt="Apache 2.0 license"></a>
  <a href="https://gizmodata.com"><img src="https://img.shields.io/badge/by-GizmoData-f15a24.svg" alt="GizmoData"></a>
</p>

<h3 align="center">Chargewire for Java applications and JDBC tools: drop in one jar.</h3>

---

## ☕ What is it?

A JDBC driver for the [Chargewire protocol](https://github.com/gizmodata/chargewire): SQL over
plain HTTP, with results and parameters as Apache Arrow IPC streams. It is generic: it talks to
any server that implements the Chargewire spec, and is tested against the reference server,
`chargewire-duckdb`, and [Hardcharger](https://github.com/gizmodata/hardcharger).

**Driver version: 2.5.2**, for Chargewire protocol 1 (Chargewire specification 2.5.0). It works with
servers on either side of the protocol's rename.

- JDBC 4.2 driver, registered with `DriverManager` and `ServiceLoader`
- One standalone jar, every dependency relocated inside it
- Java 17 or later, with **no `--add-opens` or other JVM options**
- Results stream batch by batch; nothing loads a whole result into memory
- Long queries survive real networks: an asynchronous mode for proxies with short timeouts, and
  dropped downloads of retained results resume from the next batch
- TLS by default, with PEM or trust-store roots, mutual TLS, and an explicit development-only
  switch to skip verification

## 📦 Install

Maven:

```xml
<dependency>
  <groupId>com.gizmodata</groupId>
  <artifactId>chargewire-jdbc</artifactId>
  <version>2.5.2</version>
</dependency>
```

Gradle:

```groovy
implementation 'com.gizmodata:chargewire-jdbc:2.5.2'
```

The artifact is the standalone jar, with Arrow, Jackson and the rest relocated inside it, so it
brings no dependencies and can't clash with an application's own. For a tool's class path, download
`chargewire-jdbc.jar` from the [latest release](https://github.com/gizmodata/chargewire-jdbc/releases/latest).

## 🛠️ Build

```bash
mvn package            # unit tests, then target/chargewire-jdbc.jar
mvn verify             # also the integration tests (needs a server binary; see Testing)
```

`target/chargewire-jdbc.jar` is the driver: put it on the class path, nothing else.

## 🚀 Connect

```
jdbc:chargewire://host[:port][/catalog][?key=value&...]
```

The port defaults to 443 (TLS) or 80 (`useEncryption=false`): Chargewire is HTTP and works through
ordinary reverse proxies. A fully qualified host name with a final dot (`db.example.com.`) is
connected to without it, since Java's TLS stack refuses one in SNI. Options can also follow semicolons (`jdbc:chargewire://host:31337;user=joe`)
or come in the `Properties`; keys are case-insensitive, and a value in the URL wins. Percent-encode
`&`, `;`, `#` and `%` in URL values. URLs written for 1.0.0, before the protocol was renamed
Chargewire, keep working unchanged.

Servers from before the rename work too: at the default `basePath`, the driver notices one at
discovery and speaks its spelling for the whole connection. A custom `basePath` never falls back.

```java
Properties properties = new Properties();
properties.setProperty("user", "joe");
properties.setProperty("password", "s3:cret");
try (Connection connection =
        DriverManager.getConnection("jdbc:chargewire://db.example.com:31337/lake", properties);
    PreparedStatement statement =
        connection.prepareStatement("SELECT region, sum(amount) FROM sales WHERE year = ? GROUP BY region");
) {
  statement.setInt(1, 2026);
  try (ResultSet rows = statement.executeQuery()) {
    while (rows.next()) {
      System.out.println(rows.getString(1) + " " + rows.getBigDecimal(2));
    }
  }
}
```

For a local server without TLS, add `useEncryption=false`.

### Properties

| Property | Default | Meaning |
|---|---|---|
| `user`, `password` | | Sign in with the `password` grant. Any character is allowed in the password. |
| `token` | | A Chargewire access token to send as is (no sign-in; not renewable) |
| `subjectToken` | | An identity-provider token for the `token_exchange` grant |
| `authType` | `password` | `client_certificate` (alias `mtls`): sign in with the mutual-TLS client certificate (`clientCertificate`, `clientKey`) and no password, on servers with the `mtls_identity` capability (spec §4.4). The server binds the token to the certificate; the driver renews it with the certificate. Refused with SQLSTATE 28000 without a certificate, without TLS, or beside `user`, `password`, `token` or `subjectToken`. `oauth_browser` (alias `external`): browser sign-in (spec §4.3), see [Browser sign-in](#-browser-sign-in) |
| `oauthBrowser` | the desktop's | With `authType=oauth_browser`: the command that opens the sign-in page, given its URL as the last argument (split on spaces, no shell); `none` prints the URL to standard error. Default: `java.awt.Desktop`, else `open`/`xdg-open`/`rundll32`, else the URL is printed |
| `oauthTimeout` | `300` | With `authType=oauth_browser`: seconds to wait for the person to sign in |
| `shareSignIn` | `false` | With `authType=oauth_browser`: one browser sign-in for all of this process's connections to the server, see [Browser sign-in](#-browser-sign-in) |
| `signInKey` | | With `shareSignIn=true`: only connections with the same key share a sign-in |
| `catalog`, `schema` | server's | The session's initial catalog (also the URL path) and schema |
| `useEncryption` | `true` | `false` for plain HTTP (loopback and test servers) |
| `tlsRootCerts` | | PEM file of extra CA certificates to trust |
| `trustStore`, `trustStorePassword` | | JKS or PKCS#12 trust store of extra CAs |
| `useSystemTrustStore` | `true` | Trust the JDK's CAs and, where the JDK can read them, the macOS keychain's or Windows' |
| `clientCertificate`, `clientKey` | | PEM certificate and key (PKCS#8, PKCS#1 RSA or SEC1 EC, unencrypted) for mutual TLS |
| `disableCertificateVerification` | `false` | Accept any certificate and host name. **Development only.** |
| `tlsServerName` | the URL's host | The host name or IP address the server's certificate must be for, when you connect through a tunnel, a port forward or an address. A host name is also sent as SNI. It replaces the URL's host in the check: a certificate for the URL's host alone is refused. It holds for every connection the driver opens, partitions on other servers included |
| `sessionId` | | Work in an existing session instead of opening one, see [Sessions](#-sessions) |
| `closeSessionOnRelease` | `true`; `false` with `sessionId` | Whether closing the connection ends its session on the server |
| `sessionReconnect` | `true` | `false`: when the server loses the session, close the connection instead of opening a new session |
| `queryTag` | | A JSON object sent with every statement, which the server may record, see [Query tags](#-query-tags) |
| `basePath` | `/chargewire` | Where the server mounts the protocol |
| `connectTimeout` | `30000` | Milliseconds to connect, and to wait for discovery's answer while connecting (other requests wait at least 30 s; see [A server that is resuming](#-a-server-that-is-resuming)); `0` waits forever |
| `networkTimeout` | `0` | Milliseconds to wait for each response's headers, at least 30 s but for discovery (also `Connection.setNetworkTimeout`, whose value `getNetworkTimeout` returns unchanged) |
| `maxAttempts` | `4` | How many times a request that is safe to repeat is sent when the connection breaks before its answer, the first included (1 to 100; 1: never repeated) |
| `resumeTimeout` | `600` | Seconds to keep repeating a request while the server answers `server_resuming` (a stopped server starting again); `0` reports the first such answer at once |
| `async` | `false` | Submit with `respond-async`, long-poll, then fetch: no request stays open for a whole query |
| `pollWait` | `10` | Seconds each status long-poll may wait on the server |
| `retainResults` | server's | `true` asks the server to keep results, so a dropped download resumes; `false` asks it not to |
| `ipcCompression` | `auto` | Arrow compression to ask results in: `auto`, `lz4_frame`, `zstd` or `none` (see below) |
| `resultBufferSize` | `134217728` | Bytes an unread result may buffer when another statement needs its session (see below) |
| `resultPartitions` | `32` | Read up to this many partitions of a result at once, each over its own connection (1 to 256; 1: one stream; see below) |
| `resultOrder` | `preserve` | `any` lets a result read in partitions come back in any row order, which can be faster |
| `arrowLosslessConversion` | `true` | On a DuckDB server (Hardcharger, chargewire-duckdb), ask each session for exact Arrow types, so UUID, TIME WITH TIME ZONE, BIT and the whole range of HUGEINT arrive as themselves; `false` leaves the session as the server opens it (see [DuckDB types](#duckdb-types)) |

`ChargewireDataSource` takes the same URL and properties.

**A key the driver does not know is never ignored silently**, so a misspelled setting (a TLS one
above all) can't quietly not apply:

- In the URL, any unknown key fails the connection (`SQLNonTransientConnectionException`, SQLSTATE
  `08001`), naming the key and the property it resembles: `Unknown connection property
  'tlsRootCert' in the URL: did you mean 'tlsRootCerts'?`.
- In the `Properties`, a key fails the connection the same way when it resembles one of the
  driver's (other separators or case as in `tls_root_certs`, one or two letters off, a shortened
  or lengthened form such as `clientCert` or `connectTimeoutMs`), or when it names TLS or signing
  in in another driver's words (`sslmode`, `useSSL`, `trustServerCertificate`, `authMechanism`):
  such a key was written to protect the connection, and this driver has its own properties for
  that.
- Any other unknown key in the `Properties` is left alone, because frameworks put keys of their
  own there (Spark passes its read options such as `dbtable` and `fetchsize`, Hibernate its
  `hibernate.connection.*` settings). The connection reports each as a warning
  (`Connection.getWarnings()`, SQLSTATE `01S00`).

**No message shows a password or a token**, or any part of one. Messages name keys, never
values (`Invalid value for connectTimeout: expected a number`). A URL in a message, and the one
`DatabaseMetaData.getURL()` returns, shows `***` for passwords, tokens and the value of every
unknown key, and after the first of those only the driver's own options
(`…?password=***&useEncryption=false&***`): a password with an unencoded `&`, `;` or `#` in it
continues there, so anything else is `***` whole and an unknown key there is reported without its
name. Percent-encode a password in a URL (`%26` for `&`, `%3B` for `;`, `%23` for `#`, `%25` for
`%`, `%20` for a space), or give it in the `Properties`, where it needs no encoding.
Credentials before the host (`jdbc:chargewire://user:password@host/…`) are refused, with a message
that says where they go: the driver does not read them from there, and a URL that looks as if it
signs in as one user must not sign in as another.

## 🧠 How statements run

- **Streamed (the default).** One `POST` runs the statement and streams its result; statements
  without rows answer with a document carrying the update count. `setQueryTimeout` becomes
  `Chargewire-Statement-Timeout`, and `cancel()` posts the statement's cancel request. A `cancel()`
  that arrives before the server has answered the submission (so the statement has no id yet)
  cancels what the session is running instead; on a connection shared between threads, that
  includes the other threads' statements.
- **Closing a result early.** Closing a `ResultSet` before its end tells the server the client is
  done with it: a query stops, but a write (`INSERT ... RETURNING`) still runs to its end.
- **Asynchronous (`async=true`).** The driver submits, long-polls the status, and then fetches the
  result, which the server retains. Use it when a proxy between you and the server cuts long
  requests.
- **Resumption.** If a download breaks off and the server retained the result, the driver fetches
  it again from the next unread batch. A result that was not retained cannot be resumed; set
  `retainResults=true` to have the server keep results (at the cost of its memory).
- **Partitioned results** (by default). With `resultPartitions` above 1 (32 unless set), on a server with the
  `result_partitions` capability, the driver asks the server to split large results
  (`Chargewire-Result-Partitions`, spec §6.10) and reads every partition at once, each over its own HTTP
  connection on its own thread, a few batches ahead, into one `ResultSet`. With the default
  `resultOrder=preserve` it takes the batches back round robin in partition order, so an
  `ORDER BY` keeps its order; with `resultOrder=any` it takes whichever partition has a batch
  ready. The server decides how many partitions a result gets and keeps small results (fewer
  than two batches) in one; a server without the capability never sees the request. If
  any partition breaks off, the whole result fails with the statement's error (a retained
  partition resumes from its next batch first); closing the result or `cancel()` stops every
  partition. Per statement: `statement.unwrap(ChargewireStatement.class).setResultPartitions(4)` and
  `setResultOrder("any")`. A split result that does not say how it is split (no
  `Chargewire-Result-Order` header, no `partition_order`) is refused as a protocol error. On a server
  with the `result_locations` capability, submissions also accept partitions held by other
  servers (`Chargewire-Result-Locations: remote`): the driver reads each where its `location` says (on
  the streamed path, from the statement document), with the same token and TLS settings,
  concurrently with the others. Without the capability every partition is read from the
  connection's server.
- **Compression.** Results can come with Arrow's own buffer compression (spec §8.2), in each
  partition's stream. `ipcCompression=auto` (the default) times the discovery request when the
  connection opens: under 10 ms (a LAN or the same host) it asks for `lz4_frame`, which is cheap to
  decode; from 10 ms on (a WAN) it asks for `zstd`, which compresses more. `lz4_frame` and `zstd`
  ask for that codec whatever the link; `none` asks for none. A codec the server does not list
  (`ipc_compression_lz4_frame`, `ipc_compression_zstd`) is never asked for, so `auto` against a
  server with only `zstd` gets uncompressed results on a near link. The driver decodes LZ4 itself
  (about 2.7 GB/s of TPC-H `lineitem` per thread on an Apple M5 Max, against about 2 GB/s for
  `zstd`), including the linked blocks Arrow C++ writes; it never compresses what it uploads.
- **Several open results on one connection.** A server may hold other work on a session until a
  streaming result has been read (chargewire-duckdb does). So before the driver sends another statement,
  a metadata call or an option change on a session with an unread streaming result, it reads the
  rest of that result into memory, up to `resultBufferSize`. A larger result is dropped instead,
  and reading past the buffered part raises an error that says so. Read results before running the
  next statement, or use `retainResults=true`, to avoid both.
- **Prepared statements** are prepared on the server. Parameters travel as an Arrow stream in the
  server's parameter types, so decimals, timestamps and binaries are exact; where the server does
  not know a parameter's type, the Java value decides it. `executeBatch()` sends the whole batch as
  one request, one row per execution; the server reports one total, so each entry of a batch of
  several is `SUCCESS_NO_INFO`.

  A parameter is the value it had when its setter was called: a `Timestamp`, `Date`, `Calendar`,
  array or `List` is copied then, so one object can be set to each row's value in turn, and
  changing or freeing it afterwards changes nothing that was set.

  **A batch stores what its rows store one by one.** An Arrow column has one type, so where the
  type that is sent follows the value, a batch is sent as one request per run of consecutive rows
  of the same form, in order, and never re-types a row to fit its neighbours. That is the case for
  a VARIANT, for a parameter the server gives no type (an argument of a function that takes any
  type), for an ENUM and a fixed-size ARRAY, and for a `TIMESTAMP WITH TIME ZONE` or a time of day
  whose rows mix points in time, values without a zone and text. For a VARIANT an `Integer` and a
  `Long` are two types (INT32, INT64), and so are two `BigDecimal`s of different digits: a batch
  that alternates them is as many requests as it has rows. Every other parameter is sent in the
  type the server declares, whatever the rows hold, and its batch is one request. When a request
  of a batch fails, the batch stops there: the requests before it stay applied unless autocommit
  is off and the transaction is rolled back, and `BatchUpdateException.getUpdateCounts()` has the
  counts of their entries (the server runs a request's rows one after another, so rows of the
  failing request before the one that failed may be applied too, as in a batch of one request).
- **Lost sessions.** If the server no longer has the session (idle eviction, restart), the driver
  opens a new one, replays catalog, schema and autocommit, re-prepares prepared statements, and
  reports the loss of temporary state as a warning on the connection. A transaction's work is
  rolled back with its session, so the statement that found the session gone runs again in the new
  one only when the driver knows no transaction was open: with autocommit off, when no statement
  ran since the last commit or rollback; with autocommit on, when the session document, read after
  the last statement, said so (a SQL `BEGIN` shows only there). `isValid()`, `getCatalog()`,
  `getSchema()` and `connection.unwrap(ChargewireConnection.class).getTransactionState()` (`NONE`,
  `OPEN`, `ABORTED`, or `UNKNOWN`) read it. Servers up to Chargewire 2.2.0 can still say `none` for
  a moment after a `BEGIN`, so after a statement whose text may open a transaction (`BEGIN`,
  `START`, `EXECUTE`, anything naming autocommit) a `none` doesn't count (it reads as `UNKNOWN`)
  until one whose text may end it (`COMMIT`, `ROLLBACK`, `END`, `ABORT`). Nor does it run again
  after the old session ran `SET`, `RESET` or `PRAGMA` (the new session doesn't have those
  settings), or `USE` before the driver read the session back after a later statement (only that
  read is sure to show the new catalog and schema, which the new session then opens with). Otherwise the statement fails with SQLSTATE `08007`
  without running, so it can never commit on its own, and the next statement runs in the new
  session. A connection pool that checks connections with `isValid()` gets `false` for such a
  connection and replaces it; `isValid()` itself never opens a session (see
  [A server that is resuming](#-a-server-that-is-resuming)).
- **Ended sessions.** A session the server ended because its transaction sat idle too long
  (`session_ended`, reason `idle_in_transaction`; Hardcharger's
  `--idle-in-transaction-session-timeout`) had its transaction rolled back: the driver opens a new
  session, and the statement fails with SQLSTATE `40000` (`SQLTransactionRollbackException`, the
  reason in the message) without running; run the transaction again. A session ended because its
  token expired is reopened after signing in again, under the rule above. One ended for any other
  reason (`killed`, `token_revoked`, `credentials_changed`, `principal_dropped`, or a reason this
  driver does not know) closes the connection with SQLSTATE `08003` and the reason in the message.
- **Nested schemas.** On a server whose engine nests schemas (DuckDB 2.0's `CREATE SCHEMA
  sales.payroll`, Hardcharger 2.7.0 and later), `DatabaseMetaData` names a nested schema by its
  path, `sales.payroll`, and takes that path as a schema argument; a part containing a dot or a
  double quote is quoted (`"sales.payroll"` is a top-level schema of that name).

Every request that creates a statement carries an `Idempotency-Key`, so retrying one whose response
was lost cannot run it twice. If the session is gone as well when it is retried (the server
restarted just then), nobody can tell whether the statement ran: the driver does not run it again,
and fails with a `SQLNonTransientConnectionException`, SQLSTATE `08007`, that says so. A token the server refuses (`invalid_token`) is renewed once with the
connection's credential, unless the server says it was revoked or its credentials changed or were
dropped (`token_revoked`, `credentials_changed`, `principal_dropped`): signing in again would not
help, so that error reaches the application with its reason.

## 📥 Bulk ingest

`bulkIngest` loads an Arrow IPC stream into a table in one request, on servers with the `ingest`
capability. It is far faster than a batch of `INSERT`s: 200,000 rows of an integer and a text took
12 ms, and 19 s with `executeBatch()`, against Hardcharger 2.15.2 on the same machine.

```java
long rows = connection.unwrap(ChargewireConnection.class)
    .bulkIngest("orders")
    .mode(BulkIngest.Mode.APPEND)
    .load(Path.of("orders.arrows"));
```

- The input is the Arrow *streaming* format, as any Arrow library writes it, not the file format
  with a footer. The driver's own Arrow classes are relocated inside its jar, so your application
  can use any Arrow version.
- `mode` is `CREATE` (fails if the table exists), `APPEND` (fails if it doesn't), `REPLACE` or
  `CREATE_APPEND` (the default). `catalog`, `schema` and `temporary(true)` say where the table is.
- The server writes all of the rows or none, in the connection's transaction when one is open.
- `load(Path)` sends the file again when the connection breaks, the token expired or the server is
  starting again, and never loads its rows twice: if the session is gone too, so that the server
  can't tell whether they were written, it fails with SQLSTATE `08007`. `load(InputStream)` can read its stream only once,
  so it checks the session first and then sends it once; repeating a failed one is up to you.
- `networkTimeout` does not apply to an ingest, since it would count the upload. Interrupt the
  thread to give up on one.

## 🧷 Sessions

A connection opens a session on the server and ends it when it closes. To hand a session, with its
open transaction, temporary tables and settings, to another connection or process:

```java
String sessionId;
String token;
try (ChargewireConnection first =
    DriverManager.getConnection(url, properties).unwrap(ChargewireConnection.class)) {
  first.setCloseSessionOnRelease(false);
  sessionId = first.getSessionId();
  token = first.getAccessToken();
}
Properties attach = new Properties();
attach.setProperty("sessionId", sessionId);
attach.setProperty("token", token);
Connection second = DriverManager.getConnection(url, attach);
```

- Only the session's owner can attach to it, so sign in as the same user, or pass the token on as
  above. **The token is a secret**: whoever has it acts as that user until it expires. Don't log it.
- Attaching changes nothing in the session: `catalog` and `schema` beside `sessionId` are refused,
  and so is `readOnly=true` when the session is not read-only already.
- Closing an attached connection leaves the session (`closeSessionOnRelease=true` ends it). A
  session nobody uses idles out on the server.
- The driver never replaces a session it attached to. When the server no longer has it, the
  connection closes with SQLSTATE `08003`; `sessionReconnect=false` gives the same behaviour to a
  session the connection opened itself.

A driver built over this one can set up every session, replacements included, before anything else
runs there: `new ChargewireDriver().connect(url, properties, session -> session.execute("SET ..."))`
(`SessionSetup`).

## 🏷️ Query tags

A query tag is a JSON object that goes with every statement and bulk ingest
(`Chargewire-Query-Tag`, spec §2.5), so that a server that records it can say which job a query
came from. Set it for a connection (the `queryTag` property or `setQueryTag`), or for one statement:

```java
connection.unwrap(ChargewireConnection.class).setQueryTag("{\"job\": \"nightly\"}");
statement.unwrap(ChargewireStatement.class).setQueryTag("{\"job\": \"nightly\", \"step\": 2}");
```

A statement takes its connection's tag when it is created. A tag is at most 4,096 bytes as sent
(without white space, characters outside ASCII escaped); anything but a JSON object is refused
before it is sent.

## ⏳ A server that is resuming

A server that was stopped and is starting again (a GizmoData Cloud cluster with auto-resume, for
one) answers `server_resuming` (HTTP 503, with `Retry-After` in seconds) to any request but
discovery, and may hold the login for up to 25 s before answering. The driver waits the
`Retry-After` (3 s when it is missing, at least 1 s, never more than 60 s) and sends the same request again, the
login included, until the server answers something else or `resumeTimeout` seconds (600 by
default) have passed since the first `server_resuming`. Then the error reaches the application with
the server's message, SQLSTATE `08001` and code `server_resuming` (a `SQLTransientConnectionException`).
`resumeTimeout=0` turns the retries off. While the driver waits, `getConnection` (or the statement)
does not return, so a pool's own connection timeout may need to allow for the resume.

Such a server may hold any answer for up to 25 s before sending it, so every request but discovery
waits at least 30 s for its answer, whatever `connectTimeout` or `networkTimeout` say, and a held
answer is never cut short; `connectTimeout` still bounds the TCP and TLS connect and discovery.
Other `503` answers, such as `server_draining`, are not retried.

A request with a limit of its own stops repeating there: `isValid(timeout)` returns `false` once
its timeout has passed, and a statement with a query timeout fails with SQLSTATE `HYT00`
(`SQLTimeoutException`) when that has passed. `Statement.cancel()` ends a statement's wait within
0.1 s, with SQLSTATE `57014`. Requests whose target cannot survive a stop are not repeated: closing
a connection, a statement or a result returns at once (the server has no session left to end), and
a cancel reports the `server_resuming` answer.

A pool's check of an idle connection never starts a stopped server. `isValid()`, which HikariCP's
`keepaliveTime` and DBeaver's keep-alive call, reads the session with the token the connection has:
it never signs in and never opens a session. When the server no longer has the session (a stopped
GizmoData Cloud cluster answers `session_not_found`) or the token has expired, it returns `true` if
the next statement can run on a new session: no transaction may have been open, and no `SET`,
`RESET`, `PRAGMA` or unread `USE` would be lost. That statement signs in if it must and opens the
session, so the server starts when the application uses the connection. A connection whose
transaction may have been lost, or whose token was withdrawn (`token_revoked`, `credentials_changed`,
`principal_dropped`), gets `false`. GizmoData Cloud revokes the tokens of a cluster someone
stopped. A pool replaces a connection that fails its check; while the server is stopped, the
replacement connects without signing in (below), so that doesn't start it either.

A connection to a stopped server is made without signing in. A stand-in that answers for a stopped
server (GizmoData Cloud's resume holder) says so in the discovery document, `"state": "stopped"`.
Then `getConnection` reads discovery only, and returns a connection that hasn't signed in or opened
a session, since either would start the server. The first call that does work signs in and opens
the session: a statement, a prepare, or a `DatabaseMetaData` call that asks the server. That sign-in starts the server, and
the call waits while it resumes, as above. Until then:

- `isValid()` returns `true`, and closing the connection sends nothing.
- `setAutoCommit`, `setCatalog` and `setSchema` are kept, and sent when the session opens. As on
  an open session, `setCatalog` moves to that catalog's default schema: a schema set before it, or
  given to connect, is not sent (`getSchema()` is `null` until the session opens and the server
  says which schema that is).
- `commit()` and `rollback()` have nothing to end.

So a pool's connections, its refills (HikariCP replaces each connection at `maxLifetime`) and its
checks never start a stopped server, whatever the pool's minimum of idle connections. A wrong
password, or a catalog or schema the server refuses, fails at that first call with the error the
connect would have given. A server that is serving sends no `state`, and then the driver signs in
at connect as before.

## 🔢 Types

| Arrow | JDBC type | `getObject` returns |
|---|---|---|
| int8, int16, int32, int64 | TINYINT, SMALLINT, INTEGER, BIGINT | Byte, Short, Integer, Long |
| uint8, uint16, uint32, uint64 | SMALLINT, INTEGER, BIGINT, NUMERIC(20) | Short, Integer, Long, BigDecimal |
| float16, float32, float64 | REAL, REAL, DOUBLE | Float, Float, Double |
| decimal128, decimal256 | DECIMAL | BigDecimal |
| bool | BOOLEAN | Boolean |
| utf8, large utf8, utf8 view | VARCHAR, LONGVARCHAR, VARCHAR | String |
| binary, large binary, binary view, fixed size binary | VARBINARY, LONGVARBINARY, VARBINARY, BINARY | byte[] |
| date | DATE | java.sql.Date |
| time | TIME | java.sql.Time |
| timestamp without / with time zone | TIMESTAMP / TIMESTAMP_WITH_TIMEZONE | java.sql.Timestamp |
| interval (year-month, day-time, month-day-nano) | OTHER | Period, Duration, ChargewireInterval |
| duration | OTHER | Duration |
| list, large list, fixed size list | ARRAY | java.util.List (`getArray` gives a java.sql.Array) |
| struct | STRUCT | java.util.Map (`getObject(i, Struct.class)` gives a java.sql.Struct) |
| map | JAVA_OBJECT | java.util.Map |
| arrow.uuid | OTHER | UUID |
| arrow.bool8 | BOOLEAN | Boolean |
| arrow.json | VARCHAR (type name `JSON`) | String |
| arrow.parquet.variant | OTHER (type name `VARIANT`) | the value it holds (see below) |
| dictionary-encoded | the value type's | the value type's |

`getObject(column, Class)` also converts to `LocalDate`, `LocalTime`, `LocalDateTime`,
`OffsetDateTime`, `ZonedDateTime` and `Instant` (the last three only for timestamps with a time
zone), `BigInteger` and `UUID`. A timestamp without a time zone is a wall-clock value: a
`Calendar` argument says which zone to read it in. A timestamp with a time zone is an instant, and
a `Calendar` never shifts it. Numbers that do not fit the requested type raise SQLSTATE `22003`
rather than wrap around, and text that does not parse raises `22018`.

### DuckDB types

DuckDB's Arrow export has two forms. The plain one sends UUID as text, TIME WITH TIME ZONE as a
time without its offset, BIT as bytes nothing can tell from a BLOB, and HUGEINT and UHUGEINT as
DECIMAL(38, 0), which fails for a value above 38 digits. The exact one
(`arrow_lossless_conversion`) sends each as itself. On a server whose sessions have the option
`duckdb_arrow_lossless_conversion` (Hardcharger, chargewire-duckdb), the driver turns it on as
each session opens, so an application gets the exact types without choosing anything:

| DuckDB type | JDBC type (type name) | `getObject` returns | With `arrowLosslessConversion=false` |
|---|---|---|---|
| BOOLEAN | BOOLEAN | Boolean | the same |
| HUGEINT, UHUGEINT | NUMERIC (`HUGEINT`, `UHUGEINT`) | BigDecimal, exact through the whole range | DECIMAL (`DECIMAL(38,0)`); the server refuses a value above 38 digits |
| BIGNUM | NUMERIC (`BIGNUM`) | BigDecimal | the same |
| UUID | OTHER (`UUID`) | java.util.UUID | VARCHAR, String |
| TIME WITH TIME ZONE | TIME_WITH_TIMEZONE | java.time.OffsetTime | TIME, java.sql.Time: the offset is lost |
| BIT | OTHER (`BIT`) | String of `0` and `1` | VARBINARY, byte[] in DuckDB's encoding |
| JSON | VARCHAR (`JSON`) | String | VARCHAR (`VARCHAR`), String |
| VARIANT | OTHER (`VARIANT`) | the value it holds | the same |
| ENUM | VARCHAR | String | the same |
| LIST, ARRAY | ARRAY | java.util.List | the same |
| STRUCT, MAP, UNION | STRUCT, JAVA_OBJECT, JAVA_OBJECT | Map, Map, the member's value | the same |

A VARIANT reads as the Java value it holds: `Boolean`, `Byte`, `Short`, `Integer`, `Long`, `Float`,
`Double`, `BigDecimal`, `String`, `byte[]`, `UUID`, `LocalDate`, `LocalTime`, `LocalDateTime` (a
timestamp without a zone), `OffsetDateTime` at UTC (one with a zone), a `List` for an array and a
`Map` for an object; `getString` gives a scalar as its text and an object or array as JSON. `getTime`
of a TIME WITH TIME ZONE is that moment on 1970-01-01; `getObject(column, LocalTime.class)` is the
time of day as written. The types are the same from a nullable column, a NOT NULL column and an
empty result, in lists and structs too, and `SET SESSION arrow_lossless_conversion` in SQL switches
the form for the statements that follow (the driver reads both).

`DatabaseMetaData.getColumns`, `ResultSetMetaData` and `ParameterMetaData` give every type the
same JDBC type, size and scale. Two things differ by design. `getColumns` has the server's own name
for a column where a result has the JDBC name of what arrives (`FLOAT` and `REAL`, `BLOB` and
`VARBINARY`, `DECIMAL` and `DECIMAL(18,3)`, `ENUM` and `VARCHAR`, `TIMESTAMP_S` and `TIMESTAMP`,
`INTEGER[3]` and `INTEGER[]`), and it gives the size of a FLOAT or DOUBLE in bits (24, 53, with
`NUM_PREC_RADIX` 2) where the others give decimal digits (7, 15). With
`arrowLosslessConversion=false` the three still give the same JDBC type, and `getColumns` keeps the
server's name and size for a column (`HUGEINT`, 39) that a result then carries as `DECIMAL(38,0)`.
`getColumns` describes a BIT column by the connection's `arrowLosslessConversion`, not by a `SET
SESSION arrow_lossless_conversion` run since: the catalog gives a BIT as bytes either way.

As parameters, each type takes what `getObject` returns for it, and NULL: HUGEINT, UHUGEINT and
BIGNUM take any integer (`BigInteger`, `BigDecimal`, `Long`, or its text) through their whole
range; BIT takes its bits as text; TIME WITH TIME ZONE takes an `OffsetTime`, and a `LocalTime` as
`TIME '…'` cast to it; ENUM takes its text; a fixed-size ARRAY takes a `List`; a VARIANT takes a
scalar or a `List`, which the server makes a Variant of. STRUCT, MAP and UNION have no parameter
form, nor does an object for a VARIANT: bind its JSON text to `CAST(CAST(? AS JSON) AS VARIANT)`.

A VARIANT keeps the type of what it is given, alone or in a batch: a `Boolean`, `Byte`, `Short`,
`Integer`, `Long`, `Float`, `Double`, `BigDecimal` (with its own precision and scale), `String`,
`byte[]`, `LocalDate`, `LocalTime`, `LocalDateTime` and `OffsetDateTime` are stored as that type,
read back as that class, and go back as that type again. Three things do not go that way. A `UUID`
and an `OffsetTime` are stored as their text (VARCHAR). For a UUID, write `CAST(? AS UUID)` in the
statement: that stores a UUID-typed variant, and `v = CAST(? AS UUID)` finds one, where `v = ?`
compares with text and does not. For a time with an offset the text is all there is: a Variant
has no such type that the server can send back. A `List` is sent
with one type for its elements, so a list of numbers of different widths is stored in the wider
one, and a list whose values only text could hold together (`List.of(1, "a")`) is refused with
SQLSTATE `07006` rather than stored as text: bind its JSON text instead. And a
`java.sql.Timestamp` is stored as a timestamp without a zone holding its wall clock in the JVM's
zone, as for every parameter the server does not type as `TIMESTAMP WITH TIME ZONE` (see
[Time zones](#time-zones)); an `Instant` or an `OffsetDateTime` is stored as the instant.
With `arrowLosslessConversion=false` the server declares a BIT parameter as bytes, and text bound
to it is taken as those bytes, not as bits: write `CAST(CAST(? AS VARCHAR) AS BIT)` there.

### Time zones

A `TIMESTAMP WITH TIME ZONE` is an instant. Reading one, `getTimestamp` (with or without a
`Calendar`), `getObject(column, Instant.class)` and `getObject(column)` give that instant;
`OffsetDateTime`, `ZonedDateTime`, `LocalDateTime` and `getString` show it in the session's time
zone (the server's `TimeZone` setting, which it sends with the column), never the JVM's. That
includes zones the server names in ways `java.time` does not know by itself: the three-letter IDs
(`PST`, `IST`, `EST`) and names the time zone database has dropped. In a zone the JVM cannot
resolve at all, the instant still reads (`Instant`, `Timestamp`; `OffsetDateTime` and `getString`
at UTC), and `LocalDateTime`, `LocalDate` and `LocalTime` are refused with SQLSTATE `22009`.

Inside a LIST, STRUCT, MAP or UNION the element is the same instant (a `java.sql.Timestamp` in the
`List` or `Map` that `getObject` returns), and `getString` of the whole value shows it as the column
shows it: `["2026-01-15 17:30:00+05:30"]` in a session in `Asia/Kolkata`, whatever the JVM's zone.
A TIME WITH TIME ZONE there has its seconds and its offset (`["12:00:00+05:30"]`). The elements'
own `toString()` is Java's: a `Timestamp` taken out of the list prints the JVM zone's wall clock,
and so does the `toString()` of a `java.sql.Array` or `Struct` holding one.

A parameter the server types `TIMESTAMP WITH TIME ZONE` takes two kinds of value:

| Value | Stored |
|---|---|
| `Instant`, `OffsetDateTime`, `ZonedDateTime`, `java.sql.Timestamp` (with or without a `Calendar`), `java.util.Date`, `Calendar`, text with an offset (`2026-01-02 03:04:05+01:00`) | That instant, whatever the session's or the JVM's zone |
| `LocalDateTime`, `LocalDate`, `java.sql.Date`, text without an offset | What the same literal means in that session: the server reads it in the session's `TimeZone` when the statement runs, exactly as it reads `TIMESTAMP '2026-01-02 03:04:05'` or `DATE '2026-01-02'` in SQL text |
| `java.sql.Date` with a `Calendar` | Midnight of that date in the `Calendar`'s zone |
| `java.sql.Time`, `LocalTime` | Refused with SQLSTATE `22018`: a time of day has no date |

A value without a zone is not converted in the driver: it travels as a timestamp without a zone, a
date, or text, and the server converts it as it converts the literal, daylight-saving gaps and
overlaps included. So `ts = ?` with a `LocalDateTime` finds the rows `ts = TIMESTAMP '…'` finds,
whatever the JVM's default zone is. The target type of `setObject(index, value, type)` does not
change this: `setObject(localDateTime, Types.TIMESTAMP_WITH_TIMEZONE)` still has no zone, and
`setObject(offsetDateTime, Types.TIMESTAMP)` is still that instant for such a parameter. In a batch
whose rows mix both kinds, each row keeps its own meaning. For such a parameter a
`java.sql.Timestamp` is a point in time, as `new Timestamp(millis)` makes one and as `getTimestamp`
returns one: to bind a wall clock, use `LocalDateTime` (`timestamp.toLocalDateTime()`).

An `INTERVAL` parameter takes a `Duration`, a `Period`, a `ChargewireInterval` or text: the ISO 8601
form `getString` returns (`P1M2DT3.5S`), or any form the server reads (`3 days`).

**Where the server gives a parameter no type, the table above does not apply**: the driver cannot
tell which kind of column the value is for. DuckDB types a parameter from what it is compared with
or assigned to (`ts = ?`, `ts IN (?, ?)`, `COALESCE(?, ts)`, `INSERT … VALUES (?)`), and gives no
type to an operand of arithmetic or an argument of a function: `ts >= ? - INTERVAL 7 DAY`,
`date_trunc('day', ?)`, `CASE WHEN … THEN ? END`. (`ParameterMetaData.getParameterTypeName` says
`UNKNOWN` for those.) There a value goes as its own type: an `Instant`, an `OffsetDateTime` or a
`ZonedDateTime` as the instant, and a `java.sql.Timestamp` as a TIMESTAMP holding its wall clock in
the JVM's zone, which is what it stores in a TIMESTAMP column. Compared with a TIMESTAMP column,
that finds the rows the same `Timestamp` stored. Compared with a `TIMESTAMP WITH TIME ZONE` column,
the server reads that wall clock in the session's zone, which is another instant whenever the
session's zone is not the JVM's, and the rows are not found, without an error. For a `TIMESTAMP
WITH TIME ZONE` in such an expression, bind an `Instant` or an `OffsetDateTime`
(`timestamp.toInstant()`), or give the parameter its type in the statement: `ts >= CAST(? AS
TIMESTAMPTZ) - INTERVAL 7 DAY`. (Sending a `Timestamp` as the instant there would do the reverse:
find the `TIMESTAMP WITH TIME ZONE` rows and lose the TIMESTAMP ones, which are found today.)

## ⚠️ Errors

Server errors are RFC 9457 problem documents. The driver raises the `SQLException` subclass that
their SQLSTATE calls for (the server's, or one that follows from the problem's `code`), with the
HTTP status as the vendor code. The problem itself is the cause:

```java
} catch (SQLException e) {
  String code = ChargewireProblem.codeOf(e);   // for example "sql_error" or "statement_timeout"
}
```

Decide on the `code`, never on the message. `ChargewireProblem.of(e)` also gives the `reason` of an
`invalid_token` or `session_ended` error and the `cancel_reason` of a cancelled statement (a
statement cancelled before its submission was answered fails at once with `statement_cancelled`).
A code the driver does not know maps by its HTTP status. Failures the driver finds itself carry
codes that begin with `client_`: `client_http_error` (an error response that is not a problem
document, such as a proxy's page) and `client_protocol_error` (SQLSTATE `08P01`, a response that
breaks the protocol). A TLS handshake the server refuses with the alert `certificate_required` or
`certificate_revoked` is reported as that code (SQLSTATE `28000`). A server certificate the driver
refuses fails with SQLSTATE `08001` and a message that says whether it is untrusted, expired, not
valid yet or for another name, and which option helps. A server that can't be reached or doesn't
answer, and a certificate or key file that can't be read, are explained the same way. For all of
these Java's own exception is attached as suppressed (`getSuppressed()`), not as the cause, so
that a tool that shows only the innermost cause shows the explanation. `server_resuming` reaches the
application only after `resumeTimeout` (see [A server that is resuming](#-a-server-that-is-resuming)).

## 🦫 DBeaver and other tools

1. **Database > Driver Manager > New.**
2. Driver name `Chargewire`; class name `com.gizmodata.chargewire.jdbc.ChargewireDriver`; URL template
   `jdbc:chargewire://{host}[:{port}][/{database}]`; default port your server's.
3. **Libraries > Add File:** `chargewire-jdbc.jar`.
4. Create a connection with that driver, enter the user and password, and under **Driver
   properties** set `useEncryption=false` for a plain-HTTP server, or `tlsRootCerts` for a private
   CA.

No JVM options are needed. Keep DBeaver's default of a separate connection for metadata reads.

## 🔒 Read-only connections

Use the `readOnly=true` connection property to request a read-only session when it
is created:

```java
try (Connection connection = DriverManager.getConnection(url + "&readOnly=true");
     Statement statement = connection.createStatement();
     ResultSet rows = statement.executeQuery("SELECT 42 AS answer")) {
  rows.next();
  System.out.println(rows.getInt(1)); // 42
}
```

Here `url` is your configured JDBC URL with its existing query parameters; use
`?readOnly=true` if it has no query string, or set `readOnly` to `true` in the
`Properties` passed to `DriverManager.getConnection`.

`Connection.setReadOnly(true)` requests the same server-enforced restriction on an
existing session. The server may require you to commit or roll back an active
transaction first. Read-only is one-way, including on a lazy connection that has
not opened its session yet: `setReadOnly(false)` fails with SQLSTATE `25006` once
read-only has been selected. Open a separate connection to write.

The driver requires a boolean `options.read_only: true` in the server's response.
An older server that rejects or ignores the option causes an error, with no
writable fallback. Connections that omit read-only work with older servers as
before. A lazy connection confirms the restriction when first used; `isReadOnly()`
also opens and confirms a pending session when read-only was requested. A pool
checking an ordinary lazy connection does not wake its server. Replacement sessions request and
confirm the restriction again, including when the original server imposed it.

This restricts SQL writes according to the server's Chargewire implementation;
it does not grant read access or sandbox installed extension code. A server's
access-control rules still apply.

## 🚫 Not supported

Generated keys (use `INSERT ... RETURNING`), savepoints, stored procedure calls, scrollable or
updatable result sets, named cursors, `Array.getResultSet`, struct parameters, and index metadata
(Chargewire has no index endpoint, so `getIndexInfo` is empty). `getTypeInfo` is empty on servers
without the `type-info` endpoint.

## 🆕 Running on newer JDKs

The driver targets Java 17 and runs on newer JDKs; CI runs its unit tests on 17, 21 and 25. On
JDK 24 and later the JVM prints a one-time warning about `sun.misc.Unsafe`, which Arrow uses to
allocate memory; start the JVM with `--sun-misc-unsafe-memory-access=allow` to silence it.

## 🌐 Browser sign-in

On a server with the `oauth_browser` capability (its identity provider configured server-side),
`authType=oauth_browser` signs the person in with that provider in a web browser, with no
password in the application:

```java
Properties properties = new Properties();
properties.setProperty("authType", "oauth_browser");
try (Connection connection =
    DriverManager.getConnection("jdbc:chargewire://db.example.com:31337", properties)) {
  // signed in as whoever signed in to the identity provider
}
```

`getConnection` creates a sign-in flow (spec §4.3), opens its URL in the browser (`oauthBrowser`
picks the command; `none` prints the URL for you to open), and waits, polling the server at the
interval it asks for, until the sign-in is done or `oauthTimeout` passes. The flow's poll secret
travels only in the poll's request body, and neither it nor the access token is ever printed or
logged. A refusal (`access_denied`, or a user the server doesn't admit: `invalid_credentials`) is
an `SQLInvalidAuthorizationSpecException` with SQLSTATE 28000 and the server's reason; a provider
the server couldn't reach is SQLSTATE 08004; a flow that expired or was already collected says so.
A server without the capability is refused before any browser opens. The access token is not
renewed by itself: when it expires, connect again. `user`, `password`, `token` and `subjectToken`
can't be given beside it.

Each connection signs in for itself, so a pool would open a browser page per connection. With
`shareSignIn=true`, this process's connections share one sign-in when their server, their TLS
settings and their `signInKey` are the same: the first signs in and the others wait for it. The
token stays in memory. It is handed to new connections until a minute before it expires (a
quarter of its lifetime, when that is shorter), and dropped when the server refuses it, after which
the next connection signs in once more. `ChargewireDriver.forgetSharedSignIns()` drops it at once,
for a sign-out. In an application that serves several people, give each their own `signInKey`:
connections that share a sign-in act as the same person.

## ✅ Testing

Unit tests (`mvn package`) need nothing else. Integration tests (`mvn verify`) start a Chargewire
server for themselves on a free port, with a fresh password and an empty home directory:

```bash
CHARGEWIRE_JDBC_TEST_SERVER_BINARY=/path/to/chargewire/cpp/build/chargewire-duckdb mvn verify
```

Mutual TLS that carries identity (`ClientCertificateIT`) starts its servers with
`--mtls-certificate-sign-in --mtls-admin-identities client@example.com` (the test client
certificate's e-mail SAN), flags chargewire-duckdb and Hardcharger share. Browser sign-in
(`BrowserSignInIT`) starts its server with a mock OpenID Connect provider and uses `curl` as the
browser; the server's provider flags are a template, `CHARGEWIRE_JDBC_TEST_SERVER_OAUTH_ARGS`
(default chargewire-duckdb's `--oauth-*`), and the client secret goes in the variable
`CHARGEWIRE_JDBC_TEST_SERVER_OAUTH_SECRET_ENV` names. The test certificates in `src/test/resources/certs`
come from `dev/generate-test-certs.sh`.

Without the variable they use a sibling checkout's `../chargewire/cpp/build-main/chargewire-duckdb`, or
else `../chargewire/cpp/build/chargewire-duckdb`. With no server they fail; they never skip.

Other servers run the same suite when told how they differ from `chargewire-duckdb`:

| Variable | Default | Meaning |
|---|---|---|
| `CHARGEWIRE_JDBC_TEST_SERVER_BINARY` | sibling `chargewire-duckdb` | The server to start |
| `CHARGEWIRE_JDBC_TEST_SERVER_PASSWORD_ENV` | `CHARGEWIRE_DUCKDB_PASSWORD` | The environment variable it reads its password from |
| `CHARGEWIRE_JDBC_TEST_SERVER_MTLS_FLAG` | `--tls-client-ca` | Its flag for the CA that client certificates must chain to |
| `CHARGEWIRE_JDBC_TEST_SERVER_NAME` | `chargewire-duckdb` | The product name its `server-info` reports |
| `CHARGEWIRE_JDBC_TEST_SERVER_USERNAME_FLAG` | `--username` | The flag that names its administrator |
| `CHARGEWIRE_JDBC_TEST_SERVER_IDLE_TIMEOUT_FLAG` | `--session-idle-timeout-seconds` | Its flag for the idle-session eviction limit, in seconds |
| `CHARGEWIRE_JDBC_TEST_SERVER_IDLE_IN_TRANSACTION_TIMEOUT_FLAG` | `--idle-in-transaction-timeout-seconds` | Its flag for the idle-in-transaction limit, in seconds |

`LegacyDialectIT` also runs against a reference server from before the rename, named by
`CHARGEWIRE_JDBC_TEST_FORMER_SERVER_BINARY` (default: the sibling pre-rename checkout's build); its
former-server tests fail, never skip, when there is none. For a former server other than
`warp-duckdb`, `CHARGEWIRE_JDBC_TEST_FORMER_SERVER_NAME` (its product name),
`CHARGEWIRE_JDBC_TEST_FORMER_SERVER_USERNAME_FLAG` and `CHARGEWIRE_JDBC_TEST_FORMER_SERVER_PASSWORD_ENV`
describe it; CI uses `hardcharger-server` 2.2.0 (`Hardcharger`, `--admin-username`,
`HARDCHARGER_ADMIN_PASSWORD`).

For example, for Hardcharger:

```bash
CHARGEWIRE_JDBC_TEST_SERVER_BINARY=/path/to/hardcharger/server/build/hardcharger \
CHARGEWIRE_JDBC_TEST_SERVER_PASSWORD_ENV=HARDCHARGER_ADMIN_PASSWORD \
CHARGEWIRE_JDBC_TEST_SERVER_MTLS_FLAG=--mtls-ca-cert \
CHARGEWIRE_JDBC_TEST_SERVER_USERNAME_FLAG=--admin-username \
CHARGEWIRE_JDBC_TEST_SERVER_NAME=Hardcharger \
CHARGEWIRE_JDBC_TEST_SERVER_OAUTH_ARGS='--token-allowed-issuer {issuer} --token-allowed-audience {client_id} --token-default-role admin --token-authorized-emails {identity} --oauth-client-id {client_id} --oauth-base-url {base_url} --oauth-provider-name Mock' \
CHARGEWIRE_JDBC_TEST_SERVER_OAUTH_SECRET_ENV=HARDCHARGER_OAUTH_CLIENT_SECRET \
CHARGEWIRE_JDBC_TEST_SERVER_IDLE_TIMEOUT_FLAG=--session-idle-timeout \
CHARGEWIRE_JDBC_TEST_SERVER_IDLE_IN_TRANSACTION_TIMEOUT_FLAG=--idle-in-transaction-session-timeout \
mvn verify
```

The server is started with only `PATH`, `HOME` (an empty directory), `TMPDIR` and its password
variable in its environment, so credentials in your shell never reach it. They run against `target/chargewire-jdbc.jar` with no other
dependency on the class path, so they also prove the jar is self-contained, and without
`--add-opens`. CI runs the unit tests on JDK 17, 21 and 25, and the integration tests on JDK 17
and 25 against `hardcharger-server` from the image named in `.github/workflows/ci.yml`
(`ghcr.io/gizmodata/hardcharger:main`, 2.7.0 or later; pulled with the workflow's `GITHUB_TOKEN`, so the package
grants this repository read access).

Tests disabled with `@Disabled` document server bugs; each names the bug and fails if enabled
(`-Djunit.jupiter.conditions.deactivate='org.junit.*DisabledCondition'`). The test certificates
come from `dev/generate-test-certs.sh`.

Formatting is google-java-format, checked by Spotless: `mvn spotless:apply`.

## 🚢 Releases

The version in `pom.xml` is the next release with `-SNAPSHOT`. To release X.Y.Z: set
`<version>X.Y.Z</version>`, move `[Unreleased]` in the [CHANGELOG](CHANGELOG.md) to
`## [X.Y.Z] - <date>`, commit, and push the commit and the tag `vX.Y.Z` together.
`.github/workflows/release.yml` then runs the full test suite (unit and integration) on the tagged
commit, builds the jar, sources and Javadoc jars, signs each file with GizmoData's Maven Central key
(`BAAC1F9A2083FE825C9834D39CB426669B8EEEAA`), checks the bundle (`dev/check-central-bundle.sh`),
uploads it to Maven Central and waits until it is published, and makes a GitHub Release with the
jar, its signature and the CHANGELOG section. Pushing the tag is the decision to publish; Maven
Central never takes a version twice.

A dry run, from a `release/*` branch: **Actions > release > Run workflow**. It runs the tests and
builds, signs and checks the bundle (a workflow artifact) without uploading. With `central_upload`
it also uploads it as USER_MANAGED: Central validates it and holds it under **Deployments** on
[central.sonatype.com](https://central.sonatype.com/publishing/deployments) for Publish or Drop.
Drop it there to test without publishing.

By hand: `mvn -P release deploy` with the Central Portal token as server `central` in
`settings.xml`, the key in gpg's keyring and its passphrase in `MAVEN_GPG_PASSPHRASE`. It uploads
USER_MANAGED (`-Dcentral.autoPublish=true` publishes as soon as it validates), and
`-Dcentral.skipUpload=true` only builds `target/central-publishing/central-bundle.zip`.

## 📄 License

[Apache License 2.0](LICENSE).

The jar is standalone, so it carries the licences of what it contains: `META-INF/LICENSE` (the
Apache License 2.0, this driver's and that of Arrow, Jackson, Commons and FlatBuffers),
`META-INF/NOTICE` (this driver's notice, then each component's own, word for word),
`META-INF/THIRD-PARTY-NOTICES.txt` (every component with its version and licence) and
`META-INF/licenses/` (SLF4J's MIT licence, zstd-jni's BSD-2-Clause and Zstandard's BSD-3-Clause).
The build keeps them true: `ThirdPartyNoticesTest` compares them with the jars Maven resolves (the
version listed, each component's notice, each licence text), `JarLicensesIT` checks that the list
names exactly the components in the built jar, and the release checks the uploaded jar has the
files. After changing a dependency, update
[`THIRD-PARTY-NOTICES.txt`](src/main/resources/META-INF/THIRD-PARTY-NOTICES.txt) and
[`src/main/legal/NOTICE`](src/main/legal/NOTICE) as those tests say.

---

<p align="center">
  <a href="https://gizmodata.com"><img src="docs/assets/gizmodata-logo.png" alt="GizmoData" width="56"></a><br>
  <sub>Built by <a href="https://gizmodata.com">GizmoData</a></sub>
</p>

---

<p align="center"><sub>Hardcharger™ and GizmoData™ are trademarks of GizmoData LLC.</sub></p>
