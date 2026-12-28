package com.gizmodata.chargewire.jdbc.client;

import com.gizmodata.chargewire.jdbc.ChargewireProblem;
import com.gizmodata.chargewire.jdbc.ChargewireProblemException;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLNonTransientException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.util.regex.Pattern;

/**
 * Turns Chargewire problem documents into {@link SQLException}s of the right subclass.
 *
 * <p>The SQLSTATE is the server's when it sent one; otherwise it follows from the problem's {@code
 * code}, and for a code this driver does not know, from the HTTP status (spec §12). The subclass
 * follows from the SQLSTATE's class, as {@link SQLException}'s subclasses are defined, except that
 * a timeout is a {@link SQLTimeoutException} and a 429 or 503 a transient error.
 */
public final class SqlErrors {
  private static final Pattern SQLSTATE = Pattern.compile("[0-9A-Z]{5}");

  private SqlErrors() {}

  /**
   * Builds the exception for a problem.
   *
   * @param problem the server's error
   * @return an exception whose cause is a {@link ChargewireProblemException}
   */
  public static SQLException toSqlException(ChargewireProblem problem) {
    return toSqlException(problem, "");
  }

  /**
   * Builds the exception for a problem, with a note of the driver's after the server's message.
   *
   * @param problem the server's error
   * @param note text appended to the message, or an empty string
   * @return an exception whose cause is a {@link ChargewireProblemException}
   */
  public static SQLException toSqlException(ChargewireProblem problem, String note) {
    String sqlState =
        problem.sqlState() != null && SQLSTATE.matcher(problem.sqlState()).matches()
            ? problem.sqlState()
            : defaultSqlState(problem);
    SQLException error = create(problem, problem.message() + note, sqlState);
    error.initCause(new ChargewireProblemException(problem));
    return error;
  }

  /**
   * Returns the SQLSTATE for a problem the server sent without one.
   *
   * @param problem the server's error
   * @return a five-character SQLSTATE
   */
  static String defaultSqlState(ChargewireProblem problem) {
    switch (problem.code()) {
      case "invalid_credentials":
      case "invalid_token":
      case "access_denied":
      case "flow_not_found":
      case "unsupported_grant_type":
      case "certificate_required":
      case "unknown_certificate_identity":
      case "certificate_revoked":
      case "certificate_mismatch":
      case "certificate_identity_mismatch":
        return "28000";
      case "session_ended":
        // A transaction left idle too long: the server rolled it back (spec §5.6, §5.7).
        return "idle_in_transaction".equals(problem.reason()) ? "40000" : "08003";
      case "session_not_found":
        return "08003";
      case "session_elsewhere":
        return "08001";
      case "server_draining":
      case "identity_provider_error":
        return "08004";
      case "server_resuming":
        // The server is starting again after a stop: connecting again shortly will succeed.
        return "08001";
      case ChargewireProblem.CLIENT_PROTOCOL_ERROR:
        return "08P01";
      case "permission_denied":
        return "42501";
      case "read_only":
        return "25006";
      case "sql_error":
        return "42000";
      case "statement_timeout":
        return "HYT00";
      case "statement_cancelled":
        return "57014";
      case "unknown_option":
        return "HY092";
      case "invalid_option_value":
        return "HY024";
      case "statement_not_found":
      case "prepared_not_found":
        return "26000";
      case "partition_not_found":
      case "result_not_resumable":
      case "result_expired":
        return "24000";
      case "too_many_sessions":
      case "result_quota_exceeded":
      case "rate_limited":
        return "53000";
      case "payload_too_large":
      case "headers_too_large":
        return "54000";
      case "unsupported_arrow_type":
      case "not_implemented":
      case "not_found":
      case "method_not_allowed":
        return "0A000";
      default:
        // bad_request, execution_error, internal_error, ... and codes of later versions (spec §12).
        return defaultSqlStateForStatus(problem.status());
    }
  }

  private static String defaultSqlStateForStatus(int status) {
    if (status == 401) {
      return "28000";
    }
    if (status == 403) {
      return "42501";
    }
    if (status == 429) {
      return "53000";
    }
    if (status == 501) {
      return "0A000";
    }
    if (status == 503) {
      return "08004";
    }
    return "HY000";
  }

  /**
   * Builds the error for a response that breaks the protocol (code {@code client_protocol_error},
   * SQLSTATE {@code 08P01}).
   *
   * @param message what was wrong
   * @return the exception
   */
  public static SQLException protocolError(String message) {
    return protocolError(message, null);
  }

  /**
   * Builds the error for a response that breaks the protocol (code {@code client_protocol_error},
   * SQLSTATE {@code 08P01}).
   *
   * @param message what was wrong
   * @param cause what found it, or {@code null}
   * @return the exception
   */
  public static SQLException protocolError(String message, Throwable cause) {
    ChargewireProblem problem =
        new ChargewireProblem(
            0,
            ChargewireProblem.CLIENT_PROTOCOL_ERROR,
            "Protocol error",
            message,
            "08P01",
            null,
            null);
    SQLException error = new SQLNonTransientConnectionException(problem.message(), "08P01");
    ChargewireProblemException carrier = new ChargewireProblemException(problem);
    if (cause != null) {
      // Not the carrier's cause: tools that show the innermost cause then show this message.
      carrier.addSuppressed(cause);
    }
    error.initCause(carrier);
    return error;
  }

  /**
   * Picks the subclass. The code decides where it says what happened; otherwise the SQLSTATE's
   * class does. A statement's own failure is never a server fault, whatever status carried it (spec
   * §11): only a 5xx status makes an error a plain {@link SQLException}.
   */
  private static SQLException create(ChargewireProblem problem, String message, String sqlState) {
    int vendorCode = problem.status();
    if ("statement_timeout".equals(problem.code())) {
      return new SQLTimeoutException(message, sqlState, vendorCode);
    }
    if ("statement_cancelled".equals(problem.code())) {
      // Running it again may well succeed: neither transient nor non-transient.
      return new SQLException(message, sqlState, vendorCode);
    }
    if (problem.status() == 429 || problem.status() == 503) {
      return sqlState.startsWith("08")
          ? new SQLTransientConnectionException(message, sqlState, vendorCode)
          : new SQLTransientException(message, sqlState, vendorCode);
    }
    boolean serverFault = problem.status() >= 500;
    switch (sqlState.substring(0, 2)) {
      case "08":
        return "session_elsewhere".equals(problem.code())
            ? new SQLTransientConnectionException(message, sqlState, vendorCode)
            : new SQLNonTransientConnectionException(message, sqlState, vendorCode);
      case "0A":
        return new SQLFeatureNotSupportedException(message, sqlState, vendorCode);
      case "22":
        return new SQLDataException(message, sqlState, vendorCode);
      case "23":
        return new SQLIntegrityConstraintViolationException(message, sqlState, vendorCode);
      case "28":
        return new SQLInvalidAuthorizationSpecException(message, sqlState, vendorCode);
      case "40":
        return new SQLTransactionRollbackException(message, sqlState, vendorCode);
      case "42":
        return new SQLSyntaxErrorException(message, sqlState, vendorCode);
      default:
        return serverFault
            ? new SQLException(message, sqlState, vendorCode)
            : new SQLNonTransientException(message, sqlState, vendorCode);
    }
  }
}
