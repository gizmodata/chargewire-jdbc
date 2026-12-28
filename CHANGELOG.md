# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [2.5.2] - 2026-12-28

### Changed

- **A connection that fails says why, and what to check**: the server is down or the port is wrong,
  the host name isn't found, nothing answers in time, `useEncryption` doesn't match the server, or
  another web server has the port. Tools that show only the innermost cause, such as DBeaver, showed
  Java's fragment alone: `ClosedChannelException`, `UnresolvedAddressException` or
  `EOF reached while reading`.
- **A `tlsRootCerts`, `clientCertificate`, `clientKey` or `trustStore` file that can't be used is
  named**, with its full path, the property that sets it, and whether it is missing, a folder or not
  a certificate.
- **Java's exception for these failures, and for a response the driver can't read, is attached as
  suppressed** (`getSuppressed()`), as 2.5.1 did for TLS failures, and is no longer in the
  `getCause()` chain. Exception types, SQLSTATEs and the start of each connection message are the
  same, except for the message about another web server.

### Fixed

- **A key given in place of its file's path is no longer repeated in the error** (`clientKey` and the
  other file properties).
- A `clientKey` file with damaged Base64 fails with an `SQLException`, not an
  `IllegalArgumentException`.

## [2.5.1] - 2026-12-28

### Changed

- **A server certificate the driver refuses is explained**: the error says whether the certificate
  is not trusted (and to set `tlsRootCerts`), has expired, is not valid yet, or is for another name
  (and to set `tlsServerName`). Tools that show only the innermost cause, such as DBeaver, showed
  Java's fragment alone: `Signature does not match.` or `NotAfter: Sun Dec 27 15:29:29 EST 2026`.
- **Java's exception for a TLS failure is attached as suppressed** (`getSuppressed()`), and
  `getCause()` is now `null`, so that those tools show the driver's message. The type
  (`SQLNonTransientConnectionException`), the SQLSTATE (`08001`) and the start of the message
  (`TLS failure with`) are the same.

## [2.5.0] - 2026-12-24

### Added

- **Bulk ingest** (#15): `connection.unwrap(ChargewireConnection.class).bulkIngest(table).load(...)`
  loads an Arrow IPC stream from a file or an `InputStream` in one request, with the modes `CREATE`,
  `APPEND`, `REPLACE` and `CREATE_APPEND`.
- **Query tags** (#13): the `queryTag` property, and `setQueryTag` on the connection and the
  statement, send a JSON object with every statement (`Chargewire-Query-Tag`).
- **Attach to a session** (#17): `sessionId` works in an existing session, `closeSessionOnRelease`
  (also `setCloseSessionOnRelease`) decides whether closing the connection ends it, and
  `getAccessToken()` returns the token to attach with.
- **`tlsServerName`** (#14): the name the server's certificate must be for, also sent as SNI, when
  it isn't the URL's host.
- **One browser sign-in for several connections**: `shareSignIn=true`, kept apart by `signInKey`;
  `ChargewireDriver.forgetSharedSignIns()` signs out.
- **`sessionReconnect=false`** (#18) closes the connection when the server loses its session,
  instead of opening a new one.
- **`SessionSetup`**, for drivers built over this one: statements to run in each new session,
  replacements included, before anything else.

### Changed

- **A request that is safe to repeat is sent up to 4 times** when the connection breaks, as in the
  ADBC driver; it was 3. `maxAttempts` (#18) changes it, and `1` turns repeating off.

### Fixed

- **A lost transaction could go unreported.** With autocommit off, when the server had lost the
  session and opening its replacement failed too, the next call ran in a new session without the
  `08007` error: a repeated `commit()` returned normally although the transaction's work was gone.
- **A statement could run twice** when the connection broke before its answer and the session was gone
  when the driver sent it again (a server restarting at that moment): the driver ran it once more in
  the new session. It now fails with SQLSTATE `08007` and says that it may have run.

## [2.4.1] - 2026-12-24

### Fixed

- **An `INTERVAL` parameter refused text**: `setString(1, "3 days")` failed with
  `Cannot convert 'String' to INTERVAL`, so a tool that edits values as text (DBeaver) could not
  change an interval. Text is now taken in the ISO 8601 form `getString` returns
  (`P1Y2M3DT4H5M6.5S`), which DuckDB itself does not read, and any other form goes to the server
  to read (`3 days`). The same holds for the elements of an `INTERVAL[]` and for batches.

### Changed

- **Dependencies in the jar**: Arrow 20.0.0 (from 19.0.0), Jackson 2.23.1 (from 2.22.3), zstd-jni
  1.6.0-3 (from 1.5.7-23), commons-io 2.22.0 (from 2.20.0) and commons-lang3 3.22.0 (from 3.18.0).
  Arrow 20's own LZ4 library (lz4-java) is left out: the driver decodes LZ4 itself. Build: checker-qual
  4.5.0, Surefire, Failsafe and Enforcer 3.7.0, the source plugin 3.5.0 and Spotless 3.12.0.

## [2.4.0] - 2026-11-14

### Added

- The `readOnly=true` connection property requests a server-enforced read-only
  session from creation. Lazy connections confirm it when first used, and replacement
  sessions request and confirm it again.

### Changed

- `Connection.setReadOnly(true)` now requests enforcement instead of recording a hint.
  A server that does not support or confirm read-only mode causes an error. Once set,
  the mode is one-way: `setReadOnly(false)` fails; open another connection to write.
  Connections that do not request read-only continue to work with older servers.

## [2.3.0] - 2026-11-13

**This release changes behaviour that an application written for 2.2.6 can depend on.** Each
item is under "Changed" below, with what it was and what it is:

- **Exact DuckDB types are on by default.** `getObject` and all three kinds of metadata change
  for UUID, TIME WITH TIME ZONE, HUGEINT, UHUGEINT, BIT, BIGNUM, VARIANT and JSON.
  `arrowLosslessConversion=false` keeps what 2.2.6 returned, except for BIGNUM and VARIANT.
- **Connection strings that connected can now fail:** a URL with a key the driver does not know
  or with `user:password@` before the host, and `Properties` with a key that resembles one of the
  driver's or names TLS or signing in.
- **Parameters typed `TIMESTAMP WITH TIME ZONE`** take a value without a zone as the session
  reads the same literal (the fix), which also changes `setDate` without a `Calendar` and
  `setObject` with a target type.
- **A parameter is the value it had when its setter was called**, and **a batch may take more
  than one request**; a failed batch reports the entries applied before the failing request.
- **Text:** a nested `TIMESTAMP WITH TIME ZONE` in `getString` of a list, struct or map, and
  three connection error messages, which no longer quote values.
- **`setReadOnly(true)` adds a warning** that it enforces nothing.

### Fixed

- **A value without a time zone bound to a `TIMESTAMP WITH TIME ZONE` parameter was read in the
  JVM's default time zone instead of the session's, so filters matched the wrong rows without an
  error.** `setObject` with a `LocalDateTime` or a `LocalDate`, `setDate`, and `setString` with
  text that has no offset were converted to an instant inside the driver, with the JVM's zone. On
  a connection whose session `TimeZone` differs from the JVM's (a server in another zone, or
  `SET TimeZone`), `ts = ?` then meant another instant than `ts = TIMESTAMP '2026-01-01 00:00:00'`
  in the same session: with the JVM at UTC and the session in `Asia/Kolkata`, five and a half hours
  off. Such a value now travels without a zone (as a timestamp without a zone, a date, or text),
  and the server converts it in the session's time zone when the statement runs, exactly as it
  converts the literal, daylight-saving gaps and overlaps included; the JVM's zone plays no part.
  Values that are points in time (`Instant`, `OffsetDateTime`, `ZonedDateTime`,
  `java.sql.Timestamp` with or without a `Calendar`, `java.util.Date`, `Calendar`, text with an
  offset) are stored as that instant, as before. Reading was already right: `LocalDateTime`,
  `OffsetDateTime`, `ZonedDateTime` and `getString` show a `TIMESTAMP WITH TIME ZONE` in the
  session's zone, and `getTimestamp` and `Instant` give the instant. See README, "Time zones".

  Not changed, and now said in the README: a parameter the server gives no type (`ts >= ? -
  INTERVAL 7 DAY`, `date_trunc('day', ?)`, `CASE … THEN ? END`) takes a `java.sql.Timestamp` as a
  TIMESTAMP holding the JVM zone's wall clock, as 2.2.6 did. Against a TIMESTAMP column that is
  right; against a `TIMESTAMP WITH TIME ZONE` column it is the wrong instant when the session's
  zone is not the JVM's. Bind an `Instant` or an `OffsetDateTime` there, or write `CAST(? AS
  TIMESTAMPTZ)`.

- **A `TIMESTAMP WITH TIME ZONE` read in a session whose `TimeZone` is a three-letter ID (`PST`,
  `IST`, `EST`, `ACT` and 24 more) or a name the time zone database has dropped showed UTC's
  wall clock.** The server takes these names, `java.time` does not know them by themselves, and
  the driver then fell back to UTC without saying so: `getObject(column, LocalDateTime.class)`,
  `OffsetDateTime`, `ZonedDateTime` and `getString` were off by the zone's offset (the instant
  itself, `getTimestamp` and `Instant`, was right). They now resolve as the server means them. In
  a zone the JVM cannot resolve at all, `LocalDateTime`, `LocalDate` and `LocalTime` are refused
  with SQLSTATE `22009` instead of showing UTC's wall clock as the session's; the instant still
  reads, and `OffsetDateTime` and `getString` give it at UTC, as before.

- **`getString` of a LIST, STRUCT or MAP holding a `TIMESTAMP WITH TIME ZONE` showed the JVM
  zone's wall clock, without an offset.** The text of a nested value was made from the elements'
  Java objects, and a `java.sql.Timestamp` prints itself in the JVM's zone: the instant that a
  column shows as `2026-01-15 17:30:00+05:30` in a session in `Asia/Kolkata` read
  `["2026-01-15 07:00:00.0"]` in a list on a JVM in New York, and changed with the JVM's zone. A
  nested `TIMESTAMP WITH TIME ZONE` now has the text it has as a column, in lists, structs, maps
  (as a key too) and unions, at any depth. A nested TIME WITH TIME ZONE, which reads as an
  `OffsetTime` since this release, has its column's text as well (`12:00:00+05:30`; an
  `OffsetTime` prints `12:00+05:30`). The elements `getObject` returns are unchanged.

- **On a connection made to a stopped server, `setSchema` followed by `setCatalog` opened the
  session in the wrong schema, or not at all.** Such a connection keeps `setCatalog` and
  `setSchema` and sends them when its first statement opens the session (2.2.6). It kept the
  schema set before the catalog and sent both, so the session opened in a schema of that name in
  the new catalog instead of the catalog's default schema (later statements ran there, with no
  error), and when the new catalog had no such schema, every statement failed with `SET schema:
  No catalog + schema named …` and the connection could never open. The same happened to a schema
  given to connect (`?schema=`) before a `setCatalog`. Setting the catalog now forgets the kept
  schema, as it moves an open session to the catalog's default schema. A connection to a serving
  server was not affected (it takes the server's answer after each setting), and the session
  that replaces a lost one opens where the lost one was, for either order.

- **A connection property the driver does not know was ignored without a word**, in the URL and
  in the `Properties`, so a misspelled setting silently did not apply: `tlsRootCert=…`,
  `useSystemTruststore=false` or `clientCert=…` left the connection with the defaults its author
  meant to change. Now (README, "Properties"):
  - an unknown key in the URL fails the connection (`SQLNonTransientConnectionException`, SQLSTATE
    `08001`), naming the key and the property it resembles;
  - an unknown key in the `Properties` fails the connection the same way when it resembles one of
    the driver's (`tls_root_certs`, `tlsRootCert`, `clientCert`, `connectTimeoutMs`) or names TLS
    or signing in in another driver's words (`sslmode`, `useSSL`, `trustServerCertificate`);
  - any other unknown key in the `Properties` still connects, since frameworks put their own keys
    there (Spark's `dbtable`, `fetchsize`; Hibernate's `hibernate.connection.*`), and is reported
    as a warning on the connection (SQLSTATE `01S00`).

  Messages name keys, never values. A URL shown in an error or returned by
  `DatabaseMetaData.getURL()` now hides the value of every unknown key as well as passwords and
  tokens (a misspelled `pasword=` holds a password), and after the first hidden value shows only
  the driver's own options, everything else as `***`. A password that holds an unencoded `&` or
  `;` continues there, and 2.2.6 showed the rest of it as an option (`password=***&rest-of-it`).

- **A password or token written in a URL could be shown in the error that refused the URL.** A
  password has to be percent-encoded in a URL, and one that was not is exactly what gets a URL
  refused. Then:
  - a space, `^`, `|`, `{`, `}`, `"`, `<`, `>`, `\`, a backtick or a `%` without two hexadecimal
    digits in it made the message end with `java.net.URI`'s own text, which quotes the whole URL:
    `Invalid Chargewire URL '…?password=***': Illegal character in query at index 46:
    chargewire://host/db?password=the password`;
  - after an `&` or `;` in it, the rest was quoted as an option (`option 'rest-of-it' is not
    key=value`), and since this release would have been named as an unknown property when it
    held an `=`;
  - a value given to another option was quoted (`Invalid value '…' for connectTimeout`), which is
    where a password ends up when two options are swapped.

  No message quotes any of these now. The reason is `java.net.URI`'s without its input, an option
  that is not `key=value` is not quoted, `Invalid value for connectTimeout: expected a number`
  names the option and what it takes, and a key the driver does not know that follows a hidden
  value is reported without its name (`Unknown connection property in the URL after 'password'
  (not named: it may be the rest of that value …)`). Two refusals that were not `SQLException`s
  are: a `%` without two hexadecimal digits in the `;key=value` part of a URL, and a `trustStore`
  that is not a file, both an `IllegalArgumentException` before, are SQLSTATE `08001`.
  `UrlCredentialsTest` writes a marker password and token in every place a URL has for one, with
  35 characters and sequences in it, and looks for it in every message of every refusal.

- **`TIME WITH TIME ZONE` lost its offset, and an `OffsetTime` could not be bound.** The column
  read as a `java.sql.Time` of the time as written (`TIMETZ '13:14:15+02:00'` as `13:14:15`), and
  `setObject` with an `OffsetTime` failed with `Cannot convert 'OffsetTime' to TIME`. It now reads
  as `java.time.OffsetTime` (JDBC type `TIME_WITH_TIMEZONE`) and takes one as a parameter, through
  the whole range of offsets.
- **With `arrow_lossless_conversion` on, BOOLEAN read as TINYINT (`Byte`), and a BOOLEAN or JSON
  parameter was refused by the server** (`Arrow parameters of type extension<arrow.bool8> are not
  supported`), so the exact types could not be used. Both read and bind as themselves now, in
  lists, structs and maps too.
- **BIGNUM, BIT and VARIANT arrived as bytes in DuckDB's encodings.** BIGNUM now reads as a
  `BigDecimal` (JDBC type `NUMERIC`), BIT as its bits (`"10101"`), and VARIANT as the Java value
  it holds, with JSON text for an object or an array (README, "DuckDB types").
- **A parameter set from an object that was changed afterwards took the later value.** The
  driver kept the object a setter was given and read it when the statement ran. One
  `java.sql.Timestamp` or `java.sql.Date` reused for every row of a batch (`ts.setTime(…);
  ps.setTimestamp(1, ts); ps.addBatch();` in a loop) therefore stored the last row's value in
  every row, without an error, and so did a `byte[]`, an array or a `List` filled again between
  rows; a value changed after its setter and before `execute` was stored as changed; the
  `Calendar` given to `setTimestamp`, `setDate` or `setTime` was read at its later zone; and a
  `java.sql.Array` freed after `setObject` failed the statement (`The array was freed`). A setter
  now takes the value as it is when it is called: `java.util.Date` and its subclasses,
  `Calendar`, arrays and `List`s with their elements, and a `java.sql.Array`'s elements are
  copied, a `StringBuilder` is kept as its text and an `AtomicLong` as its number. Streams,
  readers, `Blob`s and `Clob`s were already read by their setters.
- **`executeBatch` could store something else than the same rows stored one by one.** A batch
  goes to the server as Arrow, one column per parameter, and a column has one type. For a
  parameter the server gives no type (an argument of a function that takes any type), the driver
  chose one type for the whole batch: an `Integer` next to a `Long` went as BIGINT, and rows of
  unrelated types all went as text, numbers, dates and booleans included, or the batch failed
  (`Cannot convert 'binary data' to text`) where each row alone was accepted. A TIME parameter
  with an `OffsetTime` in one row turned the whole column to text and then refused rows it takes
  alone. A batch is now sent as one request per run of consecutive rows of the same form wherever
  the form follows the value, so every row goes exactly as it goes alone (README, "How statements
  run"); a batch for a parameter of a declared type is one request, as before. `BatchesIT` binds
  67 Java values to a parameter of each of 43 types, and to an untyped one, alone and in
  one batch, and compares what the server holds.
- **A UNION failed to read, or read as NULL, for most member types.** The driver asked Arrow
  Java for a union's member by the kind of its type, which cannot answer for a kind that needs
  more than its name and has one slot per kind. Reading a member that is a DECIMAL, HUGEINT,
  UHUGEINT, BIGNUM, TIMESTAMP WITH TIME ZONE or MAP threw a `NullPointerException` (not a
  `SQLException`), a fixed-size ARRAY or a UNION inside the union an
  `UnsupportedOperationException`, and a LIST, STRUCT or VARIANT member read as NULL without an
  error; of two members of the same type, the second read as the first. With the exact types this
  release asks for, UUID, TIME WITH TIME ZONE and BIT members would have joined the first group.
  Every type now reads as a member of a union exactly as it reads as a column, alone and in a list.
- **Several types could not be bound, and one was stored wrong.** A parameter for an ENUM column
  failed (`IPC stream did not have the expected number (1) of dictionaries`), a fixed-size ARRAY,
  a BIGNUM and a VARIANT were refused (`Parameters of type … are not supported`), and a HUGEINT or
  UHUGEINT above 38 digits did not fit (`does not fit in DECIMAL(38,0)`). `setString` for a BIT
  parameter stored the text's bytes as bits (`'10101'` became 40 bits) without an error. Each now
  takes what `getObject` returns for it, and stores it exactly.

- **The jar lacked licence texts for what it bundles.** It had no Apache License 2.0 text at all
  (its own licence, and that of Arrow, Jackson, Commons and FlatBuffers inside it), none for
  SLF4J (MIT) or for zstd-jni and the Zstandard library in it (BSD-2-Clause and BSD-3-Clause),
  which those licences require of a binary redistribution, and its NOTICE was a machine merge of
  the components' notices, headed "in this case for" no product and without this driver's own. The
  jar now has `META-INF/LICENSE`, a `META-INF/NOTICE` that is this driver's notice followed by each
  component's own, `META-INF/THIRD-PARTY-NOTICES.txt` listing every component with its version and
  licence, and the other licence texts under `META-INF/licenses/`, for the exact versions bundled:
  the build fails when the list, a notice or a licence text no longer matches the jars it
  resolves, or the list no longer matches the built jar.

### Added

- **`arrowLosslessConversion`** (default `true`): on a DuckDB server (Hardcharger,
  chargewire-duckdb), the driver turns the session option `duckdb_arrow_lossless_conversion` on as
  each session opens, so every DuckDB type arrives as itself without the application choosing a
  mode. `arrowLosslessConversion=false` leaves the session as the server opens it, which is what
  2.2.6 did. A server without the option is not asked, and `SET SESSION arrow_lossless_conversion`
  in SQL still switches the form; the driver reads both.

- **`ChargewireDriver.redact(url)`**: a URL as the driver's messages show one, for a driver built
  over this one with a URL scheme of its own, so both hide the same things.

### Changed

Everything here is something an application written for 2.2.6 can notice.

- **What `getObject` and the metadata return for some DuckDB types, now that the driver asks for
  the exact types.** Before and after, for a connection that set nothing (set
  `arrowLosslessConversion=false` to keep the "before" column, except for BIGNUM and VARIANT,
  which arrive in the same encoding either way):

  | DuckDB type | Before (2.2.6) | Now |
  |---|---|---|
  | UUID | `String`, VARCHAR, type name `VARCHAR` | `java.util.UUID`, OTHER, type name `UUID` (`getString` is unchanged) |
  | TIME WITH TIME ZONE | `java.sql.Time` without the offset, TIME | `java.time.OffsetTime`, TIME_WITH_TIMEZONE, type name `TIME WITH TIME ZONE` |
  | HUGEINT, UHUGEINT | `BigDecimal`, DECIMAL, type name `DECIMAL(38,0)`; above 38 digits an error from the server | `BigDecimal`, NUMERIC, type name `HUGEINT` or `UHUGEINT`, precision 39; every value reads |
  | BIT | `byte[]` in DuckDB's encoding, VARBINARY | `String` of `0` and `1`, OTHER, type name `BIT` (`getBytes` still gives the encoding) |
  | BIGNUM | `byte[]` in DuckDB's encoding, VARBINARY | `BigDecimal`, NUMERIC, type name `BIGNUM` (`getBytes` still gives the encoding) |
  | VARIANT | `Map` of two byte arrays (`metadata`, `value`), STRUCT | the value it holds, OTHER, type name `VARIANT` |
  | JSON | `String`, VARCHAR, type name `VARCHAR` | the same, type name `JSON` |

  `DatabaseMetaData.getColumns` says the same as `ResultSetMetaData` and `ParameterMetaData` for
  each of them (`DATA_TYPE`, `COLUMN_SIZE`, `DECIMAL_DIGITS`, `NUM_PREC_RADIX`). On 2.2.6 it said
  DECIMAL 39 for HUGEINT and UHUGEINT (now NUMERIC 39), TIME 15 for TIME WITH TIME ZONE (now
  TIME_WITH_TIMEZONE 21), VARCHAR for UUID (now OTHER 36), VARBINARY for BIT (now OTHER) and
  BIGNUM (now NUMERIC), and STRUCT for VARIANT (now OTHER); `TYPE_NAME` is unchanged.

  For an application that had turned `arrow_lossless_conversion` on itself, BOOLEAN changes from
  `Byte` (TINYINT) to `Boolean`, TIME WITH TIME ZONE from eight bytes to `OffsetTime`, and BIT,
  BIGNUM and VARIANT as above.
- **`Connection.setReadOnly(true)` says that it enforces nothing.** It was, and is, a hint: the
  driver keeps the value and the session still runs any statement its user may run, because
  Chargewire has no read-only session to switch to. The first `setReadOnly(true)` on a connection
  now adds a warning (`getWarnings()`, SQLSTATE `01000`) that says so and names what does refuse
  writes (a read-only user, a server started read-only, `BEGIN TRANSACTION READ ONLY`), and the
  README has a section on it. Nothing else changes: no request is sent, and no statement is
  refused.
- **Connection strings that connected before and now fail** (see the fix above): a URL with a
  key that is not a driver property (it was ignored), and `Properties` with a key that resembles
  a driver property or names TLS or signing in. Remove the key, or spell it as the error says.
- **A URL with credentials before the host is refused**: `jdbc:chargewire://user:password@host/…`
  fails with SQLSTATE `08001` and says where they go (the `user` and `password` properties, or
  the URL's options of those names). 2.2.6 connected and dropped them without a word, so such a
  URL only ever worked with the credentials given a second time, and it showed them unredacted in
  every message with the URL and in `DatabaseMetaData.getURL()`. They are `***@` in messages now.
- **The text of a nested `TIMESTAMP WITH TIME ZONE`** (see the fix above): `getString` of a list,
  struct or map shows it as `"2026-01-15 17:30:00+05:30"` (the session's wall clock and offset)
  where it showed `"2026-01-15 07:00:00.0"` (the JVM zone's wall clock). A timestamp without a zone
  inside a list keeps its text (`"2026-01-15 12:00:00.0"`).
- **A parameter is the value it had when its setter was called** (see the fix above). Code that
  set a parameter from a `Timestamp`, `Date`, `Calendar`, array or `List`, changed that object and
  then executed had the changed value sent; it now has the value as it was set, and must call the
  setter again to send another.
- **A batch may take more than one request** (see the fix above): for a parameter the server
  gives no type, a `TIMESTAMP WITH TIME ZONE` or a time of day, when the rows differ in form (an
  `Instant` in one row and a `LocalDateTime` in the next; an `Integer` and a `String` for an
  untyped parameter). Before, such a batch was one request with every row re-typed to one type.
  The values stored are the ones each row stores alone. When a batch fails,
  `BatchUpdateException.getUpdateCounts()` now has the counts of the entries of the requests
  that were applied before the failing one (before: always empty).
- **The text of three connection errors** (their class and SQLSTATE `08001` are unchanged), so
  that none quotes what may be a password: `Invalid value for <option>: expected …` (before:
  `Invalid value '<value>' for <option>: …`), `an option is not key=value; …` (before: `option
  '<text>' is not key=value`), and `java.net.URI`'s reason without `at index N: <the URL>`.

- **Parameters typed `TIMESTAMP WITH TIME ZONE`**: what an application can see of the first fix
  above, beyond the corrected instant:

  - `setDate(index, date)` without a `Calendar` is that calendar date at midnight in the session's
    zone, as `DATE '…'` is (before: midnight in the JVM's zone). With a `Calendar` it is still
    midnight in the `Calendar`'s zone.
  - `setObject(index, value, Types.TIMESTAMP)` with an `Instant`, `OffsetDateTime`, `ZonedDateTime`
    or `Calendar` stores that instant (before: the value's own wall clock, read in the JVM's zone).
  - `setObject(index, value, Types.TIMESTAMP_WITH_TIMEZONE)` with a `LocalDateTime`, a `LocalDate`,
    a `java.sql.Date` or text without an offset keeps the value without a zone (before: an instant
    made with the JVM's zone). For a parameter whose type the server does not know, the value is
    therefore sent as a `TIMESTAMP` or `DATE` (before: a `TIMESTAMP WITH TIME ZONE`), and a
    `TIMESTAMP` parameter stores the wall clock as given (before: shifted by the JVM's offset).
  - Text without an offset is read by the server, so every form it reads in a literal works
    (`2026-01-15`, `2026-01-15 12:00:00+05`, `2026-01-15 12:00:00 America/New_York`), and text it
    cannot read fails with the server's conversion error (before: only ISO date-times, and SQLSTATE
    `22018` from the driver).
  - `setTime` and a `java.sql.Time` are refused with SQLSTATE `22018`, as a `LocalTime` already was
    (before: stored as that time of day on 1970-01-01 in the JVM's zone).
- **A `TIMESTAMP WITH TIME ZONE` in a zone the JVM cannot resolve** (a name only a newer time zone
  database has) refuses `LocalDateTime`, `LocalDate` and `LocalTime` with SQLSTATE `22009`
  (before: UTC's wall clock). Its instant reads as before.

## [2.2.6] - 2026-11-07

### Fixed

- **A connection pool's new connections started a stopped server.** Every new connection signed in
  at connect, and a pool opens connections on its own: to fill its minimum of idle connections,
  and to replace each one at its maximum lifetime (HikariCP: every 30 minutes by default). So a
  pooled application started a GizmoData Cloud cluster that had stopped for idleness about every
  30 minutes, and refilled right after someone clicked Stop. When the discovery document says
  `"state": "stopped"` (GizmoData Cloud's resume holder sends it for a stopped cluster),
  `getConnection` now connects without signing in or opening a session. The first call that does
  work (a statement, a prepare, a `DatabaseMetaData` call that asks the server) signs in, opens the session and waits while
  the server resumes. Until then `isValid()` is `true` and sends nothing, `close()` sends nothing,
  `setAutoCommit`, `setCatalog` and `setSchema` are sent with the session, and `commit()` or
  `rollback()` has nothing to end. A wrong password fails at that first call. A server without
  `state` is signed in at connect, as before.

## [2.2.5] - 2026-11-07

### Fixed

- **A connection pool's check of an idle connection could start a stopped server.** `isValid()`,
  which pools call on idle connections (HikariCP's `keepaliveTime`, DBeaver's keep-alive), renewed
  a token due for renewal (a password sign-in), and when the server no longer had the session it
  opened a new one. Either looks like a new connection to a resume holder, so a cluster stopped
  with auto-resume (GizmoData Cloud) started with nobody using it. `isValid()` now reads the session
  with the token it has and never signs in or opens a session. When the session is gone
  (`session_not_found`, or an expired token), it returns `true` if the next statement can run on a
  new session (no transaction may have been open, and no `SET`, `RESET`, `PRAGMA` or unread `USE`
  would be lost). That statement then replaces the session, signing in first if it must. It returns
  `false` when a transaction may have been lost, or when the token was withdrawn (`token_revoked`,
  `credentials_changed`, `principal_dropped`) or can't be renewed. A transport failure is `false`,
  as before.

## [2.2.4] - 2026-11-06

### Fixed

- **Closing a connection, statement or result near the end of its token's life signed in again
  first.** The driver renews its access token with the saved credentials shortly before it
  expires, on whatever request comes next, and that included ending a session, closing a prepared
  statement, freeing a result and cancelling. A sign-in is indistinguishable from a new
  connection, so a server that is stopped behind a resume holder (GizmoData Cloud auto-resume)
  started for an application that was only closing, which could also undo a deliberate stop. A
  close or a cancel now goes with the token the driver holds and never signs in, neither before
  the request nor after an `invalid_token` answer; a close the server refuses with
  `invalid_token` is done (the session is gone with its token), as one answered
  `session_not_found` already was. Statements, metadata and new sessions renew as before.

## [2.2.3] - 2026-11-05

### Fixed

- **A host name with a final dot failed every TLS connection.** A fully qualified name such as
  `jdbc:chargewire://db.example.com.` names the same host as `db.example.com`, but Java's TLS
  stack refuses an SNI name with a trailing dot, so the connection failed with a raw
  `IllegalArgumentException` ("Server name value of host_name cannot have the trailing dot")
  instead of connecting. The driver now connects to the name without one final dot; the URI, SNI
  and the certificate check all use that name. Node's fetch, Go's net/http and the Chargewire C++
  client (2.2.2) accept the dotted form, and hardcharger-jdbc 2.4.0 sends GizmoData Cloud names
  written that way to port 443.

## [2.2.2] - 2026-11-05

### Fixed

- **A lost session's statement ran again on the new session after the old one had run `USE`,
  `SET`, `RESET` or `PRAGMA`, so it could run in another catalog or schema, or with other
  settings.** The new session opens with the catalog and schema the driver last knew, and a
  `USE` run since was not among them unless the session had been read back; on servers up to
  Chargewire 2.2.0 even a read right after the `USE` could still show the old ones. Settings made
  in SQL are never carried over. Now the statement fails with SQLSTATE `08007` without running,
  and the message says the old session's settings or `USE` are gone: after `SET`, `RESET` or
  `PRAGMA` (the driver does not restore settings), and after `USE` until the driver has read the
  session after a later statement's answer. Such a read is fresh on every server, because the
  server records what a statement did before the next one starts; the new session then opens with
  the catalog and schema it read, and the statement runs again as before. Only a statement's first
  word counts (`UPDATE … SET` does not). `isValid()` now takes the catalog and schema from the
  session it reads, as `getCatalog()` and `getSchema()` do.

## [2.2.1] - 2026-11-05

### Fixed

- **A statement could still run again on its own in autocommit after a SQL `BEGIN`, against
  servers up to Chargewire 2.2.0** (every Hardcharger through 2.7.0). Those servers answer a
  statement without rows on the streamed path (the default) as soon as its outcome is known, and
  copy the session's transaction state into the session document slightly after that, so a session
  read right after `BEGIN` (`isValid()`, `getCatalog()`, `getSchema()` or `getTransactionState()`)
  could still say `none`. The driver took it, and a statement that then found the session lost ran
  again in the new session, committing on its own while the transaction's earlier statements had
  been rolled back: what 2.1.0 was meant to rule out. The window is tiny on a laptop and real on a
  busy CI runner. Chargewire 2.2.1 fixes the server; the driver now holds against servers already
  deployed too. After a statement whose text may open a transaction or change how one opens
  (`BEGIN`, `START`, `EXECUTE` of a prepared statement, anything naming autocommit), the
  transaction counts as possibly open, and a session read saying `none` does not clear that
  (`getTransactionState()` reports `UNKNOWN`), until a statement whose text may end one
  (`COMMIT`, `ROLLBACK`, `END`, `ABORT`), a new session, or a change of autocommit. A read after
  a statement that may end a transaction counts, because a stale read can only lag toward `open`,
  the safe side. Text that may do both counts as opening. A statement's first word decides (after
  `EXPLAIN` and `ANALYZE`), in each statement of the text, outside quotes and comments; a read
  saying `open` or `aborted` always counts.

## [2.2.0] - 2026-11-05

For GizmoData Cloud's auto-resume: a stopped server that starts again at the next sign-in
(`server_resuming`, Chargewire spec §11.2). A server with nothing in front of it never answers
`server_resuming`, so nothing changes for one.

### Added

- A server that is starting again after a stop (`server_resuming`: HTTP 503 with `Retry-After`) no
  longer fails the connection: the driver waits the `Retry-After` (3 s when absent, 1 s to 60 s)
  and repeats the same request, the login included, until the server answers something else or
  the new `resumeTimeout` property (seconds, default `600`; `0` turns the retries off) has passed
  since the first such answer. Then the error carries the server's message, code
  `server_resuming` and SQLSTATE `08001` (`SQLTransientConnectionException`). Other 503 answers,
  `server_draining` among them, are not retried.
- Every request but discovery waits at least 30 s for its answer, whatever `connectTimeout` or
  `networkTimeout` say, because a resuming server may hold any answer for up to 25 s (spec §11.2).
  `connectTimeout` still bounds the TCP and TLS connect and discovery, and `getNetworkTimeout()`
  returns the value set.
- A request with a limit of its own stops repeating there: `isValid(timeout)` returns `false` once
  its timeout has passed (a pool's probe no longer waits out `resumeTimeout`), a statement's query
  timeout ends its wait with SQLSTATE `HYT00`, and `Statement.cancel()` ends it within 0.1 s with
  `57014`. Closing a connection, statement, prepared statement or result, and a cancel, are not
  repeated: what they target does not survive a stop.
- `ServerResumingIT` runs the sign-in and a statement through a stand-in that answers
  `server_resuming` (`Retry-After: 1`, one answer held 3 s) in front of a real server.
- CI runs `LegacyDialectIT` against Hardcharger 2.2.0, the last release from before the rename
  (`CHARGEWIRE_JDBC_TEST_FORMER_SERVER_NAME`, `_USERNAME_FLAG` and `_PASSWORD_ENV` describe a former
  server other than `warp-duckdb`). Its former-server tests had been skipped on every CI run, the
  release gate's included; they now fail, never skip, without a former server.

### Fixed

- **A commit, a rollback, a cancel or ending a session that the server refused lost the server's
  error.** These requests discarded the response body, error included, so the application got
  `unexpected HTTP <status> [client_http_error]` instead of the server's code, SQLSTATE and detail,
  and a commit or rollback answered `server_resuming` was not repeated.

## [2.1.0] - 2026-11-04

For Chargewire 2.1.0 (Hardcharger 2.7.0): the idle-in-transaction limit, and nested schemas in
metadata.

### Fixed

- **A statement is never run again on a replacement session unless the driver knows no transaction
  was open in the lost one.** With autocommit on, the driver took the transaction state from the
  session document it had last read, which a SQL `BEGIN` run since did not change. So when the
  server evicted a session that held a transaction begun in SQL (the idle sweep, which since
  Chargewire 2.1.0 also evicts a session whose statement no one is waiting on), the statement that
  found it gone ran again in autocommit on the new session and committed on its own, while the
  transaction's earlier statements had been rolled back. Now the state counts as unknown once a
  statement has run (or failed) since the session was last read, and the statement fails with
  SQLSTATE `08007` without running unless the state read after the last statement was `none`
  (`isValid()`, `getTransactionState()`, `getCatalog()`/`getSchema()` read it). With autocommit off
  nothing changes: a statement since the last commit or rollback still means a transaction. A
  connection pool that checks connections with `isValid()` replaces such a connection.
- **A session the server ended for an idle transaction (`session_ended`, reason
  `idle_in_transaction`, spec §5.6, §5.7) is replaced, and the statement fails with SQLSTATE `40000`**
  (`SQLTransactionRollbackException`, the reason in the message) without running: the server rolled
  the transaction back. Before, the connection was closed with `08003`. `SqlErrors` maps the
  problem to `40000` too.

### Added

- `IdleSessionsIT` runs a server with a one-second idle limit and a one-second idle-in-transaction
  limit (flags `CHARGEWIRE_JDBC_TEST_SERVER_IDLE_TIMEOUT_FLAG` and
  `CHARGEWIRE_JDBC_TEST_SERVER_IDLE_IN_TRANSACTION_TIMEOUT_FLAG`, set for Hardcharger in CI), and
  `MetadataIT` checks that nested schemas pass through `getSchemas`, `getTables`, `getColumns` and
  `getPrimaryKeys` by their path, with a top-level schema whose name contains a dot kept apart. The
  driver passes those names through unchanged, so it needed no change for them.
- `legacy/warp-sql-jdbc` and the `warp-sql-jdbc-relocation` workflow (run by hand): a relocation POM,
  `com.gizmodata:warp-sql-jdbc:1.0.1`, that sends the coordinates from before the rename to
  `com.gizmodata:chargewire-jdbc:2.0.0`.

## [2.0.0] - 2026-10-29

The driver for the protocol under its new name, Chargewire: `com.gizmodata:chargewire-jdbc` on Maven
Central. It works with servers on either side of the rename.

### Changed

- The protocol is now called Chargewire, and the driver speaks it under the new names: Maven
  artifact `com.gizmodata:chargewire-jdbc` (1.0.0 was published under the protocol's former
  name), jar `chargewire-jdbc.jar`, package `com.gizmodata.chargewire.jdbc` with classes
  `ChargewireDriver`, `ChargewireDataSource`, `ChargewireConnection` and so on, URL prefix
  `jdbc:chargewire://`, and the server root `/chargewire` with `Chargewire-*` headers. Connection
  URLs written for earlier versions keep working unchanged: the driver still accepts their URL
  prefixes and former default `basePath`, and connects with today's names.
- The driver also works with servers from before the rename (Hardcharger 2.0.x, for one): at the
  default `basePath`, when discovery at `/chargewire` answers 404 and the server's former root
  announces the former protocol, the connection speaks that server's spelling (path, headers,
  problem types and the column-default key). Discovery happens once per connection; a custom
  `basePath` never falls back, and otherwise the first error stands.

## [1.0.0] - 2026-10-20

The first release, for Chargewire protocol 1.0.0. Earlier builds (0.1.0-SNAPSHOT) were never
published; the Changed and Fixed entries below describe what moved since them.

### Release

- Maven Central publishing, for 1.0.0 at the Hardcharger launch: `com.gizmodata:chargewire-jdbc`
  is the standalone jar (every dependency relocated inside, so its POM lists none), with sources
  and Javadoc jars, each file GPG-signed (`-P release`, through `central-publishing-maven-plugin`
  0.12.0; uploads are USER_MANAGED unless `-Dcentral.autoPublish=true`). The POM carries the
  developer, SCM and issue metadata Central requires. The release version is `1.0.0`.
- `release.yml`: on a `v*` tag, the full test suite on the tagged commit, then the signed bundle
  is checked (`dev/check-central-bundle.sh`: every file, signature by the release key, checksums,
  POM metadata, no SNAPSHOT dependency) and published to Maven Central, and a GitHub Release gets
  the jar, its signature and the CHANGELOG section. By hand from a `release/*` branch it is a dry
  run, or with `central_upload` a USER_MANAGED upload to validate and drop.
- CI runs the integration tests, against `hardcharger-server` from its image, on JDK 17 and 25:
  the release gate now includes them. Builds skip documentation-only changes.

### Fixed

- Closing a partitioned result also aborts a stream whose open finishes after cancellation.
  The late stream is closed before the result's close returns.
- The integration tests run in the project directory again: with the standalone jar as the
  project's jar, failsafe ran them in `target/`, where the TLS tests' certificate paths don't exist.

### Changed

- Follows Chargewire 1.0.0, the protocol's first stable version (no fallbacks for the shapes
  before it):
  - `DatabaseMetaData.isReadOnly` reads the `server-info` key `server_read_only` (was
    `read_only`), and `supportsTransactions` reads only `sql_transactions_supported` (with the
    `transactions` capability); `getMaxSchemaNameLength` reads only `sql_db_schema_name_length`.
    A missing key means unknown, and the JDBC default holds.
  - A split result is always read over every partition at once, partition 0 included (each is
    requested before any answers), also when its partitions are held by other servers; those
    were read one after another before. Remote partitions need the `result_locations`
    capability: only then does the driver send `Chargewire-Result-Locations: remote`, and on the
    streamed path it reads the statement document for the locations of partitions 1 to k-1
    (spec §6.2); a `location` it did not ask for, or one that is not an absolute URL keeping the
    connection's TLS, is refused before the token goes there. A split result without
    `Chargewire-Result-Order` or `partition_order` is a protocol error.
  - Codes the driver makes up begin with `client_`: `http_error` is now `client_http_error`, and
    responses that break the protocol (SQLSTATE `08P01`) carry `client_protocol_error`
    (`ChargewireProblem.CLIENT_HTTP_ERROR`, `ChargewireProblem.CLIENT_PROTOCOL_ERROR`).
  - Error mapping follows the 1.0 statuses: `execution_error` (422) and every other 4xx is a
    `SQLNonTransientException` unless its SQLSTATE says more, `internal_error` (500) a plain
    `SQLException`, `statement_cancelled` (409) a `SQLException` with SQLSTATE `57014` and
    `statement_timeout` a `SQLTimeoutException`, whatever status carried them. New codes map:
    `certificate_required` (was `client_certificate_required`) and `unsupported_grant_type` to
    `28000`, `partition_not_found`, `result_not_resumable` and `result_expired` to `24000`. A
    TLS handshake refused with the alert `certificate_required` or `certificate_revoked` is
    reported as that code (`28000`), not as an unreachable server.
  - A statement cancelled by the time its submission is answered is an error response (409
    `statement_cancelled`); `ChargewireProblem.cancelReason()` gives its `cancel_reason`, also for a
    cancelled statement document's error. A `failed` or `cancelled` document is the statement's
    error whatever the status.
  - `invalid_token` is renewed once only without a `reason`, after `token_expired`, or after a
    reason the driver does not know; after `token_revoked`, `credentials_changed` or
    `principal_dropped` the error reaches the application with its reason, and the driver does
    not sign in again.
  - A forgotten statement is `statement_not_found`; `not_found` (no such endpoint) is no longer
    taken for one when the driver deletes a statement.
  - Open enumerations (spec §12): an unknown statement state is not terminal (the driver keeps
    polling, `StatementDocument.State.OTHER`), and unknown reasons and cancel reasons pass
    through.
  - Browser sign-in follows the same rules: an unknown flow `state` keeps polling; a failed
    flow's `error.code` (`access_denied`, `invalid_credentials`, `identity_provider_error`, or
    an unknown one, a generic refusal with SQLSTATE `28000`) is the problem's code, with no HTTP
    status (it arrives in a `200` poll answer); `flow_not_found` keeps its code; malformed
    answers are `client_protocol_error`.

- `ipcCompression` defaults to `auto` (was `none`), and accepts `auto`, `lz4_frame`, `zstd` and
  `none`. `auto` times the discovery request when the connection opens and asks for `lz4_frame`
  under a 10 ms round trip, `zstd` from 10 ms on, the same rule as the Chargewire ADBC driver; a
  codec the server does not list is never asked for. The `Chargewire-IPC-Compression` request header
  names the one codec chosen, on the submission and on every partition's and every resumed fetch.
- `resultPartitions` defaults to 32 (was 1), like the Go driver: large results are split and read
  over several connections at once. The server decides how many partitions a result gets (a
  small one still comes as one stream), and a server without `result_partitions` never sees the
  request. Set `resultPartitions=1` for one stream. The driver has no bulk-ingest path (batches of a
  prepared statement are bound parameters, spec §7), so partitioned ingest (§8.3) does not
  apply to it.

### Fixed

- A split result whose partition's connection broke reported "the statement was cancelled"
  (57014), the server's reaction, instead of the broken connection (08006, with the advice
  to set `retainResults`), whenever another partition saw the cancellation first. A
  cancellation the application didn't ask for now waits (up to 2 s) for the partition that
  caused it to report its own error.

### Added

- DuckDB's `HUGEINT` and `UHUGEINT` are read exactly. With `SET arrow_lossless_conversion = true`
  a DuckDB-based server sends them as its own 16-byte type (`arrow.opaque`, vendor `DuckDB`),
  which the driver reads as `BigDecimal` (`getObject`, `getBigDecimal`, `getString`; `getLong`
  throws 22003 past a `long`), reported as `NUMERIC` named `HUGEINT` or `UHUGEINT`, precision 39,
  scale 0, signed for `HUGEINT` only. Without it a `HUGEINT` arrives as decimal128(38, 0), and a
  value of 39 digits is refused by the server (`execution_error`, naming
  `arrow_lossless_conversion`) rather than sent wrong; `TypesIT` covers both.
- Browser sign-in (Chargewire spec §4.3): `authType=oauth_browser` (alias `external`) creates a
  sign-in flow, opens its URL with `oauthBrowser` (a command, `none` to print the URL, default the
  desktop's browser), and polls with the flow's secret in the request body at the server's
  `poll_interval_s` until the person has signed in, for up to `oauthTimeout` seconds (default 300).
  Refusals are SQLSTATE 28000 with the server's code and detail (`access_denied`,
  `invalid_credentials`), a provider failure 08004, an expired or collected flow says so, and a
  server without the `oauth_browser` capability is refused before a browser opens. Never logs
  the poll secret or the token. Tests: 15 unit tests against the fake server, and
  `BrowserSignInIT` (4) against chargewire-duckdb with a mock OpenID Connect provider.

- `ChargewireConnection.getTransactionState()` reads the session document's `transaction` (`NONE`,
  `OPEN`, `ABORTED`, or `UNKNOWN` for a value the driver does not know). With autocommit on, a
  session lost while the last session document read said a transaction was open (a SQL
  `BEGIN`) fails the statement with `08007` instead of running it in the new session.

- LZ4_FRAME Arrow results (spec §8.2, capability `ipc_compression_lz4_frame`). The driver
  decodes LZ4 frames itself instead of through Arrow Java's commons-compress codec (about 0.01
  GB/s): about 2.7 GB/s per thread end to end on SF1 `lineitem` (Apple M5 Max), against 2.0 GB/s
  for `zstd`. It reads linked blocks (what Arrow C++ writes, and lz4-java's frame reader refuses)
  and independent ones, every block size, block and content checksums (verified), content sizes,
  stored blocks, concatenated and skippable frames, and buffers the server left uncompressed. No
  new dependency. `DecodeBenchmark` (test sources) measures it.
- Sign-in with the mutual-TLS client certificate (Chargewire spec §4.4): `authType=client_certificate`
  (alias `mtls`) sends `{"grant_type":"client_certificate"}` over the TLS connection that presents
  `clientCertificate`/`clientKey`, with no user name or password, and renews the token the same
  way before it expires. The server binds the token to the certificate; every connection the
  driver opens (partition readers included) presents it. The driver refuses the setting up front
  (SQLSTATE 28000) without a client certificate, without TLS, or beside `user`, `password`,
  `token` or `subjectToken`, and before signing in when the server lacks the `mtls_identity`
  capability. The new problem codes `certificate_required`,
  `unknown_certificate_identity`, `certificate_revoked`, `certificate_mismatch` and
  `certificate_identity_mismatch` map to SQLSTATE 28000 (`SQLInvalidAuthorizationSpecException`),
  with the code in `ChargewireProblem.codeOf`. Tests: `ClientCertificateGrantTest` (an HTTPS fake that
  records each request's client certificate) and `ClientCertificateIT` (both servers). The test
  client certificates now carry e-mail SANs, and the test certificates were regenerated.

- Partitioned results (Chargewire spec §6.10): with `resultPartitions=<n>` (1 to 256, default 1),
  on servers with the `result_partitions` capability, the driver sends
  `Chargewire-Result-Partitions` and `Chargewire-Result-Order`, and reads a result the server splits over
  one HTTP connection per partition, all at once, with a few batches buffered per partition, as
  one `ResultSet`. `resultOrder=preserve` (the default) rebuilds the result's order from the
  interleaved partitions, so `ORDER BY` holds; `resultOrder=any` returns batches as they arrive.
  Both work on the streamed path (the `Chargewire-Result-Partitions`/`Chargewire-Result-Order` response
  headers) and with `async=true` (`result.partitions` and `partition_order`), and for prepared
  statements; `ChargewireStatement.setResultPartitions`/`setResultOrder` set them per statement. A
  result is complete only when every partition ended with its end-of-stream marker: any partition
  that breaks off fails the whole result with the statement's error, a retained partition first
  resumes from its own next batch, and closing the result, `cancel()` or `setMaxRows` stop every
  partition's download.

- `getColumns` reports `COLUMN_DEF` from the server's `CHARGEWIRE:SQL:COLUMN_DEFAULT` (chargewire
  0d5a36c). The tests for typed-NULL, list and interval parameters and for column
  comments and defaults run again: the server bugs they were disabled for are fixed.

- A JDBC 4.2 driver for the Chargewire protocol, version 1: `jdbc:chargewire://host[:port][/catalog]`,
  registered with `DriverManager` and `ServiceLoader`, as one standalone jar
  (`target/chargewire-jdbc.jar`) with every dependency relocated. Java 17 or later; no
  `--add-opens` needed, because Arrow buffers are read and written through heap copies.
- Connecting: discovery (`GET /chargewire`, protocol version 1 required), the `password` and
  `token_exchange` grants or a pre-issued `token`, renewal of expiring tokens, TLS by default
  with PEM roots, trust stores, the JDK's and the operating system's CAs, mutual TLS with PEM
  keys (PKCS#8, PKCS#1, SEC1), and `disableCertificateVerification` for development.
- Sessions as connections: catalog and schema (also from the URL path), autocommit, commit and
  rollback, `isValid`, network timeouts, and `close` ending the server session. A session the
  server lost is reopened with its options replayed and reported as a warning; with a
  transaction open, the statement fails with SQLSTATE `08007`.
- Statements on the streamed path, or with `async=true` on the submit, long-poll and fetch path;
  `setQueryTimeout` as `Chargewire-Statement-Timeout`, `cancel` (of the session's work while a
  submission has not been answered yet), `setMaxRows`, update counts, and batches. Closing a
  result early leaves a write that returns rows to finish. Every submission carries an `Idempotency-Key`, and a request whose response was lost
  is retried with it.
- Results that stream batch by batch, read up to their first rows before `execute` returns (so a
  statement that fails as it starts fails there), with incomplete streams detected (the
  statement's own error is raised), resumption of retained results from the next batch (`retainResults`),
  results in several partitions, ZSTD Arrow compression (`ipcCompression=zstd`), and buffering
  of an unread result before other work on its session (`resultBufferSize`).
- Prepared statements prepared on the server, with parameters as Arrow streams in the server's
  parameter types (inferred from the Java values where the server does not know them), a batch
  sent as one request, re-preparation after a lost session, and JSON parameters on servers
  without prepared statements.
- Getters for every common Arrow type with JDBC conversions, `java.time` types through
  `getObject(int, Class)`, calendars for wall-clock values, arrays, structs, maps, unions,
  dictionaries and UUIDs; `ChargewireInterval` for month-day-nanosecond intervals.
- `DatabaseMetaData` from the metadata endpoints (catalogs, schemas, tables, table types,
  columns from each table's Arrow schema (nullability, auto-increment, and precision and scale of
  decimals, strings and binaries), primary, imported and exported keys, cross references,
  type info) and `server-info`; empty results with JDBC's columns for metadata Chargewire has no
  endpoint for.
- Errors as `SQLException` subclasses chosen by SQLSTATE, with the server's problem document as
  the cause (`ChargewireProblem.codeOf`).
- `ChargewireDataSource`.
- Unit tests, including the client logic against a scripted server, and integration tests
  against a live `chargewire-duckdb`, or another Chargewire server named by environment variables, that
  fail, never skip, without one; GizmoSQL 1.x's JDBC tests
  ported where they apply. CI runs the unit tests on JDK 17, 21 and 25.
