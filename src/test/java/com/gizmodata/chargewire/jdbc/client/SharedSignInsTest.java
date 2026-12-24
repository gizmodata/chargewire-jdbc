package com.gizmodata.chargewire.jdbc.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which connections share a sign-in, and for how long a token is handed on. */
class SharedSignInsTest {
  private int signIns;

  @BeforeEach
  @AfterEach
  void forget() {
    SharedSignIns.forgetAll();
  }

  private String token(
      String host, int port, String path, UnaryOperator<ConnectionConfig.Builder> options)
      throws SQLException {
    ConnectionConfig config =
        options
            .apply(
                new ConnectionConfig.Builder().address(host, port).basePath(path).shareSignIn(null))
            .build();
    return SharedSignIns.get(
            config,
            () -> new SharedSignIns.Token("t" + ++signIns, Duration.ofHours(1), System.nanoTime()),
            new boolean[1])
        .value;
  }

  @Test
  void onlyTheSameServerTrustAndKeyShareOne() throws SQLException {
    assertEquals("t1", token("db.example", 443, "/chargewire", b -> b));
    assertEquals("t1", token("DB.example", 443, "/chargewire", b -> b), "a host has no case");
    assertEquals("t2", token("db.example", 444, "/chargewire", b -> b));
    assertEquals("t3", token("db2.example", 443, "/chargewire", b -> b));
    assertEquals("t4", token("db.example", 443, "/Chargewire", b -> b), "a path has");
    assertEquals("t5", token("db.example", 443, "/chargewire", b -> b.shareSignIn("k")));
    assertEquals("t6", token("db.example", 443, "/chargewire", b -> b.tlsServerName("db3")));
    assertEquals(
        "t7",
        token(
            "db.example",
            443,
            "/chargewire",
            b -> b.tls(true, false, true, Path.of("ca.pem"), null, null, null, null)));
    assertEquals(
        "t8",
        token(
            "db.example",
            443,
            "/chargewire",
            b -> b.tls(true, false, true, null, null, null, Path.of("a.pem"), null)));
    assertEquals(
        "t9",
        token(
            "db.example",
            443,
            "/chargewire",
            b -> b.tls(true, true, true, null, null, null, null, null)));
    assertEquals("t1", token("db.example", 443, "/chargewire", b -> b));
  }

  @Test
  void aTokenIsHandedOnUntilAMinuteOrAQuarterOfItsLifeIsLeft() {
    long issued = 1_000;
    SharedSignIns.Token hour = new SharedSignIns.Token("t", Duration.ofHours(1), issued);
    assertEquals(true, hour.usable(issued + Duration.ofSeconds(3539).toNanos()));
    assertEquals(false, hour.usable(issued + Duration.ofSeconds(3540).toNanos()));
    SharedSignIns.Token brief = new SharedSignIns.Token("t", Duration.ofSeconds(100), issued);
    assertEquals(true, brief.usable(issued + Duration.ofSeconds(74).toNanos()));
    assertEquals(false, brief.usable(issued + Duration.ofSeconds(75).toNanos()));
    SharedSignIns.Token unknown = new SharedSignIns.Token("t", Duration.ZERO, issued);
    assertEquals(true, unknown.usable(issued + Duration.ofDays(1).toNanos()));
  }

  @Test
  void aConnectionThatWaitedThroughASignOutSignsInItself() throws Exception {
    ConnectionConfig config =
        new ConnectionConfig.Builder().address("h", 1).basePath("/c").shareSignIn(null).build();
    CountDownLatch signingIn = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<String> first =
          pool.submit(
              () ->
                  SharedSignIns.get(
                          config,
                          () -> {
                            signingIn.countDown();
                            try {
                              finish.await();
                            } catch (InterruptedException e) {
                              throw new SQLException(e);
                            }
                            return new SharedSignIns.Token("before", Duration.ZERO, 0);
                          },
                          new boolean[1])
                      .value);
      signingIn.await();
      Thread[] waiter = new Thread[1];
      Future<String> second =
          pool.submit(
              () -> {
                waiter[0] = Thread.currentThread();
                return SharedSignIns.get(
                        config,
                        () -> new SharedSignIns.Token("after", Duration.ZERO, 0),
                        new boolean[1])
                    .value;
              });
      while (waiter[0] == null || waiter[0].getState() != Thread.State.TIMED_WAITING) {
        Thread.sleep(5);
      }
      SharedSignIns.forgetAll();
      finish.countDown();
      assertEquals("before", first.get());
      assertEquals("after", second.get());
    } finally {
      pool.shutdownNow();
    }
  }
}
