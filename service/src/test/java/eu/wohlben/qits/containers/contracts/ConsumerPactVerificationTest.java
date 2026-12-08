package eu.wohlben.qits.containers.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactFilter;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import eu.wohlben.qits.containers.api.FakeDriverProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * <b>Verifies every consumer's pact against the running provider</b>, the way qits-projects-service
 * does.
 *
 * <p>The pacts come off the test classpath: each consumer publishes its pact as a jar holding
 * {@code pacts/<consumer>_qits-containers-service.json} (repository names on both sides), this repo
 * pins that jar as a test dependency, and qits-maintenance bumps the pin when the consumer releases
 * a changed pact. {@link ClasspathPactLoader} finds them all.
 *
 * <p><b>Pinned</b> (service/pom.xml, test scope): qits-bootstrap-cli, qits-orchestrator-service and
 * qits-projects-service. The retired Java qits-workspaces-service is no longer pinned (qits-3336),
 * and qits-workspaces-goservice does not call this service. {@link ClasspathPactLoader#REQUIRED} is
 * true, so an empty classpath fails rather than skipping: a provider whose pinned pacts vanished has
 * lost its dependency.
 *
 * <p>Each interaction runs against this {@code @QuarkusTest} application over real HTTP, as the
 * {@code @TestSecurity} caller holding {@code qits:system} — exactly as {@link
 * GoldenMasterRecordingTest}'s calls run. Every {@code @State} method delegates to {@link
 * ProviderStates}; {@link #target} fails an unknown state, and an interaction without {@code
 * comments.references.qits-call} or {@code qits-trigger}.
 *
 * <p>The gated states ({@link ProviderStates#GATED}) are filtered out here: this application runs
 * with the machine gate off and a stated caller, so it never answers 401. {@link
 * GatedConsumerPactVerificationTest} verifies them. {@link ExcludeStatesFilter} keeps an interaction that names no state, and {@link #target}
 * fails it: every interaction must name a provider state.
 */
@QuarkusTest
// The caller is stated, not inherited from forward-auth's %test dev user (qits-1361): a calling
// service holding the system role its consumers present.
@TestSecurity(user = "qits-ci", roles = "qits:system")
@TestProfile(FakeDriverProfile.class)
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
@PactFilter(value = ProviderStates.THE_MACHINE_GATE_IS_ON, filter = ExcludeStatesFilter.class)
class ConsumerPactVerificationTest {

  /** The provider's name in a pact: the repository name, not the application name. */
  static final String PROVIDER = "qits-containers-service";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  @Inject ProviderStates states;

  @TestHTTPResource("/")
  URL base;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    String consumer = pact.getConsumer().getName();
    if (interaction.getProviderStates().isEmpty()) {
      fail(
          "Consumer '"
              + consumer
              + "' interaction '"
              + interaction.getDescription()
              + "' names no provider state — every interaction must name one of "
              + states.names());
    }
    for (ProviderState state : interaction.getProviderStates()) {
      if (!states.names().contains(state.getName())) {
        fail(
            "Consumer '"
                + consumer
                + "' needs the provider state '"
                + state.getName()
                + "' (interaction '"
                + interaction.getDescription()
                + "'), which qits-containers does not answer for — it answers for "
                + states.names());
      }
    }
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    context.setTarget(new HttpTestTarget(base.getHost(), base.getPort()));
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context) {
    context.verifyInteraction();
  }

  // --- the states: each one line into the registry -------------------------------------------

  @AfterEach
  void cleanUp() {
    states.cleanUp();
  }

  @State(ProviderStates.A_RUNNING_CONTAINER)
  Map<String, String> aRunningContainer() {
    return states.params(ProviderStates.A_RUNNING_CONTAINER);
  }

  @State(ProviderStates.A_RUNNING_WORKSPACE_CONTAINER_WHOSE_PRIVATE_EDGE_MOVED)
  Map<String, String> aRunningWorkspaceContainerWhosePrivateEdgeMoved() {
    return states.params(ProviderStates.A_RUNNING_WORKSPACE_CONTAINER_WHOSE_PRIVATE_EDGE_MOVED);
  }

  @State(ProviderStates.A_RUNNING_CONTAINER_WITH_ITS_VOLUMES)
  Map<String, String> aRunningContainerWithItsVolumes() {
    return states.params(ProviderStates.A_RUNNING_CONTAINER_WITH_ITS_VOLUMES);
  }

  @State(ProviderStates.A_RUNNING_WORKSPACE_CONTAINER)
  Map<String, String> aRunningWorkspaceContainer() {
    return states.params(ProviderStates.A_RUNNING_WORKSPACE_CONTAINER);
  }

  @State(ProviderStates.NO_WORKSPACE_CONTAINER)
  Map<String, String> noWorkspaceContainer() {
    return states.params(ProviderStates.NO_WORKSPACE_CONTAINER);
  }

  @State(ProviderStates.NO_WORKSPACE_CONTAINER_IMAGE_MISSING)
  Map<String, String> noWorkspaceContainerImageMissing() {
    return states.params(ProviderStates.NO_WORKSPACE_CONTAINER_IMAGE_MISSING);
  }

  @State(ProviderStates.A_WORKSPACE_VOLUME)
  Map<String, String> aWorkspaceVolume() {
    return states.params(ProviderStates.A_WORKSPACE_VOLUME);
  }

  @State(ProviderStates.NO_WORKSPACE_VOLUME)
  Map<String, String> noWorkspaceVolume() {
    return states.params(ProviderStates.NO_WORKSPACE_VOLUME);
  }

  @State(ProviderStates.NO_CONTAINER)
  Map<String, String> noContainer() {
    return states.params(ProviderStates.NO_CONTAINER);
  }

  @State(ProviderStates.A_CLAIMED_VOLUME)
  Map<String, String> aClaimedVolume() {
    return states.params(ProviderStates.A_CLAIMED_VOLUME);
  }

  @State(ProviderStates.NO_VOLUME)
  Map<String, String> noVolume() {
    return states.params(ProviderStates.NO_VOLUME);
  }

  @State(ProviderStates.A_HOST_WITH_RECLAIMABLE_STORAGE)
  Map<String, String> aHostWithReclaimableStorage() {
    return states.params(ProviderStates.A_HOST_WITH_RECLAIMABLE_STORAGE);
  }
}
