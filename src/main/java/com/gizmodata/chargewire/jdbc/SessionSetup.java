package com.gizmodata.chargewire.jdbc;

import java.sql.SQLException;

/**
 * Sets up each session a connection opens, the first and every one that replaces a lost session,
 * before anything else runs there. For drivers built over this one, which give it to {@link
 * ChargewireDriver#connect(String, java.util.Properties, SessionSetup)}: settings made this way are
 * in a replacement session too, unlike those an application makes with SQL.
 *
 * <p>When it throws, the driver ends that session rather than use it half set up: the connect
 * fails, or the call that found the old session gone, and the next call tries again. On a
 * connection made to a stopped server it runs with the first call that does work. It does not run
 * on a session the connection attached to ({@code sessionId}).
 */
@FunctionalInterface
public interface SessionSetup {
  /**
   * Sets up a session.
   *
   * @param session the session, not yet used by the connection
   * @throws SQLException if the session must not be used
   */
  void apply(NewSession session) throws SQLException;

  /** A session being set up. It can be used only until {@link #apply} returns. */
  interface NewSession {
    /**
     * Returns the session's id.
     *
     * @return the id
     */
    String id();

    /**
     * Runs one SQL statement in the session and waits for it to finish; its rows, if any, are not
     * read.
     *
     * @param sql the statement
     * @throws SQLException the statement's error
     */
    void execute(String sql) throws SQLException;
  }
}
