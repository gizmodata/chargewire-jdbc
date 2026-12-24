package com.gizmodata.chargewire.jdbc;

import com.gizmodata.chargewire.jdbc.client.ChargewireClient;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Loads rows into a table from an Arrow IPC stream (spec §8), without an {@code INSERT} per row:
 *
 * <pre>{@code
 * long rows = connection.unwrap(ChargewireConnection.class)
 *     .bulkIngest("orders")
 *     .mode(BulkIngest.Mode.APPEND)
 *     .load(Path.of("orders.arrows"));
 * }</pre>
 *
 * <p>The input is an Arrow IPC <em>stream</em> (media type {@code
 * application/vnd.apache.arrow.stream}), not the file format with its footer. In an existing table
 * its columns go to the table's columns of the same name. The server writes all of the rows or none
 * of them, in the connection's transaction when one is open.
 *
 * <p>Not safe for use by several threads at once.
 */
public final class BulkIngest {
  /** What to do about the table. */
  public enum Mode {
    /** Create the table; fail if it exists. */
    CREATE,
    /** Add to the table; fail if it does not exist. */
    APPEND,
    /** Drop the table if it exists, and create it. */
    REPLACE,
    /** Add to the table, creating it first if it does not exist. */
    CREATE_APPEND
  }

  private final ChargewireConnection connection;
  private final String table;
  private String catalog;
  private String schema;
  private Mode mode = Mode.CREATE_APPEND;
  private boolean temporary;

  BulkIngest(ChargewireConnection connection, String table) throws SQLException {
    if (table == null || table.isEmpty()) {
      throw new SQLException("A bulk ingest needs a table name", "HY009");
    }
    this.connection = connection;
    this.table = table;
  }

  /**
   * Sets the table's catalog.
   *
   * @param catalog the catalog, or {@code null} for the session's current one
   * @return this
   */
  public BulkIngest catalog(String catalog) {
    this.catalog = catalog;
    return this;
  }

  /**
   * Sets the table's schema.
   *
   * @param schema the schema, or {@code null} for the session's current one
   * @return this
   */
  public BulkIngest schema(String schema) {
    this.schema = schema;
    return this;
  }

  /**
   * Sets what to do about the table.
   *
   * @param mode the mode; {@link Mode#CREATE_APPEND} unless set
   * @return this
   */
  public BulkIngest mode(Mode mode) {
    this.mode = java.util.Objects.requireNonNull(mode, "mode");
    return this;
  }

  /**
   * Sets whether a table the ingest creates is a temporary one, which lives as long as the session.
   *
   * @param temporary {@code true} for a temporary table
   * @return this
   */
  public BulkIngest temporary(boolean temporary) {
    this.temporary = temporary;
    return this;
  }

  /**
   * Loads a file. The upload is sent again, without loading its rows twice, when the connection
   * breaks before the server's answer, the access token has to be renewed, or the server is
   * starting again after a stop. When its session is gone by then as well, the server can't tell
   * whether the rows were written: that is an error with SQLSTATE {@code 08007}, and the driver
   * does not load them again.
   *
   * @param arrowStream a file holding an Arrow IPC stream
   * @return how many rows the server wrote
   * @throws SQLException if the file cannot be read or the server refuses the rows; then none of
   *     them were written
   */
  public long load(Path arrowStream) throws SQLException {
    if (!Files.isReadable(arrowStream) || Files.isDirectory(arrowStream)) {
      throw new SQLException("Cannot read the file " + arrowStream, "HY000");
    }
    Map<String, String> target = target();
    ChargewireClient client = connection.client();
    return connection.ingest(id -> client.ingest(id, target, arrowStream, connection.queryTag()));
  }

  /**
   * Loads a stream. It can be read only once, so the upload is sent once: the driver first checks
   * that the session and the access token still work, and any failure after that is the caller's to
   * repeat with a new stream. After a broken connection the server may have written the rows (they
   * are written all or not at all). {@link #load(Path)} repeats safely.
   *
   * @param arrowStream an Arrow IPC stream; the driver reads it to its end and closes it
   * @return how many rows the server wrote
   * @throws SQLException if the stream cannot be read or the server refuses the rows
   */
  public long load(InputStream arrowStream) throws SQLException {
    try {
      Map<String, String> target = target();
      return connection.ingestOnce(
          id -> connection.client().ingest(id, target, arrowStream, connection.queryTag()));
    } finally {
      try {
        arrowStream.close();
      } catch (IOException e) {
        // Read to its end, or given up on: whether the rows were written is what counts.
      }
    }
  }

  private Map<String, String> target() throws SQLException {
    connection.startSession();
    if (!connection.client().hasCapability("ingest")) {
      throw new SQLFeatureNotSupportedException(
          "The server does not offer bulk ingest (no capability ingest)", "0A000");
    }
    Map<String, String> target = new LinkedHashMap<>();
    target.put("table", table);
    target.put("catalog", catalog);
    target.put("schema", schema);
    target.put("mode", mode.name().toLowerCase(Locale.ROOT));
    target.put("temporary", temporary ? "true" : null);
    return target;
  }
}
