package com.gizmodata.chargewire.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;

/** Query tags as {@code Chargewire-Query-Tag} carries them (spec §2.5). */
final class QueryTags {
  /** The longest tag, as sent. */
  static final int MAX_BYTES = 4096;

  private static final ObjectMapper STRICT =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private QueryTags() {}

  /**
   * Checks that a tag is a JSON object and returns it as it is sent: without white space between
   * its parts, and in ASCII, every other character (and DEL) as a {@code \}{@code u} escape, which
   * means the same inside a JSON string. The names, their order and the numbers stay as written.
   *
   * @param tag the tag, or {@code null} or an empty text for none
   * @return the tag to send, or {@code null} for none
   * @throws SQLException (SQLSTATE HY024) for anything else, without quoting it
   */
  static String normalize(String tag) throws SQLException {
    if (tag == null || tag.isEmpty()) {
      return null;
    }
    JsonNode node;
    try {
      node = STRICT.readTree(tag);
    } catch (JsonProcessingException e) {
      node = null;
    }
    if (node == null || !node.isObject()) {
      throw new SQLException("A query tag must be a JSON object", "HY024");
    }
    StringBuilder out = new StringBuilder(tag.length());
    boolean inString = false;
    for (int i = 0; i < tag.length(); i++) {
      char c = tag.charAt(i);
      if (inString) {
        if (c == '\\') {
          // The escape's second character is ASCII (the text parsed), and may be a quote.
          out.append(c).append(tag.charAt(++i));
          continue;
        }
        inString = c != '"';
      } else if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
        continue;
      } else {
        inString = c == '"';
      }
      if (c < 0x7f) {
        out.append(c);
      } else {
        out.append(String.format("\\u%04x", (int) c));
      }
    }
    if (out.length() > MAX_BYTES) {
      throw new SQLException(
          "A query tag is at most "
              + MAX_BYTES
              + " bytes as sent (compact, in ASCII, other characters escaped); this one is "
              + out.length(),
          "HY024");
    }
    return out.toString();
  }
}
