package eu.wohlben.qits.containers.proxy;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ServerWebSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link TunnelStreamRoute#pipe} with a slow reader over TLS and a busy event loop (qits-3605): the
 * caller's bytes to a container's dial-back that reads slower than the caller writes.
 */
class TunnelStreamTlsTest {

  /**
   * What the pipe may hold between the caller and the reader: its own {@link BoundedPump#IN_FLIGHT}
   * and one read, plus the small kernel buffers on both sockets, with room to spare. Without the
   * bound the pipe holds tens of megabytes here.
   */
  private static final long BOUND = 4L << 20;

  @Test
  @DisplayName("a slow reader over TLS behind a busy event loop: the tunnel holds a bounded amount")
  void aSlowTlsReaderHoldsABound() throws Exception {
    try (SlowTlsPipe pipe = new SlowTlsPipe()) {
      CompletableFuture<Void> piped = new CompletableFuture<>();
      int port =
          pipe.listenWebSocket(
              (ServerWebSocket remote) ->
                  pipe.connectSource(
                      (local, go) -> {
                        TunnelStreamRoute.pipe(
                            remote,
                            new ContainerTunnels.Parked(UUID.randomUUID(), local, -1, Buffer.buffer()));
                        go.run();
                        piped.complete(null);
                      }));
      CompletableFuture<SlowTlsPipe.Read> read =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return pipe.readSlowly(port, true, Duration.ofSeconds(3));
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      piped.get(10, TimeUnit.SECONDS);
      SlowTlsPipe.Read result = read.get(20, TimeUnit.SECONDS);
      assertTrue(result.received() > 1L << 20, "the reader got only " + result.received() + " bytes");
      assertTrue(
          result.maxHeld() < BOUND,
          "the tunnel held " + result.maxHeld() + " bytes for a slow reader, over " + BOUND);
    }
  }
}
