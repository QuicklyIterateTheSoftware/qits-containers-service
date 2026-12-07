package eu.wohlben.qits.containers.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * qits-containers' callers through the gate (qits-3260), on 8080 (where the edge and the wire alias
 * land) and on 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>qits-workspaces-service, qits-projects-service and qits-orchestrator ({@code
 *       ContainersApi}, {@code GcContract}): their client-credentials JWT ({@code qits:system}).
 *   <li>qits-bootstrap's seed ({@code ContainersApi} over the wire alias): a {@code qits:system}
 *       JWT; its junk-bearer probe still gets the 401 it waits for.
 *   <li>An agent reading its own workload ({@code qits:agent}): a {@code qits_tok_}.
 *   <li>The tunnel's dial-back stream ({@code /containers/tunnel/stream/*}): no credential, only a
 *       single-use nonce. It reaches the route, which answers 404 for an unknown nonce.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  /** A peer's own rows: the owner is its client id, the subject of its JWT ({@code OwnerGuard}). */
  private static final String OWNER = "dev-qits-workspaces";

  private static final String WORKLOAD =
      "/containers/api/containers/" + OWNER + "/no-such-workload/main";

  private String peerJwt() {
    return idp.token().audience("qits-platform").subject(OWNER).groups("qits:system").mint();
  }

  @Test
  void aPeerServicesJwtReachesTheRoute() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, WORKLOAD, bearer(peerJwt()));
      assertEquals(404, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void anAgentsCommissionedTokenReadsAWorkload() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, WORKLOAD, bearer("qits_tok_agent-0001"));
      assertTrue(
          answer.status() == 404 || answer.status() == 403,
          port(ssl) + ": " + answer.status() + " " + answer.text());
    }
  }

  @Test
  void theBootstrapsJunkBearerProbeStillGets401() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, WORKLOAD, bearer("not-a-token"));
      assertEquals(401, answer.status(), port(ssl));
    }
  }

  @Test
  void theTunnelsDialBackStreamStaysAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer =
          send(ssl, HttpMethod.GET, "/containers/tunnel/stream/unknown-nonce", Map.of());
      assertEquals(404, answer.status(), port(ssl) + ": the route answers, not the gate");
    }
  }

  @Test
  void onlyHealthAndTheStreamAreAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200,
          send(ssl, HttpMethod.GET, "/containers/q/health/ready", Map.of()).status(),
          port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, WORKLOAD, Map.of()).status(), port(ssl));
      assertEquals(
          401,
          send(ssl, HttpMethod.GET, "/containers/tunnel/some-row", Map.of()).status(),
          port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/containers/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}
